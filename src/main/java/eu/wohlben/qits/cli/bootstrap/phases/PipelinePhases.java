package eu.wohlben.qits.cli.bootstrap.phases;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.cli.bootstrap.api.BootstrapPublishCredential;
import eu.wohlben.qits.cli.bootstrap.api.CiApi;
import eu.wohlben.qits.cli.bootstrap.api.EdgeAddresses;
import eu.wohlben.qits.cli.bootstrap.api.HetznerZone;
import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.api.HttpProbe;
import eu.wohlben.qits.cli.bootstrap.api.PlatformTrust;
import eu.wohlben.qits.cli.bootstrap.api.Json;
import eu.wohlben.qits.cli.bootstrap.api.SystemApi;
import eu.wohlben.qits.cli.bootstrap.config.Acme;
import eu.wohlben.qits.cli.bootstrap.config.BootstrapConfig;
import eu.wohlben.qits.cli.bootstrap.config.ExtraSans;
import eu.wohlben.qits.cli.bootstrap.config.PublicIp;
import eu.wohlben.qits.cli.bootstrap.engine.Phase;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseContext;
import eu.wohlben.qits.cli.bootstrap.engine.Waiter;
import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;
import eu.wohlben.qits.cli.bootstrap.platform.DeploymentSettings;
import eu.wohlben.qits.cli.bootstrap.platform.ComposeTemplate;
import eu.wohlben.qits.cli.bootstrap.platform.Docker;
import eu.wohlben.qits.bootstrap.graph.Coordinate;
import eu.wohlben.qits.cli.bootstrap.platform.BootOrder;
import eu.wohlben.qits.cli.bootstrap.platform.CutoverRules;
import eu.wohlben.qits.cli.bootstrap.platform.Estate;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.platform.PrivateEdgeResolvers;
import eu.wohlben.qits.cli.bootstrap.platform.SeedRecords;
import eu.wohlben.qits.cli.bootstrap.platform.TargetSlots;
import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/** From "the seed is up" to "the platform deployed itself". */
public class PipelinePhases {

    /**
     * What the auth-plane probe presents. Deliberately not a real token: a valid one would prove
     * the idp can mint, which is a different question. This asks only whether the service can reach
     * its issuer well enough to REFUSE something — which is the step that initializes the tenant.
     */
    static final Map<String, String> PROBE_BEARER =
            Map.of("Authorization", "Bearer qits-bootstrap-auth-plane-probe");

    /**
     * THE DEPLOYER'S TERMINAL VOCABULARY, minus the one good word. A row in any of these states is
     * finished: no later row for this sha is coming, so the wait ends and warns.
     * <p>
     * The list comes from qits-deployments' status refinement, and this CLI has to know a word
     * BEFORE the deployer starts writing it: an unknown status reads as "still working", so the
     * wait sits on a finished row for its whole timeout — measured cost, one hour per repository.
     * <ul>
     *   <li>{@code FAILED} — the deploy did not come up.
     *   <li>{@code IMAGE_MISSING} — there was nothing to deploy at that sha.
     *   <li>{@code ROLLED_BACK} — the swarm manager restored the predecessor. The SERVICE kept
     *       serving, which is why this is not a catastrophe, but it is not serving THIS commit and
     *       the boot must say so.
     *   <li>{@code SUPERSEDED} — an in-flight row overtaken by a newer deployment. Nothing further
     *       will happen to it.
     *   <li>{@code GONE} — an observer demoting a row that was active and is not any more.
     * </ul>
     * ACTIVE is deliberately absent: it is the wait's success and is answered on its own.
     */
    static final Set<String> TERMINAL_DEPLOYMENT_STATUSES =
            Set.of("FAILED", "IMAGE_MISSING", "ROLLED_BACK", "SUPERSEDED", "GONE");

    private final Boot boot;

    public PipelinePhases(Boot boot) {
        this.boot = boot;
    }

    // --- the seed stack ---------------------------------------------------------------------------

    /**
     * <b>THE IDP, UP ALONE AND BEFORE EVERYTHING ELSE.</b>
     * <p>
     * The seed services' idp clients are created against a RUNNING idp now rather than spelled into
     * the generated files, and a client that does not exist yet cannot be handed to a container. So
     * the order is: resolve the bootstrap's own pair, start the idp with it, create the five
     * clients, and only then render the compose file that carries their secrets.
     * <p>
     * It is a subset of the same generated stack the whole seed comes up from — one service, cut
     * out with {@link ComposeTemplate#only} exactly the way {@link #stackFile} cuts one for a
     * partly deployer-managed platform. Rendered here rather than read from
     * {@code boot.state.composeFile}, because {@code compose-file} has not run yet: it is below
     * {@code idp-clients} for the very reason this phase is above it.
     * <p>
     * {@code docker stack deploy} of a subset ADDS to the stack rather than replacing it — nothing
     * here prunes — so {@code seed-stack} later deploys the whole file over this without the idp
     * being restarted for it.
     * <p>
     * postgres is already answering: {@code seed-postgres} started it by hand, in both arms of the
     * plan, and the idp refuses to boot without its database.
     */
    public Phase seedIdp() {
        return new Phase("seed-idp", "bring the idp up alone", ctx -> {
            boot.docker.ensureNetwork(Boot.NETWORK, ctx::log);
            String alias = PlatformModel.wireAlias("idp", boot.config.envName());
            Path file = boot.state.wrapperDir.resolve("docker-stack.qits.idp.yml");
            Files.deleteIfExists(file);
            Files.writeString(file, ComposeTemplate.only(
                            ComposeTemplate.compose(new SeedPhases(boot).tokens()), List.of(alias)),
                    StandardCharsets.UTF_8);
            ctx.log("  " + file.getFileName() + ": " + alias + " alone");
            Boot.must(boot.docker.stackDeploy(file, Docker.STACK, Duration.ofMinutes(30), ctx::log),
                    "docker stack deploy of " + alias + " failed");
            // Waited for, like every other remote thing this program needs: the phase below asks
            // this service to create five clients, and a silent wait is a bug in this repository.
            boot.awaitHealth(ctx, "the idp", boot.idp::health);
            ctx.note(alias);
        });
    }

    public Phase seedStackUp() {
        return new Phase("seed-stack", "deploy the seed stack", ctx -> {
            boot.docker.ensureNetwork(Boot.NETWORK, ctx::log);
            // No phase starts a store or a mirror by hand since qits-889, but a machine an earlier
            // bootstrap ran on can still carry the hand-started, ungated store it left behind.
            // Replace it so the stack starts the real service with the audience it validates
            // against; otherwise every admin write reaches it unguarded.
            String artifacts = PlatformModel.wireAlias("artifacts", boot.config.envName());
            if (boot.docker.allNames().contains(artifacts)) {
                ctx.log("  replacing the bootstrap artifact registry with the authenticated seed service");
                boot.docker.removeContainer(artifacts, ctx::log);
            }
            // The same for a mirror an earlier bootstrap started by hand before any stack file
            // existed: what the stack's service gains is the observability address and the
            // deployer's adoption at the next cutover.
            String mirror = PlatformModel.wireAlias("mirror", boot.config.envName());
            if (boot.docker.allNames().contains(mirror)) {
                ctx.log("  handing the seed mirror over to the stack, from the same volume");
                boot.docker.removeContainer(mirror, ctx::log);
            }
            // The same hand-off for postgres: seed-postgres started it by hand, and the stack has
            // to own the server it is about to declare or two of them write one cluster. The
            // recreate keeps the data — the volume is the cluster — and it is env-safe, because
            // POSTGRES_PASSWORD applies at initdb only and this cluster is already initialised.
            //
            // Asking for the ALIAS is what makes this leave a deployed postgres alone: the deployer
            // names its own containers qits-pd-…, and a stack names its own <stack>_<service>.<n>.…
            // — so a container answering to the bare alias was started by hand and by this run.
            //
            // Both servers (qits-3210): seed-postgres hand-starts the private one beside the public
            // one, and the stack declares both.
            for (String server : List.of(PlatformModel.PUBLIC_POSTGRES,
                    PlatformModel.PRIVATE_POSTGRES)) {
                String postgres = PlatformModel.wireAlias(server, boot.config.envName());
                if (boot.docker.allNames().contains(postgres)) {
                    ctx.log("  handing the seed " + postgres
                            + " over to the stack, from the same volume");
                    boot.docker.removeContainer(postgres, ctx::log);
                }
            }
            SeedPlan plan = seedPlan(boot.docker.runningNames(), boot.docker.serviceNames(),
                    boot.config.envName());
            plan.managed().forEach(alias ->
                    ctx.log("  " + alias + " is deployer-managed — the stack leaves it alone"));
            if (!plan.stale().isEmpty()) {
                // AND REMOVING THEM IS THE SWARM-SHAPED HALF OF THAT RULE. A compose sibling stayed
                // down once the deployer's cutover removed its container; a SERVICE's task is
                // restarted by swarm within seconds, so a seed service left standing beside a
                // deployed container is not idle — it is a second holder of the alias, for good.
                ctx.log("  removing " + String.join(", ", plan.stale())
                        + ": the deployer manages those applications now");
                Boot.must(boot.docker.serviceRm(plan.stale(), ctx::log),
                        "removing the superseded seed services failed");
            }
            if (plan.deploy().isEmpty()) {
                ctx.log("  the whole seed is deployer-managed — nothing to deploy");
                ctx.note("nothing to start");
                return;
            }
            Boot.must(boot.docker.stackDeploy(stackFile(ctx, plan.deploy()), Docker.STACK,
                    Duration.ofMinutes(30), ctx::log), "docker stack deploy failed");
            ctx.note(String.join(" ", plan.deploy()));
        });
    }

    /**
     * What this run deploys, what it leaves alone, and what it takes away — decided from the
     * container list and the service list together, because the platform has both shapes on it.
     *
     * @param deploy  the wire aliases to deploy, which are the stack file's own service keys
     * @param managed the applications a qits-pd-… container is already running
     * @param stale   seed SERVICES of those same applications, which must go
     */
    record SeedPlan(List<String> deploy, List<String> managed, List<String> stale) {
    }

    /**
     * <b>Never a seed service beside a deployed container.</b> That is the rule every
     * {@code depends_on} was left out of the stack file for, and it is why this program asks what
     * is running before it deploys anything.
     * <p>
     * The question is asked of the CONTAINER list, because a deployment is still a
     * {@code docker run} container named {@code qits-pd-<env>-<app>-<id8>}, and answered into the
     * SERVICE list, because the seed is a stack now and a service outlives the container it was
     * asked about.
     */
    static SeedPlan seedPlan(List<String> running, List<String> services, String envName) {
        List<String> deploy = new ArrayList<>();
        List<String> managed = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        // SEED_STACK, not CORE: the private postgres is a stack service with no repository of its
        // own (qits-3210), and it is deployed, left to the deployer or retired by the same rule.
        for (String name : PlatformModel.SEED_STACK) {
            String alias = PlatformModel.wireAlias(name, envName);
            // Deployer-managed shows up two ways: a SERVICE under the bare wire alias (the swarm
            // driver's shape — its task containers carry swarm's own names, so the qits-pd-
            // container test would miss every one of them and this run would stack a seed twin
            // over each), or a qits-pd- container (the docker driver's shape, and what a platform
            // from before the flip still runs).
            if (!services.contains(alias)
                    && running.stream().noneMatch(container ->
                            PlatformModel.pdContainerOf(name, envName, container))) {
                deploy.add(alias);
                continue;
            }
            managed.add(alias);
            // Only the STACK-qualified twin is stale. The bare-alias service is the deployer's
            // own — sweeping it would take down the deployed application this run just decided
            // not to touch.
            String qualified = Docker.stackService(Docker.STACK, alias);
            services.stream().filter(qualified::equals).forEach(stale::add);
        }
        return new SeedPlan(List.copyOf(deploy), List.copyOf(managed), List.copyOf(stale));
    }

    /**
     * The file this run deploys: the generated one when the whole seed is this run's to start, and
     * a subset of it when some of the seed is the deployer's.
     * <p>
     * {@code docker stack deploy} takes no service list, so the choice is made in the file — see
     * {@link eu.wohlben.qits.cli.bootstrap.platform.ComposeTemplate#only}. The whole file stays
     * where it was written, because it is what the platform's seed IS; the subset is a working
     * file of this phase and says so in its name.
     */
    private Path stackFile(PhaseContext ctx, List<String> deploy) throws IOException {
        Path whole = boot.state.composeFile;
        if (deploy.size() == PlatformModel.SEED_STACK.size()) {
            return whole;
        }
        Path subset = whole.resolveSibling("docker-stack.qits.partial.yml");
        Files.deleteIfExists(subset);
        Files.writeString(subset, ComposeTemplate.only(
                Files.readString(whole, StandardCharsets.UTF_8), deploy), StandardCharsets.UTF_8);
        ctx.log("  " + subset.getFileName() + ": " + deploy.size() + " of "
                + PlatformModel.SEED_STACK.size() + " services, the rest being deployer-managed");
        return subset;
    }

    /**
     * idp first: with the gate on, every call this run makes by hand needs a token — the release
     * announcements, the releases handed to the deployer, and the environment reconcile.
     * qits-deployments before anything asks it for an environment operation — it owns the topology
     * and the socket both, so nothing else can answer for it.
     * <p>
     * The edge comes up before any projected deployment route exists. Seed services are therefore
     * checked through their fixed qits-net aliases; public routing is only authoritative after
     * deployment events have been projected.
     */
    public Phase seedHealth() {
        return new Phase("seed-health", "wait for the seed services", ctx -> {
            String env = boot.config.envName();
            // DERIVED, not spelled: this pair used to be the only two addresses in this file
            // concatenated by hand, and they were bare because a platform service had no tier. Both
            // planes carry the qualifier now, so a literal here would be a name that stops
            // answering the day the bare alias is withdrawn — and nothing would say so but a wait
            // that times out.
            boot.awaitHealth(ctx, PlatformModel.wireAlias("idp", env)
                            + " (no host port, dialled on qits-net)",
                    () -> boot.http.get(boot.config.idpDialUrl() + "/q/health/ready", Map.of()));
            // THE PLATFORM CA AND THE CERTIFICATE'S WRITER (qits-3273), before the registry that
            // serves what it writes: its readiness includes its database and its CA.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.CERTIFICATES, env)
                            + " (the platform CA, on qits-net)",
                    () -> boot.http.get(boot.config.certificatesUrl() + "/q/health/ready",
                            Map.of()));
            // THE BYTE PLANE'S THREE, each at its own alias. They are polled together because they
            // fail together in the same way — a store, a cache and a git host are three services
            // now, and "the registry answers" stopped being one question at the split.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.ARTIFACTS, env)
                            + " (the store, on qits-net)",
                    boot.artifacts::health);
            boot.awaitHealth(ctx, "qits-platform-mirror (the caches, on qits-net)",
                    () -> boot.http.get(boot.config.mirrorUrl() + "/mirror/q/health/ready",
                            Map.of()));
            // BEFORE git-repos, which is two phases away and PUTs a repository per platform
            // repository against it. Its readiness includes the database it refuses to boot
            // without, which is exactly what those calls need.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.GITHOST, env)
                            + " (the git host, on qits-net)",
                    boot.githost::health);
            // THE PROJECTS, waited for beside the git host. Its readiness is its three databases,
            // which is what qits-project needs to ask it for the qits project — the project every
            // (storage id, name) pair is then registered under at the git host's registry.
            boot.awaitHealth(ctx, env + "-qits-projects (the projects, on qits-net)",
                    boot.projects::health);
            boot.awaitHealth(ctx, env + "-qits-ci (on qits-net)", boot.ci::health);
            boot.awaitHealth(ctx, PlatformModel.wireAlias("deployments", env) + " (on qits-net)",
                    boot.pd::health);
            // THE BUS, and it is waited for here rather than trusted to arrive: every green build
            // of this run travels ci -> outbox -> this service -> the deployer's subscriber, and
            // the first push is two phases away. Its fixed alias is available before the edge has
            // projected any deployment endpoint.
            //
            // No auth-plane probe below for it: it enforces no machine gate, so there is no tenant
            // to warm.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.EVENTS, env) + " (the bus, on qits-net)",
                    () -> boot.http.get(boot.config.eventsUrl() + "/q/health/ready", Map.of()));
            // THE CONTAINER ORCHESTRATOR, and it is waited for BEFORE the first pipeline of this
            // boot rather than trusted to arrive: qits-ci runs every step as a container it asks
            // this service for, so a pipeline that starts first has nowhere to run a step.
            //
            // At its OWN alias, the one exception to "everything through the edge", and for one
            // reason: there is no public route to this service and there must not be one. Every caller is a machine on qits-net, and a route would put a
            // socket-holding orchestrator behind the platform's public door. Health lives under
            // /containers/q because that is the service's own non-application root path, and
            // readiness includes the two databases it refuses to boot without.
            //
            // Its auth plane IS warmed below, and that note used to say the opposite: "nothing in
            // THIS run calls the orchestrator, so there is no first request to warm the tenant for
            // — the probe belongs with the change that makes ci a caller." This run is that change.
            // ci asks this service for every pipeline step now, and the first pipeline of this boot
            // is two phases away, so the first request to touch its OIDC tenant would be a build's.
            boot.awaitHealth(ctx, PlatformModel.wireAlias("containers", env)
                            + " (on qits-net, no public route)",
                    () -> boot.http.get("http://" + PlatformModel.wireAlias("containers", env)
                            + ":8080/containers/q/health/ready", Map.of()));
            // THE TARGETS' OWNER, in the seed since qits-1547: the localhost target registers with
            // it before the first release replay, and its readiness includes the two databases it
            // refuses to boot without.
            boot.awaitHealth(ctx, PlatformModel.wireAlias("system", env) + " (the targets, on "
                    + "qits-net)", boot.system::health);
            // THE SERVICE PHASE 1 GAINED (qits-889). Nothing in the seed window calls it, but it
            // is seed-deployed below at its release tag, and a seed-deploy waits on the deployment
            // row — a seed service that never came up is a cutover with nothing to hand over,
            // found here in one line rather than there in a timeout.
            // The Go service since qits-3354, at the health path its deployments.yml names.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.WORKSPACES, env)
                    + " (the workspaces, on qits-net)",
                    () -> boot.http.get("http://" + PlatformModel.wireAlias(PlatformModel.WORKSPACES,
                            env) + ":8080/workspaces/q/health/ready", Map.of()));
            // Health is not enough with the machine gate on: a freshly (re)created service
            // initializes its OIDC tenant lazily on the FIRST request, and if that races idp's own
            // restart, every request 500s for a few seconds — reads included. Poll one read per
            // guarded service until it answers non-5xx, so every phase after this one inherits a
            // warm auth plane.
            // WRITE-shaped probes, deliberately: a read does not initialize the OIDC tenant on
            // every service, so a read-probe can pass while the first real write still hits the
            // idp race and 500s.
            //
            // The probe CARRIES A BEARER, and that is the whole point of it. Nothing initializes
            // the tenant until a request actually presents a credential to validate — so an
            // unauthenticated body is rejected at validation (400) by a service whose auth plane is
            // still stone cold, and the probe passes having proved nothing. A junk bearer answers
            // 401 once the tenant is warm and 5xx before it. Measured, not assumed: `{}` with no
            // header answers 400 on both services, `{}` with one answers 401.
            boot.awaitHealth(ctx, env + "-qits-ci auth plane (junk bearer -> 401)",
                    () -> warmWhenGuardRefused(boot.http.postJson(
                            boot.config.ciUrl() + "/api/events/trigger", "{}", PROBE_BEARER)));
            // THE DOOR THIS RUN ACTUALLY USES, and that is why it is the probe: /events/
            // build-succeeded is gone from the deployer and answers 404, which reads as "not warm"
            // and would spin here for the phase's whole timeout.
            boot.awaitHealth(ctx, PlatformModel.wireAlias("deployments", env)
                            + " auth plane (junk bearer -> 401)",
                    () -> warmWhenGuardRefused(boot.http.postJson(
                            boot.config.platformDeploymentsUrl() + "/api/events/software-released",
                            "{}", PROBE_BEARER)));
            // THE ORCHESTRATOR'S, and it is the one probe here that is READ-shaped. The two above
            // are writes because a read on those services is unguarded and therefore never touches
            // the tenant; every route of qits-containers is guarded, reads included — a row says
            // which containers another module has running — so a listing presents the bearer and
            // initializes the tenant exactly as a write would. It is also the safer shape by a
            // wide margin: a write-shaped probe at a service whose writes START CONTAINERS is one
            // malformed body away from being a workload, and with the gate OFF it would answer 400
            // and spin here until the phase timed out. A read answers 401 warm, 200 with the gate
            // off, and creates nothing either way.
            //
            // At its own alias, like its health poll above: there is no gateway route to this
            // service and there must not be one. The owner in the path is ci's, because that is
            // whose inventory this stands in for.
            boot.awaitHealth(ctx, PlatformModel.wireAlias("containers", env)
                            + " auth plane (junk bearer -> 401)",
                    () -> warmWhenGuardRefused(boot.http.get(
                            "http://" + PlatformModel.wireAlias("containers", env)
                                    + ":8080/containers/api/containers/"
                                    + PlatformModel.wireAlias("ci", env),
                            PROBE_BEARER)));
        });
    }

    // --- the first account ------------------------------------------------------------------------

    /**
     * <b>THE KEY TO THE FIRST ACCOUNT, minted once per installation.</b> A person registers at
     * {@code /idp/register} with it, gets an admin, and the token is spent — so it is minted here,
     * printed by the closing report and recorded beside the client secrets.
     * <p>
     * <b>Once, and the recorded value is what makes it once.</b> The idp mints a fresh token on
     * every call and every one of them creates an admin, so a boot that minted on each rerun would
     * leave a pile of live keys to this platform behind it. A rerun that finds
     * {@code IDP_REGISTER_TOKEN} in {@code .qits-bootstrap.env} mints nothing — whether the first
     * account exists yet or not, which is the same answer for both and needs no question asked of
     * the idp. Deleting that line is how a lost token is replaced.
     * <p>
     * <b>Here because this is the first point the idp answers</b>, and a row it writes outlives
     * every redeploy after it — the store is postgres, not the container. It is dialled with the
     * BOOTSTRAP's static client: minting is a static client's right and a commissioned credential
     * may not make a person, and the bootstrap's is the one static pair this program holds. It was
     * the edge's until the seed clients moved to the idp — the edge's secret is the deployer
     * registry's now, and borrowing it here would mean reading a row back to make one call.
     * <p>
     * <b>A refusal warns and the boot goes on.</b> Nothing this platform runs waits on a person
     * registering, and while the sessions flip is off nothing even reads a session — so the cost of
     * an idp that answered badly is one line in the report and a rerun, never a failed bootstrap.
     */
    public Phase registerToken() {
        return new Phase("register-token", "mint the first account's register token", ctx -> {
            if (boot.state.registerTokenRecorded) {
                ctx.skip("an earlier run minted one — it is in " + BootstrapState.FILE_NAME);
            }
            String client = boot.state.bootstrapClientId;
            String secret = boot.state.bootstrapSecret == null ? "" : boot.state.bootstrapSecret;
            String url = boot.config.idpDialUrl() + "/api/register-tokens";
            ctx.status("POST " + url + " as " + client);
            Http.Response response = boot.idp.mintRegisterToken(client, secret);
            if (!response.ok()) {
                ctx.warn("no register token: " + url + " answered " + response.describe()
                        + ". The platform is up; nobody can register the first account until a "
                        + "token is minted, and a rerun asks again.");
                return;
            }
            String token = Json.text(Json.parse(response.body()), "token");
            if (token.isBlank()) {
                ctx.warn("no register token: " + url + " answered " + response.status()
                        + " with no 'token' field. A rerun asks again.");
                return;
            }
            // Recorded before it is printed: a token this run holds and never wrote down is a token
            // lost to a closed terminal, and the next run would mint a second one.
            BootstrapState state = new BootstrapState(
                    boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
            state.put(BootstrapState.REGISTER_TOKEN_KEY, token);
            state.write();
            boot.state.registerToken = token;
            // Not logged here. The closing report prints it once, where a person is reading.
            ctx.log("  minted and recorded in " + state.file());
            ctx.note("minted");
        });
    }

    /**
     * The register token's place in the closing report, in three states.
     * <p>
     * <b>A value is printed on the run that minted it and on no other.</b> A credential reprinted
     * by every boot is a credential on every screen and in every run log for the life of the
     * platform, and after the first run there is a better answer: it is in the state file, where
     * the pointer sends the reader. A run that minted nothing and found nothing recorded says
     * nothing here — its phase warned, which is where that belongs.
     */
    static List<String> registerLines(String registerUrl, String minted, boolean recorded,
            String stateFile) {
        if (minted != null && !minted.isBlank()) {
            return List.of(
                    "register:  THE FIRST ACCOUNT is made at " + registerUrl + ", with this token:",
                    "             " + minted,
                    "           ONE-TIME: it makes one user, an admin, and is spent. Printed here "
                            + "once and kept",
                    "           in " + stateFile + ".",
                    "           Sessions are OFF (qits.edge.sessions.enabled=false), so nothing "
                            + "asks for a login yet;",
                    "           the account and its passkey outlive the flip.");
        }
        if (recorded) {
            return List.of(
                    "register:  THE FIRST ACCOUNT is made at " + registerUrl + ". Its ONE-TIME "
                            + "token was minted by an",
                    "           earlier run and is IDP_REGISTER_TOKEN in " + stateFile + " — spent "
                            + "once an account exists.",
                    "           Delete that line and rerun to mint a fresh one.");
        }
        return List.of();
    }

    /**
     * The domain's place in the closing report: what the zone holds, and which certificate
     * qits-certificates holds.
     * <p>
     * <b>qits-dns keeps the zone, and this block reads it back</b> (qits-2293, qits-3256): the {@code dns:}
     * lines are passed in — {@link #dnsLines} over a Hetzner read and two lookups the summary made —
     * so the block stays a pure function of what was found.
     * <p>
     * <b>A failed order is a line here, not a failed boot.</b> The commonest reason is a record the
     * world has not seen yet, which fixes itself in minutes to hours and which this program can
     * neither hurry nor detect. qits-certificates retries by itself, so this block says where to
     * look.
     */
    static List<String> domainLines(String domain, String environment, Acme.Mode mode,
            String email, String certificate, List<String> projectSlugs, List<String> extraSans,
            List<String> dnsLines) {
        List<String> lines = new ArrayList<>();
        lines.add("domain:    " + domain + " — its zone is at Hetzner, and qits-dns writes every "
                + "record in it.");
        lines.addAll(dnsLines);
        lines.addAll(projectLines(projectSlugs, extraSans));
        lines.addAll(tlsLines(domain, mode, email, certificate, environment));
        return lines;
    }

    /** One name the closing report looked up: the addresses it got, or why it got none. */
    record Lookup(String name, List<String> addresses, String failure) {
    }

    /** The JVM's resolver, once, for the closing report. A failure is an answer, never a throw. */
    static Lookup lookup(String name) {
        try {
            List<String> addresses = new ArrayList<>();
            for (java.net.InetAddress address : java.net.InetAddress.getAllByName(name)) {
                addresses.add(address.getHostAddress());
            }
            return new Lookup(name, List.copyOf(addresses), null);
        } catch (Exception e) {
            return new Lookup(name, List.of(), e.toString());
        }
    }

    /**
     * <b>The {@code dns:} lines: what the zone holds and what a resolver answers</b> (qits-2293).
     * The RRSets the edge labelled {@code qits-exposure=public} and {@code =private}, counted and
     * named, then {@code node.<domain>} and {@code idp.qits.<domain>} as this host resolves them,
     * each held against the given address. A failed read or lookup, or an address that is not the
     * given one, is a line — never a failed boot: the platform is up, and this is evidence.
     * <p>
     * No wildcard is listed because none is wanted: the edge writes exact records only, and a
     * wildcard beside them is the mixed zone behind the qits-2273 and qits-2280 outages.
     */
    static List<String> dnsLines(String domain, String address, HetznerZone.Listing publics,
            HetznerZone.Listing privates, List<Lookup> lookups) {
        List<String> lines = new ArrayList<>();
        lines.add("dns:       qits-dns writes node." + domain + " (A " + address + "), the apex and "
                + "a CNAME per host; no wildcard.");
        lines.addAll(rrsetLines(HetznerZone.PUBLIC, publics));
        lines.addAll(rrsetLines(HetznerZone.PRIVATE, privates));
        int width = lookups.stream().mapToInt(l -> l.name().length()).max().orElse(0);
        for (Lookup lookup : lookups) {
            String name = lookup.name() + " ".repeat(width - lookup.name().length());
            if (lookup.failure() != null) {
                lines.add("             " + name + "  does NOT resolve here: " + lookup.failure());
            } else if (lookup.addresses().contains(address)) {
                lines.add("             " + name + "  resolves to " + String.join(", ",
                        lookup.addresses()) + " — the given address");
            } else {
                lines.add("             " + name + "  resolves to " + String.join(", ",
                        lookup.addresses()) + " — NOT the given address " + address);
            }
        }
        return lines;
    }

    /** One exposure's RRSets as a count and the names, wrapped; or why the zone was not read. */
    private static List<String> rrsetLines(String exposure, HetznerZone.Listing listing) {
        String head = "             " + exposure + " ".repeat(8 - exposure.length());
        if (listing == null) {
            return List.of(head + "not read: no QITS_DNS_HETZNER_TOKEN in this run");
        }
        if (!listing.ok()) {
            return List.of(head + "not read: " + listing.failure());
        }
        List<String> names = listing.rrsets().stream()
                .map(rrset -> rrset.name() + " " + rrset.type()).sorted().toList();
        List<String> lines = new ArrayList<>();
        lines.add(head + names.size() + " RRSets labelled " + HetznerZone.OWNER_LABEL + "="
                + exposure + (names.isEmpty() ? "" : ":"));
        String indent = "               ";
        StringBuilder line = new StringBuilder();
        for (String name : names) {
            if (!line.isEmpty() && indent.length() + line.length() + 2 + name.length() > 100) {
                lines.add(indent + line);
                line.setLength(0);
            }
            line.append(line.isEmpty() ? "" : ", ").append(name);
        }
        if (!line.isEmpty()) {
            lines.add(indent + line);
        }
        return lines;
    }

    /**
     * <b>Phase C's test: what {@code dns-records} waits to see listed</b>, as the list of what is
     * missing — empty when {@code node} A holds the address and the registry host is a CNAME to
     * {@code node.<domain>.}. Names are relative to the zone, the way Hetzner lists them.
     */
    static List<String> recordsMissing(HetznerZone.Listing listing, String domain,
            String address) {
        if (!listing.ok()) {
            return List.of("the zone was not read: " + listing.failure());
        }
        List<String> missing = new ArrayList<>();
        String registry = relativeName(EdgeAddresses.host(Boot.REGISTRY_LABEL, domain), domain);
        String target = "node." + domain + ".";
        Optional<HetznerZone.RrSet> node = rrset(listing, "node", "A");
        if (node.isEmpty()) {
            missing.add("no node A record");
        } else if (!node.get().values().contains(address)) {
            missing.add("node A holds " + node.get().values() + ", not " + address);
        }
        Optional<HetznerZone.RrSet> cname = rrset(listing, registry, "CNAME");
        if (cname.isEmpty()) {
            missing.add("no " + registry + " CNAME record");
        } else if (cname.get().values().stream().noneMatch(value -> absolute(value)
                .equalsIgnoreCase(target))) {
            missing.add(registry + " CNAME holds " + cname.get().values() + ", not " + target);
        }
        return missing;
    }

    /**
     * <b>What {@code dns-records} creates</b>: {@code node} A with the address and the registry host
     * as a CNAME to {@code node.<domain>.}, each only when no RRSet of that name and type is
     * listed. Node first, so the CNAME never points at nothing. A listed record with another value
     * is not here: it is not this run's to change.
     */
    static List<HetznerZone.RrSet> recordsToCreate(HetznerZone.Listing listing, String domain,
            String address) {
        List<HetznerZone.RrSet> create = new ArrayList<>();
        if (rrset(listing, "node", "A").isEmpty()) {
            create.add(new HetznerZone.RrSet("node", "A", List.of(address)));
        }
        String registry = relativeName(EdgeAddresses.host(Boot.REGISTRY_LABEL, domain), domain);
        if (rrset(listing, registry, "CNAME").isEmpty()) {
            create.add(new HetznerZone.RrSet(registry, "CNAME", List.of("node." + domain + ".")));
        }
        return create;
    }

    private static Optional<HetznerZone.RrSet> rrset(HetznerZone.Listing listing, String name,
            String type) {
        return listing.rrsets().stream().filter(rrset -> rrset.name().equalsIgnoreCase(name)
                && rrset.type().equalsIgnoreCase(type)).findFirst();
    }

    /** {@code registry.qits.<domain>} as the zone names it: {@code registry.qits}. */
    static String relativeName(String host, String domain) {
        return host.substring(0, host.length() - domain.length() - 1);
    }

    private static String absolute(String name) {
        return name.endsWith(".") ? name : name + ".";
    }

    /**
     * <b>The project tier, beside the records: what covers it.</b> The certificate is covered by
     * construction: the edge derives {@code *.<project>.<domain>} and
     * {@code *.<env>.<project>.<domain>} from qits-projects' ProjectCreated events. <b>A project
     * created after this boot needs nothing done to it.</b> The projects are counted against the
     * certificate's name budget rather than listed, because every one is covered.
     */
    private static List<String> projectLines(List<String> projectSlugs, List<String> extraSans) {
        List<String> lines = new ArrayList<>();
        lines.add("projects:  the edge derives *.<project>.<domain> and *.<env>.<project>.<domain> "
                + "as certificate");
        lines.add("           names from qits-projects' own ProjectCreated events, so every "
                + "project's hosts are");
        lines.add("           covered by construction. A PROJECT CREATED LATER IS COVERED TOO: its "
                + "creation event");
        lines.add("           triggers the edge's next order — no rerun of this boot, no restart "
                + "of the edge.");
        if (projectSlugs.isEmpty()) {
            lines.add("           No project list was read, so this run cannot count them. Nothing "
                    + "turns on that: the");
            lines.add("           certificate follows the events rather than this report.");
        }
        lines.addAll(sanBudgetLines(projectSlugs, extraSans));
        return lines;
    }

    /**
     * <b>The 100-name cap, and where this platform stands against it.</b> Let's Encrypt issues at
     * most 100 SANs on one certificate, and the derived set now grows with the PROJECTS — so the
     * number that used to be fixed is a number that moves while nobody is watching it. An order
     * that crosses the cap fails whole: every name goes down with it, not just the one that was
     * one too many.
     * <p>
     * Printed with the arithmetic rather than as a total, because the total answers "am I near it"
     * and the arithmetic answers "what will move it": {@code P*E} is the term that grows twice.
     */
    private static List<String> sanBudgetLines(List<String> projectSlugs, List<String> extraSans) {
        List<String> lines = new ArrayList<>();
        lines.add("sans:      the certificate holds 2 + P + P*E + extras names — the apex and "
                + "*.<domain>, one per");
        lines.add("           project, and one per project AND environment for the projects that "
                + "HAVE environments.");
        lines.add("           The old top-level per-environment tier is gone: an environment only "
                + "exists inside a");
        lines.add("           project. Let's Encrypt caps a certificate at 100, and an order over "
                + "the cap fails WHOLE,");
        lines.add("           taking the names that would have worked with it.");
        if (!projectSlugs.isEmpty()) {
            // E is this platform's environment count, and the edge is configured with exactly one:
            // QITS_EDGE_ENVIRONMENTS is ${ENV_NAME} on the seed stack, and the deployed edge serves
            // the one environment it is deployed into. The P*E term is an upper bound: a project
            // that supports no environments pays none of it, and which projects do is a live read
            // this report does not make.
            int projects = projectSlugs.size();
            int total = 2 + projects + projects + extraSans.size();
            lines.add("           Here E=1 and P=" + projects + " with " + extraSans.size()
                    + " extra, so at most " + total + " of 100.");
        }
        lines.add("           QITS_ACME_EXTRA_SANS is AD-HOC NAMES ONLY now — names outside those "
                + "shapes. The per-");
        lines.add("           project debt it used to carry is retired, so it is empty on an "
                + "ordinary platform.");
        lines.add("           This run resolved: " + (extraSans.isEmpty() ? "nothing"
                : String.join(", ", extraSans)));
        return lines;
    }

    /**
     * The certificate half, in the four states a run can end in: a staging certificate, a production
     * one, issuance switched off, and an order that did not go through. qits-certificates holds
     * and orders the certificate (qits-3273); until the Let's Encrypt one exists it serves a
     * TEMPORARY one signed by the platform CA, which platform services trust and browsers do not.
     */
    private static List<String> tlsLines(String domain, Acme.Mode mode, String email,
            String certificate, String environment) {
        List<String> lines = new ArrayList<>();
        String logs = "docker service logs " + PlatformModel.wireAlias(PlatformModel.CERTIFICATES, environment);
        if (Acme.Mode.STAGING.word().equals(certificate)) {
            lines.add("tls:       ISSUED — qits-certificates holds a Let's Encrypt STAGING "
                    + "certificate for " + domain + ".");
            lines.add("           A browser still refuses it: staging issues from an untrusted "
                    + "root. When you are");
            lines.add("           satisfied, rerun with QITS_ACME_MODE=production — NO redeploy by "
                    + "hand: the deployer");
            lines.add("           rolls each new certificate out to the services that serve it.");
            return lines;
        }
        if (Acme.Mode.PRODUCTION.word().equals(certificate)) {
            lines.add("tls:       ISSUED — qits-certificates holds a real Let's Encrypt "
                    + "certificate for " + domain + ".");
            lines.add("           Browsers accept it. It renews by itself, and the deployer rolls "
                    + "each new one out.");
            return lines;
        }
        if (mode == Acme.Mode.OFF) {
            lines.add("tls:       ISSUANCE OFF (QITS_ACME_MODE=off) — qits-certificates serves "
                    + "only its TEMPORARY");
            lines.add("           certificate, signed by the platform CA, which browsers reject. "
                    + "Rerun with");
            lines.add("           QITS_ACME_MODE=production to have it order one.");
            return lines;
        }
        lines.add("tls:       NOT ISSUED — the order did not go through, so qits-certificates "
                + "still serves its TEMPORARY");
        lines.add("           certificate, signed by the platform CA: platform services trust "
                + "it, browsers do not.");
        lines.add("           It orders over DNS-01 and keeps retrying by itself: it writes the "
                + "_acme-challenge TXT records");
        lines.add("           at Hetzner with QITS_DNS_HETZNER_TOKEN (the seed directly, the "
                + "deployed service through");
        lines.add("           qits-egress). The usual reasons are that token, qits-egress, or a "
                + "name in the dns: lines above");
        lines.add("           that does not resolve yet. No port has to reach this host for it — "
                + "port 80 plays no part.");
        lines.add("           Its log: " + logs + " (account " + email + ", "
                + mode.word() + ")");
        return lines;
    }

    // --- the cold-start publishes -----------------------------------------------------------------

    /** One image the store has to answer for: its repository and its tag. */
    record StoreImage(String repository, String tag) {

        /** The image as the host daemon pushes it, under the registry host. */
        String reference(String registryHost) {
            return registryHost + "/" + repository + ":" + tag;
        }
    }

    /** The step images and the target's runner image, in the order they are asked for and pushed. */
    static List<StoreImage> storeImages(String systemRunnerVersion) {
        return storeImages(systemRunnerVersion, List.of());
    }

    /**
     * The same, then the workspace-side images phase 1 built (qits-889) — the bases, the
     * workspace images, the projects daemons and the agents, at their pinned versions.
     */
    static List<StoreImage> storeImages(String systemRunnerVersion, List<StoreImage> workspace) {
        List<StoreImage> images = new ArrayList<>();
        for (String name : SeedPhases.STEP_IMAGES) {
            images.add(new StoreImage("qits/build-images/" + name, "latest"));
        }
        images.add(new StoreImage(SeedPhases.SYSTEM_RUNNER_IMAGE, systemRunnerVersion));
        images.addAll(workspace);
        return images;
    }

    /**
     * <b>THE STEP IMAGES AND THE RUNNER IMAGE, PUSHED INTO THE STORE — because a run is refused
     * until the store answers for them.</b>
     * <p>
     * A bootstrap builds {@code qits/build-images/*:latest} on the host daemon and tags them under
     * the registry host, which used to be enough: a step's {@code docker run} found the image
     * locally and pulled nothing. Since 2026-09-22 qits-ci pins each step image before it accepts
     * a run — a {@code HEAD} on the store's manifest, answered with a digest — and a store that
     * has never seen the tag answers 404, which is {@code UNRESOLVED} and no run at all. That is
     * every release replay of a bootstrap. So the images go into the store here, before the first
     * run is asked for. Since the CI step (qits-1547) the one a run really pins is
     * {@code qits/build-images/ci-slot:latest}: every step of a run executes in that one slot
     * container, and the others ride along for the repositories whose recipes still name them.
     * <p>
     * <b>The target's runner image rides with them for a different reason</b>: nothing pins it,
     * but a runner told to upgrade pulls {@code <registry>/qits/qits-system-runner:<version>}, and
     * the version this boot built is the one a store of a fresh platform would otherwise not hold.
     * <p>
     * <b>So do the workspace-side images phase 1 built (qits-889)</b>, and they are addressed the
     * runner's way — {@code qits/<image>:<release version>}: {@code qits/workspace} and
     * {@code qits/project-agent} at the versions qits-workspaces, qits-projects and qits-system pin,
     * which a target on another host pulls; {@code qits/projects-daemon}, beside its agent as its
     * release publishes it; and the two bases, {@code qits/workspace-base} and
     * {@code qits/build-images/node-browser-base}, which phase 4's release builds of those images
     * start {@code FROM} through the registry.
     * <p>
     * <b>Pushed by the HOST's daemon, through the edge</b>, to {@code registry.qits.<domain>} — the
     * path a release step's own push takes, and the only registry name there is. That is why this
     * phase sits after {@code registry-ready}, which proves that name serves its real certificate
     * (a push before it is refused, {@link #requireRegistryCertificate}), and why a push leaves the
     * local image knowing the digest the store will answer: the target finds the pinned reference
     * on the host and pulls nothing.
     * <p>
     * <b>The credential is the publishing one</b> — the {@code bootstrap-publish} client this boot
     * commissioned at the idp — as the client id and secret docker's token dance presents to the
     * edge in HTTP Basic (the edge validates that pair at the idp and hands docker a bearer), in a
     * {@code config.json} for {@code registry.qits.<domain>} in a directory of this phase's own — 0700, named with {@code --config}
     * and gone before the phase ends. The daemon's own config is nobody's to write: a login there
     * would outlive the boot and serve every docker user of the host.
     * <p>
     * <b>What the store already holds is left alone</b>, one image at a time. That is every rerun,
     * and it is what keeps a re-bootstrap of a live platform from writing a seed build over a
     * released {@code :latest}.
     */
    public Phase imagesPublish() {
        return new Phase("images-publish",
                "push the step, runner and workspace images into the registry", ctx -> {
            requireRegistryCertificate(boot);
            String registryHost = boot.registryHost();
            List<StoreImage> images = storeImages(SeedPhases.systemRunnerVersion(boot),
                    new SeedPhases(boot).workspaceStoreImages());
            List<StoreImage> missing = new ArrayList<>();
            for (StoreImage image : images) {
                boolean held = boot.artifacts.imagePublished(image.repository(), image.tag());
                ctx.log("  " + image.repository() + ":" + image.tag() + " — "
                        + (held ? "held" : "to push"));
                if (!held) {
                    missing.add(image);
                }
            }
            if (missing.isEmpty()) {
                ctx.skip("the registry holds all " + images.size() + " images");
            }
            for (StoreImage image : missing) {
                if (!boot.docker.imageExists(image.reference(registryHost))) {
                    throw new IllegalStateException(image.reference(registryHost) + " is neither "
                            + "in the registry nor on this host — rerun without QITS_SKIP_BUILD");
                }
            }
            push(ctx, registryHost, missing.stream().map(image -> image.reference(registryHost))
                    .toList());
            ctx.note(missing.size() + " pushed");
        });
    }

    /**
     * Each reference pushed by the host's daemon with the publishing credential, in a
     * {@code config.json} of a 0700 directory this call makes and removes — see
     * {@link #imagesPublish}, whose rules both pushing phases keep.
     */
    private void push(PhaseContext ctx, String registryHost, List<String> references)
            throws IOException {
        requireRegistryCertificate(boot);
        BootstrapPublishCredential.Pair pair = boot.publishPair(ctx);
        // createTempDirectory is 0700: the file it holds is a credential.
        Path config = Files.createTempDirectory("qits-docker-push-");
        try {
            if (pair != null) {
                Files.writeString(config.resolve("config.json"), SeedPhases.dockerConfigJson(
                                List.of(registryHost), pair.clientId(), pair.secret()),
                        StandardCharsets.UTF_8);
            }
            for (String reference : references) {
                ctx.status("pushing " + reference);
                Boot.must(boot.docker.run(pushCommand(config, reference, pair), ctx::log),
                        "the push of " + reference + " failed");
            }
        } finally {
            Files.deleteIfExists(config.resolve("config.json"));
            Files.deleteIfExists(config);
        }
    }

    /**
     * The seed image of one application as the deployer pulls it: {@code qits/<application>} at
     * the release tag — qits-deployments' {@code ImageRefs} convention, which a release run meets
     * by publishing exactly that, and which this phase meets by tagging the seed build so.
     */
    /**
     * <b>The hold every push passes through.</b> No push is made until {@code registry-ready} has
     * proved {@code registry.qits.<domain>} over a trusted certificate; a phase that got here
     * without it — a plan reordered, a placeholder still served — stops rather than pushing.
     */
    static void requireRegistryCertificate(Boot boot) {
        if (!boot.registryCertificateProven()) {
            throw new IllegalStateException("no push before " + boot.registryHost()
                    + " serves a certificate this host trusts: registry-ready has not passed, so "
                    + "the edge holds only its placeholder (or nothing) for that name. The push "
                    + "waits for the real certificate — rerun once registry-ready passes");
        }
    }

    static StoreImage seedStoreImage(String name, String version) {
        return new StoreImage("qits/" + PlatformModel.application(name), version);
    }

    /**
     * <b>THE SEED IMAGES, INTO THE STORE AT THEIR REAL RELEASE TAG — so the deployer can put them
     * live before the first build.</b>
     * <p>
     * A deployment is {@code <registry>/qits/<application>:<version>} and nothing else: the
     * deployer derives the reference from the version it is handed, reads the spec at that tag, and
     * pulls. The {@code seed-deploy-*} phases hand it each {@link PlatformModel#SEED_DEPLOYED}
     * application at its newest release, so that image has to be in the store under that tag —
     * and on a cold platform the only build of it there is, is the seed's
     * {@code qits/<name>:latest}, built from the tree the {@code sources} phase stood at that same
     * tag.
     * <p>
     * <b>THE VERSION IS THE REAL ONE, never a stand-in.</b> The deployer reads
     * {@code deployments.yml} at {@code refs/tags/<version>}, and a tag that is not there deploys
     * the defaults: no resources, no host labels.
     * <p>
     * <b>The seed content under a released tag is temporary, and the train is what replaces
     * it.</b> The release run of each of these repositories publishes {@code qits/<app>:<version>}
     * again from the same tag — OCI tags are mutable — and the deploy phase then puts that image
     * live. See {@link #deploy}.
     * <p>
     * <b>What the store already holds is left alone</b>, as {@link #imagesPublish} leaves it: that
     * is every rerun and every live platform, where the tag holds what a release run published,
     * and writing a seed build over it would be writing a placeholder over a release.
     * <p>
     * Inside the publish half of the boot, BEFORE {@code daemon-publish}: it presents the
     * publishing credential, which is handed back straight after the last publish.
     */
    public Phase seedImagesPublish() {
        return new Phase("seed-images-publish",
                "push the seed images into the registry at their release tag", ctx -> {
            requireRegistryCertificate(boot);
            String registryHost = boot.registryHost();
            Map<String, StoreImage> missing = new LinkedHashMap<>();
            int held = 0;
            for (String name : PlatformModel.SEED_DEPLOYED) {
                String version = PlatformModel.newestRelease(
                        boot.git.tagsNewestFirst(boot.state.repoDir(name), "main"));
                if (version.isBlank()) {
                    // The seed deploy says so and passes it by: there is no version to deploy.
                    ctx.log("  " + PlatformModel.repo(name) + " has no release tag reachable from "
                            + "main — nothing to push");
                    continue;
                }
                StoreImage image = seedStoreImage(name, version);
                // 404 AND NOTHING ELSE is "not there". Every other answer is a store that did not
                // say, and pushing on it would be pushing a seed build over whatever a release run
                // put under that tag — a placeholder written over a live platform's release.
                Http.Response answer = boot.artifacts.image(image.repository(), image.tag());
                if (!answer.ok() && answer.status() != 404) {
                    throw new IllegalStateException("the registry did not say whether it holds "
                            + image.repository() + ":" + image.tag() + " — " + answer.describe()
                            + ". Nothing is pushed over a tag the store may hold; rerun");
                }
                boolean inStore = answer.ok();
                ctx.log("  " + image.repository() + ":" + image.tag() + " — "
                        + (inStore ? "held" : "to push from qits/" + name + ":latest"));
                if (inStore) {
                    held++;
                } else {
                    missing.put(name, image);
                }
            }
            if (missing.isEmpty()) {
                ctx.skip("the registry holds all " + held + " seed-deployed images");
            }
            for (String name : missing.keySet()) {
                if (!boot.docker.imageExists(seedImageTag(name))) {
                    throw new IllegalStateException(missing.get(name).reference(registryHost)
                            + " is not in the registry and " + seedImageTag(name) + " is not on "
                            + "this host — rerun without QITS_SKIP_BUILD");
                }
            }
            List<String> references = new ArrayList<>();
            for (Map.Entry<String, StoreImage> entry : missing.entrySet()) {
                String reference = entry.getValue().reference(registryHost);
                Boot.must(boot.docker.tag(seedImageTag(entry.getKey()), reference, ctx::log),
                        "tagging " + seedImageTag(entry.getKey()) + " as " + reference
                        + " failed");
                references.add(reference);
            }
            push(ctx, registryHost, references);
            ctx.note(references.size() + " pushed, " + held + " held");
        });
    }

    /** The seed build of one application, as {@code SeedPhases.seedImage} tags it. */
    static String seedImageTag(String name) {
        return "qits/" + name + ":latest";
    }

    /**
     * One push. The credential is a file the command names and never an argument, so there is
     * nothing on this line to hide — it is masked all the same, against the day docker quotes a
     * config back in an error.
     */
    static Cmd pushCommand(Path config, String reference,
                           BootstrapPublishCredential.Pair pair) {
        Cmd push = Cmd.of(DockerArgv.push(Docker.BIN, config.toString(), reference))
                .timeout(Duration.ofMinutes(30));
        if (pair != null) {
            push.mask(pair.secret()).mask(SeedPhases.dockerAuth(pair.clientId(), pair.secret()));
        }
        return push;
    }

    /** The name the qits binary is published under in the store's daemon area. */
    static final String QITS_CLI_DAEMON = "qits-platform-access-cli";

    public Phase daemonPublish() {
        return new Phase("daemon-publish", "publish the ci-daemon and qits binaries to the registry", ctx -> {
            String sha = boot.state.daemonSha;
            if (sha == null || sha.isBlank()) {
                throw new IllegalStateException("no ci-daemon digest to publish");
            }
            int cli = publishCliBinaries(ctx);
            if (boot.artifacts.daemonPublished("qits-ci-daemon", sha)) {
                ctx.skip("qits-ci-daemon " + SeedPhases.shortSha(sha) + " already published"
                        + (cli > 0 ? ", " + cli + " qits binaries published" : ""));
            }
            Path binary = boot.state.daemonBinary;
            if (binary == null || !Files.isRegularFile(binary)) {
                throw new IllegalStateException("the daemon binary is neither on disk nor published"
                        + " — rerun without QITS_SKIP_BUILD");
            }
            ctx.status("uploading " + (Files.size(binary) / (1024 * 1024)) + " MB to "
                    + boot.artifacts.base() + "/daemons/qits-ci-daemon/" + SeedPhases.shortSha(sha));
            // THE LAST PUBLISH OF THE BOOT. Like store-seed and the image pushes above it, it meets
            // the stack's store, gated where the machine gate is on. It presents the publishing
            // credential store-seed commissioned — the same commission, minted afresh — and the
            // phase below hands that credential back.
            Http.Response response = boot.artifacts.publishDaemon("qits-ci-daemon", sha, binary,
                    boot.publishAuthorization(ctx));
            if (response.status() != 201) {
                throw new IllegalStateException("daemon publish answered " + response.describe());
            }
            ctx.log("  published qits-ci-daemon " + sha);
            ctx.note(SeedPhases.shortSha(sha) + (cli > 0 ? ", " + cli + " qits binaries" : ""));
        });
    }

    /**
     * THE qits BINARIES phase 1 built for the workspace bases (qits-889), where a base's release
     * build downloads its own: {@code artifacts/daemons/qits-platform-access-cli/<version>}. Same
     * credential as the ci-daemon's, HEAD before PUT; a version the store holds is left alone.
     *
     * @return how many were published
     */
    private int publishCliBinaries(PhaseContext ctx) throws IOException {
        int cli = 0;
        SeedPhases seed = new SeedPhases(boot);
        for (String version : seed.workspaceImages().cli()) {
            if (boot.artifacts.daemonPublished(QITS_CLI_DAEMON, version)) {
                ctx.log("  " + QITS_CLI_DAEMON + " " + version + " already published");
                continue;
            }
            Path file = seed.cliBinary(version);
            if (!Files.isRegularFile(file)) {
                throw new IllegalStateException("the qits binary " + version + " is neither on "
                        + "disk (" + file + ") nor published — rerun without QITS_SKIP_BUILD");
            }
            Http.Response answer = boot.artifacts.publishDaemon(QITS_CLI_DAEMON, version, file,
                    boot.publishAuthorization(ctx));
            if (answer.status() != 201) {
                throw new IllegalStateException(QITS_CLI_DAEMON + " " + version
                        + " publish answered " + answer.describe());
            }
            ctx.log("  published " + QITS_CLI_DAEMON + " " + version);
            cli++;
        }
        return cli;
    }

    /**
     * <b>The publish phase is over, so the publishing identity goes back.</b>
     * <p>
     * Only CI may publish to qits-artifacts (user ruling 2026-09-13). The bootstrap holds the one
     * exception and holds it for minutes: it commissions itself a {@code bootstrap-publish}
     * credential the first time it publishes and hands it back HERE, immediately after the daemon
     * binary — the last publish this program makes. Everything below this phase is a push, a
     * deployment or a read, and the store's own publishes from here on are release runs, which is
     * the ruling's whole point.
     * <p>
     * <b>It is not the only place the credential is handed back, and must not be.</b> A publish
     * that FAILED is exactly when a leaked publishing identity would be left standing, and a
     * failed phase means this one never runs — so {@code BootstrapCommand} calls the same
     * idempotent hand-back in its {@code finally}. This phase is what makes the lifetime short on
     * a boot that is going well; the {@code finally} is what makes it bounded on one that is not.
     */
    public Phase publishCredentialRelease() {
        return new Phase("publish-credential-release",
                "hand the bootstrap's publishing credential back to the idp", ctx -> {
            String outcome = boot.releasePublishCredential();
            if (outcome.isEmpty()) {
                ctx.skip("this run commissioned no publishing credential");
            }
            ctx.log("  " + outcome);
            ctx.note("handed back");
        });
    }

    /**
     * <b>EVERY REPOSITORY THIS PLATFORM HAS, created and given its public address in one pass.</b>
     * Creating one is a wire call: qits-githost keeps a repository as blobs in its own store, so
     * there is no volume to seed and nothing on disk to initialise. The PUT is idempotent — 201 when
     * this call created it, 200 when one was already there.
     * <p>
     * <b>Three acts per repository, and the order inside them is the whole design.</b> MINT a
     * storage id — an opaque UUID, {@link PlatformModel#seedStorageId} — then {@code PUT /git/<id>},
     * then hand the git host's registry the pair through its adopt route
     * ({@code POST /githost/api/projects/<projectId>/repositories/adopt}), before the next
     * repository is touched. Adoption last of the three because the registry pairs a name with a
     * bare that has to exist; adoption BEFORE ANY PUSH because a name resolves only through the
     * row, and a push to a name that resolves nowhere is a 404 rather than a repository.
     * <p>
     * <b>The registry is the git host's, not qits-projects'</b> (epic qits-3368). It used to be
     * qits-projects' alias table, copied to the git host on every change; the deployed
     * qits-projects no longer serves the adopt and by-name routes, and the git host serves both.
     * <p>
     * <b>It is the whole of what {@code register-repos} used to be, and it happens forty phases
     * earlier.</b> That phase hung off qits-projects' own deployment, sixth of seventeen, because
     * nothing before it could resolve a name — so every push of the boot's first half was
     * id-addressed and carried no name onto its event. qits-projects is a seed service since
     * 2026-08-21, so the {@code qits} project exists before the first push, the git host's
     * registry answers from the start, and {@code Boot.gitUrl} flips here, once, for the rest of
     * the run.
     * <p>
     * <b>THE ID IS RECORDED AS IT IS MINTED, NOT RE-DERIVED.</b> A UUID has nothing to derive it
     * from, so the pairing is written to {@code .qits-bootstrap.env} per repository — before the
     * next one is created — and read back at {@code recorded-state}. A run that lost it would
     * address bares it never made and leave the platform's history in the ones it had.
     * <p>
     * <b>A NAME THAT ALREADY RESOLVES IS NOT CREATED AGAIN, and that is what makes a rerun work at
     * all.</b> The deployed git host closes {@code /git/<id>} to everything but qits-projects'
     * client ({@code qits.githost.storage-client}), so this phase's own PUT is 403 there — it runs
     * before that deployment on a bootstrap from nothing and against a guarded host on every rerun.
     * Asking the git host's registry first — by the project's SLUG, the spelling its by-name
     * route resolves — costs nothing when the answer is yes, and the id it answers with is the one
     * this run then uses. A repository that is neither registered nor creatable fails
     * here with both facts named, which is the honest end of a rerun that added a repository to the
     * model after the cutover.
     */
    public Phase gitRepositories() {
        return new Phase("git-repos",
                "create the platform's repositories and register their names", ctx -> {
            // The seed stack can replace a same-tag githost task after seed-health observed the
            // previous task. Close that rollout race at the point that needs the service: every
            // PUT below is idempotent, but the first one must not be sacrificed to a brief socket
            // gap between Swarm tasks.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.GITHOST,
                    boot.config.envName()) + " before repository PUTs",
                    boot.githost::health);
            String projectId = boot.state.projectId;
            if (projectId == null || projectId.isBlank()) {
                throw new IllegalStateException("the " + PlatformModel.PROJECT + " project has no "
                        + "id on this run — qits-project is the phase that reads it, and nothing "
                        + "can be registered without one");
            }
            // A run that has the id but never read the slug (restored state, a test) asks under
            // the name the slug always is on a platform this program seeds.
            String projectSlug = boot.state.projectSlug == null || boot.state.projectSlug.isBlank()
                    ? PlatformModel.PROJECT : boot.state.projectSlug;
            BootstrapState recorded = new BootstrapState(
                    boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
            recorded.read();
            int created = 0;
            int adopted = 0;
            for (String name : boot.estate().repos()) {
                String repo = PlatformModel.repo(name);
                String known = boot.state.repositoryIds.get(repo);
                String resolved = resolvedStorageId(projectSlug, repo);
                if (resolved != null) {
                    // The git host already answers for this name, so the bare it points at exists
                    // and this run must not ask the storage scheme about it. The id it names wins
                    // over anything recorded: the row is what every clone url resolves through.
                    if (known != null && !known.equals(resolved)) {
                        ctx.warn(repo + " resolves to /git/" + resolved + " and this machine had "
                                + "recorded /git/" + known + ". The row wins — every push of this "
                                + "run goes to the bare the git host names, and the recorded one "
                                + "is left behind holding whatever an earlier run put in it");
                    }
                    boot.state.repositoryIds.put(repo, resolved);
                    recorded.putRepositoryId(repo, resolved);
                    recorded.write();
                    adopted++;
                    continue;
                }
                String id = boot.storageId(name);
                recorded.putRepositoryId(repo, id);
                // WRITTEN BEFORE THE BARE IS MADE, not after the loop: an id this run minted and
                // did not record is a bare nothing can address again.
                recorded.write();
                ctx.status("PUT " + boot.githost.gitUrl(id));
                Http.Response response = boot.githost.createRepository(id, boot.githostToken());
                if (response.status() == 403) {
                    throw new IllegalStateException("create of " + repo + " at /git/" + id
                            + " was refused: the git host serves its storage scheme only to "
                            + "qits-projects' client now, and the git host's registry holds no "
                            + "repository named " + repo + " under project " + projectSlug
                            + ". Add it through the platform, or unwrap and bootstrap again.");
                }
                if (response.status() != 200 && response.status() != 201) {
                    throw new IllegalStateException("create of " + repo + " answered "
                            + response.describe());
                }
                created += response.status() == 201 ? 1 : 0;
                register(ctx, projectId, projectSlug, repo, id);
                ctx.log("  " + repo + " -> /git/" + id
                        + (response.status() == 201 ? "  (created)" : "") + ", registered");
            }
            boot.state.repositoriesRegistered = true;
            ctx.log("  every push from here on is " + boot.config.gitHostUrl() + "/" + projectId
                    + "/<repo>");
            ctx.note(created + " created, "
                    + (boot.estate().repos().size() - created - adopted)
                    + " already there, " + adopted + " already registered");
        });
    }

    /**
     * <b>Where the public clone url of one repository comes into existence.</b> The pair is what it
     * actually is — the storage id the bare lives under, and the name the platform addresses it by —
     * and the git host's registry is the only place either fact is authoritative.
     * <p>
     * <b>No backup url is sent.</b> A row's url is the forge the repository is BACKED UP to, and
     * the git host refuses an absolute one while it holds no wrapper row with a backup url to check
     * it against ({@code 400 backup-url-refused}) — which is exactly the state of a fresh seed. Its
     * own wrapper reconcile derives the target later by folding {@code ../<name>.git} against the
     * wrapper's origin and says so with {@code SYNC_TARGET_UPDATED}: the same value this run used to
     * write, from the one party that can check it.
     * <p>
     * <b>A REFUSAL IS RE-ASKED AS THE QUESTION THAT MATTERS.</b> What this run owes the rest of the
     * train is that the name RESOLVES, so that is what is asked, and only an answer of no is a
     * failure. The adopt route is idempotent on the storage id, so a rerun costs one request.
     * <p>
     * <b>This run states no archetype (owner ruling 2026-11-03).</b> A repository's kind is never
     * derived from its name's role suffix or its directory again, and this was the last place that
     * derivation ran. The registry stores null for an adopted row with no archetype stated, and
     * it is filled in later, during the wrapper reconcile, from the repository's own
     * {@code .config/qits/repository.yml} — the repository's own word on what it is, not this run's
     * guess from where the wrapper happens to put it.
     */
    private void register(PhaseContext ctx, String projectId, String projectSlug, String repo,
            String id) {
        ctx.status("registering " + repo + " (/git/" + id + ") at the git host");
        Http.Response answer = boot.githost.adoptRepository(projectId, id, repo);
        if (!answer.ok() && resolvedStorageId(projectSlug, repo) == null) {
            throw new IllegalStateException("registering " + repo + " (/git/" + id
                    + ") at the git host under project " + projectId + " answered "
                    + answer.describe()
                    + ". Without it /git/" + projectId + "/" + repo + " resolves nowhere, and "
                    + "every push this run has left to make is to that address.");
        }
    }

    /**
     * <b>What this repository's name resolves to, or null.</b> Asked of the git host's own
     * registry under the project's slug — the table every public url is resolved through — so a
     * value here is proof that the public url serves rather than an inference from a row this run
     * wrote.
     * <p>
     * Every failure answers null — including a service that is not there. A name that cannot be
     * resolved is a name this run is about to register anyway.
     */
    private String resolvedStorageId(String projectSlug, String repo) {
        try {
            return storageIdIn(boot.githost.repositoryByName(projectSlug, repo));
        } catch (RuntimeException unreachable) {
            return null;
        }
    }

    /**
     * The storage id in a by-name answer — the top-level {@code repositoryId} beside the
     * {@code repository} row — or null when the name resolves to nothing.
     * <p>
     * Kept static and pure so the shape of that answer is provable without a platform: it is the
     * one read this run makes before deciding not to create a repository, so an answer read wrongly
     * is either a bare made twice or a rerun that re-PUTs everything.
     */
    static String storageIdIn(Http.Response answer) {
        if (!answer.ok()) {
            return null;
        }
        String id = Json.text(Json.parse(answer.body()), "repositoryId");
        return id.isBlank() ? null : id;
    }

    /**
     * The RELEASED artifacts, restored by re-establishing ONE SCM fact — the release tag — and then
     * asking qits-ci for the build that publishes it. The wrapper builds install RELEASED versions,
     * and a clean version only ever comes from a repo's release pipeline — the {@code release:}
     * phase of its {@code .config/qits/release.yml}; a post-receive publish on main produces a
     * prerelease nothing pins.
     * <p>
     * <b>The tag alone stopped being a trigger on 2026-09-04.</b> Every publisher's release recipe
     * declared {@code event: SCMPublishTag} when this phase was written, so
     * the push WAS the trigger; all eight select {@code SCMRelease} now, and a pushed tag announces
     * SCMPublishTag, which nothing selects any more. The phase waited its whole budget out for a
     * run that was never going to exist. So it pushes the tag and then says the one word that
     * starts the recipe, through qits-ci's manual door — the same call, the same event and the same
     * helper the deploy phases below use.
     * <p>
     * <b>That door announces nothing on the bus, which is what makes this safe now.</b> The
     * objection this phase was written around was real: a fabricated SCMRelease used to wake the
     * release train — a bump run in every consumer, each ending in a release call against a
     * qits-workspaces that is still minutes from being deployed — and every bootstrap left the same
     * red maintenance-branch runs behind. Two things closed that. qits-ci's trigger endpoint
     * evaluates recipes and records runs and publishes nothing, so the bus never carries this
     * event; and the upstream trains are retired — no recipe anywhere selects SoftwareRelease. The
     * bus SCMRelease qits-maintenance listens for is the one qits-workspaces publishes on a REAL
     * release, and this door does not emit it.
     * <p>
     * The recipe an event selects is read from MAIN on the git host, which is why every push
     * ({@link #push}) runs before any of these phases: a repository with no main there matches no
     * trigger file, and the announcement would start nothing.
     * <p>
     * <b>The version replayed is the last release tag reachable from main</b>, and a repository
     * carrying none STOPS THE BOOT. That is right rather than harsh, and it is right for the image
     * publishers too: what this phase exists to restore is a PIN, and a version nobody has minted
     * is a pin nothing holds — there is nothing to dangle, so a replay would be a guess about which
     * version to publish. The failure names the repository, and the fix is to cut a release
     * through qits-workspaces rather than to soften this phase.
     * <p>
     * <b>The newest release is not the only version the platform pins.</b> Consumer poms lag —
     * measured across the estate on 2026-09-05: 36 pins behind their producer's main — and a
     * lagging pin resolves fine on a platform whose store holds every version ever released and
     * nowhere at all on a fresh one. So every version of this publisher that
     * {@link eu.wohlben.qits.cli.bootstrap.platform.PinnedVersions} finds still pinned is replayed
     * too, oldest first and the newest last, on exactly the terms above — except for a publisher
     * that is also a {@link SeedPhases#SEED_LIBRARIES} entry, whose pinned versions the maven
     * publishes of phases 19-27 have already put in the store.
     */
    public Phase releaseReplay(String name) {
        String repo = PlatformModel.repo(name);
        return new Phase("release-" + name, "replay " + repo + "'s release tag", ctx -> {
            Path src = boot.state.repoDir(name);
            String version = boot.git.describeTag(src, "main");
            if (version.isBlank()) {
                throw new IllegalStateException(repo + " has no release tag reachable from main "
                        + "— nothing to replay");
            }
            ctx.log("  release tag " + version);
            // BY STORAGE ID, not by name: a ci run row is keyed by the id the announcing push
            // addressed, which is the git host's and not the platform's public one.
            String storageId = boot.storageId(name);
            // MAIN AS A BRANCH, never as HEAD: a restoring boot leaves this checkout detached at
            // its release tag, and what ci records on an event run is the head of MAIN as the git
            // host has it — which is the branch this run pushed, not the commit checked out here.
            String mainSha = boot.git.commitOf(src, "main");
            // THE OLDER VERSIONS SOMETHING STILL PINS, oldest first and the newest below them.
            // A pin is only as good as the registry behind it, and the newest release is not the
            // only version pinned: consumer poms lag, and a fresh platform's registry holds only
            // what this boot puts there. Each one is pushed and asked for exactly like the newest
            // — a tag the git host already has moves no ref and is passed over.
            //
            // NOT FOR A SEED LIBRARY, and that is the whole of the exclusion below. The maven
            // publishes of phases 19-27 already put every pinned version of those five in the
            // store, out of the same closure — so replaying their older tags here would buy the
            // registry nothing and cost the boot one full ci run per tag.
            int replayed = 0;
            int held = 0;
            if (!SeedPhases.SEED_LIBRARIES.contains(name)) {
                for (String pinned : boot.pinnedVersions(ctx).extraVersions(name)) {
                    if (pinned.equals(version)) {
                        continue;
                    }
                    if (replayTag(ctx, name, repo, src, storageId, pinned)) {
                        replayed++;
                    } else {
                        held++;
                    }
                }
            }
            // A replay whose run already went green has nothing left to publish, and re-running it
            // is not free: an image publisher rebuilds for half an hour. The published state is
            // what this phase exists to restore; already restored is a skip, not a rerun. The
            // question is asked by SHA, not version: the version lives on the trigger event and
            // the run row does not carry it. The sha is MAIN'S HEAD, not the tag's commit — an
            // event-triggered run is cloned at the head of main and recorded there (its script
            // checks the tag out itself, invisibly to the run row); matched against the tag's
            // commit, a repository whose main had moved past its release waited a full budget on a
            // run that had already succeeded — the second bus-only proving run, phase 36. The
            // CONFIG PATH is what keeps a follow-up bump run (also at main's head) from answering
            // for a release.
            if (!mainSha.isBlank() && boot.ci.greenReleaseRunAt(storageId, mainSha)) {
                ctx.skip("release " + version + " already ran green — the registry holds what "
                        + "this replay publishes"
                        + pinnedNote(replayed, held));
            }
            if (replayTag(ctx, name, repo, src, storageId, version)) {
                replayed++;
            } else {
                // The tag is here AND the registry holds what its run publishes, so there is
                // nothing left for this phase to restore. A restore re-establishes SCM state, and
                // this state stands.
                ctx.skip(version + " is already on the git host and published"
                        + pinnedNote(replayed, held));
            }
            ctx.note(version + pinnedNote(replayed - 1, held));
        });
    }

    /**
     * What a phase says about the versions BESIDE the newest one: how many it replayed and how many
     * the registry already held. Both numbers matter — a boot that replayed five npm versions and a
     * boot that found all five there did the same right thing and cost wildly different minutes.
     */
    static String pinnedNote(int replayed, int held) {
        if (replayed <= 0 && held <= 0) {
            return "";
        }
        return " (" + replayed + " pinned replayed, " + held + " already held)";
    }

    /**
     * <b>ONE version replayed: push its tag, ask qits-ci for the release build, wait for the run.</b>
     * The newest release and every older version something still pins go through here, so both are
     * restored the same way and neither can drift into a second recipe.
     *
     * <b>A tag that already stands is not proof of a publish.</b> A previous boot's run can have
     * built the image and then died pushing it, which is what happened to
     * {@code qits/workspace-base:2026.905.92439} on 2026-09-05: the rerun skipped that version and
     * every later phase that pulls it failed instead. So the skip asks the REGISTRY too, at the
     * coordinates the publisher's {@code release.yml} declares, and asks for the build again when a
     * package is missing — the tag needs no second push for that, only the announcement.
     *
     * @return whether this version was replayed. A version whose tag stands and whose packages the
     *         registry holds is passed over, and so is one whose packages cannot be addressed by
     *         the release version at all — the two npm publishers, whose semver is their own.
     */
    private boolean replayTag(PhaseContext ctx, String name, String repo, Path src,
                              String storageId, String version) throws Exception {
        // THE TAG FIRST, because the build checks it out. An ordinary push, one refspec, one tag.
        ProcessResult push = boot.push(ctx, repo + " " + version, src,
                boot.gitUrl(name),
                List.of("qits.token=" + boot.config.pushToken()),
                "refs/tags/" + version);
        if (upToDate(push)) {
            // NO REF MOVED, WHICH IS NOT THE SAME AS "PUBLISHED". An earlier boot pushed this tag
            // and asked for its build, and that build can have gone red AFTER the image was built
            // — measured on 2026-09-05, where qits-oci-workspace's run failed pushing
            // qits/workspace-base:2026.905.92439 and the rerun skipped a version the registry was
            // still missing, so every later phase that pulls it failed instead. The tag needs no
            // second push; the announcement below is the whole of what is left to do.
            List<String> missing = missingPackages(name, version);
            if (missing == null) {
                ctx.log("  " + version + " is already on the git host, and what its run publishes "
                        + "cannot be addressed by the release version — treating it as published");
                return false;
            }
            if (missing.isEmpty()) {
                ctx.log("  " + version + " is already on the git host and the registry holds what "
                        + "its run publishes");
                return false;
            }
            ctx.log("  " + version + " is on the git host but the registry has no "
                    + String.join(", ", missing) + " — asking for the build again");
        } else {
            ctx.log("  " + version + " pushed");
        }

        // AND THEN THE WORD THAT STARTS THE BUILD. The push used to be the whole trigger: the
        // release recipes selected `SCMPublishTag`, which a pushed tag announces by itself. Every
        // one of them selects `SCMRelease` since 2026-09-04, so the tag alone now starts nothing
        // and this phase waited its whole budget out for a run that was never going to exist.
        List<String> runs = announceRelease(ctx, name, src, version);
        if (runs.isEmpty()) {
            // Nothing selected the event, so nothing will publish this version. A warning rather
            // than a stop, exactly as the deploy phase treats the same answer: the publishers
            // behind this one still deserve their turn, and the pin that named this version will
            // say so when a build cannot resolve it.
            ctx.warn(repo + " has no release pipeline that selects its own SCMRelease, so nothing"
                    + " will publish " + version);
            return true;
        }
        String runId = runs.getFirst();

        // The same relay the deploy wait uses. A release run is a build too, and it was as
        // silent as the other one.
        CiLogStream ciLog = new CiLogStream(boot.ci, ctx);
        // BY RUN ID, which the door handed back. The old wait scanned the finished EVENT runs of
        // this repository for one at main's head that had executed the release file, because a
        // push-triggered run is nothing this phase holds a handle on. The door names the run it
        // started, so there is nothing left to identify it by guesswork.
        String status = Waiter.await(ctx, repo + "'s " + version + " release run",
                boot.config.releaseTimeout(),
                boot.config.pollInterval(), () -> {
                    ciLog.follow(runId);
                    String runStatus =
                            boot.ci.run(runId).map(run -> Json.text(run, "status")).orElse("");
                    if ("SUCCESS".equals(runStatus) || isRedRunStatus(runStatus)) {
                        return Waiter.Poll.done(runStatus, runStatus);
                    }
                    return Waiter.Poll.pending("release run "
                            + (runStatus.isBlank() ? "starting" : runStatus));
                });
        if (!"SUCCESS".equals(status)) {
            boot.ci.failedStepOutput(runId).ifPresent(output -> {
                ctx.log("  the step that stopped the run said:");
                output.lines().forEach(line -> ctx.log("    " + line));
            });
            throw new IllegalStateException(repo + " release run ended " + status
                    + " — the registry never got its package");
        }
        ctx.log("  " + repo + " released " + version);
        return true;
    }

    /**
     * <b>Which of this publisher's release packages the registry does NOT hold at this version</b> —
     * empty when it holds them all, and NULL when the question cannot be asked, which is a third
     * answer rather than a missing one.
     * <p>
     * The packages are the maven, npm and docker artifacts its {@code .config/qits/release.yml}
     * declares ({@link Estate#publishes}), every one addressed by the RELEASE version: a release
     * run publishes each of them at the tag it builds — the image publishers tag with the release
     * version itself, {@code qits/workspace-base:2026.905.92439} is the coordinate the workspace
     * daemon's build pins and the coordinate that release run pushes, and {@code
     * @qits/ui-components} publishes one version per release tag, so the packument's keys are that
     * repository's calvers. The seed's own {@code 0.0.4} npm publish is a different thing: a pinned
     * commit, not a release, and no release tag names it. A {@code daemon} or {@code docs} artifact
     * is no registry coordinate and is not asked about.
     * <p>
     * <b>A {@code publish: if-changed} artifact is not asked about either.</b> The registry is asked
     * for one exact version ({@code mavenPublished(group, artifact, version)}), and a release that
     * found such a module unchanged published nothing at its own version — the consumers keep the
     * older version they pin, which the pinned-tag replays restore. Counting it would call every
     * such release unpublished and ask for its build on every boot. When every artifact is
     * conditional — qits-runner-javalib's three — the question cannot be asked, which is the null
     * answer: the tag is all the evidence there is.
     */
    private List<String> missingPackages(String name, String version) {
        java.util.Set<Coordinate> packages = askable(boot.estate().publishes(name),
                boot.estate().publishedIfChanged(name));
        if (packages.isEmpty()) {
            return null;
        }
        List<String> missing = new ArrayList<>();
        for (Coordinate published : packages) {
            boolean held = switch (published.ecosystem()) {
                case MAVEN -> {
                    int colon = published.name().indexOf(':');
                    yield boot.artifacts.mavenPublished(
                            published.name().substring(0, colon).replace('.', '/'),
                            published.name().substring(colon + 1), version, "jar");
                }
                case DOCKER -> boot.artifacts.imagePublished(published.name(), version);
                case NPM -> boot.artifacts.npmPublished(published.name(), version);
                case GITLINK -> true;
                // Never published here: produces reads maven, npm and docker only.
                case GO -> true;
            };
            if (!held) {
                missing.add(published.name() + ":" + version);
            }
        }
        return missing;
    }

    /** The packages a release version must hold: its declared ones less the conditional ones. */
    static java.util.Set<Coordinate> askable(java.util.Set<Coordinate> published,
                                             java.util.Set<Coordinate> ifChanged) {
        java.util.Set<Coordinate> askable = new java.util.LinkedHashSet<>(published);
        askable.removeAll(ifChanged);
        return askable;
    }

    /**
     * <b>Does this version still need a build?</b> The whole decision, kept pure so the four cases
     * can be read without a registry.
     *
     * @param refMoved     whether the tag push moved anything — a fresh tag always needs its run
     * @param addressable  whether this publisher's packages can be named by the release version
     * @param packagesHeld whether the registry holds all of them
     */
    static boolean needsRelease(boolean refMoved, boolean addressable, boolean packagesHeld) {
        return refMoved || (addressable && !packagesHeld);
    }

    // --- the environment --------------------------------------------------------------------------

    /**
     * One standing environment — the one {@code --platform-env} names: the shared network and the
     * PLATFORM flag. NO applications array; registration is derived from the repository's
     * deployments.yml when a release enters.
     * <p>
     * <b>And no branch, because there is no such column any more.</b> An environment used to listen
     * to {@code environment/<name>} and a green build of that ref deployed into it. The entry is a
     * released VERSION now, so the deployer's entry tier is simply the row carrying the flag — the
     * branch is gone from the table, from the create body and from the update body, and an older
     * sender's is ignored rather than refused. Sending one would therefore be silent and mean
     * nothing.
     * <p>
     * The flag is not decoration; it is the whole of what makes this environment deploy anything.
     * There is exactly one, every release enters at it, and the platform plane is deployed into it
     * too — a platform service has a tier now, and only its wire alias stays bare.
     * <p>
     * RECONCILE, NEVER RECREATE. A DELETE tears down every container of the environment, which here
     * is the whole platform, the deployer included.
     */
    public Phase environment() {
        return new Phase("environment", "reconcile the '" + boot.config.envName()
                + "' environment in qits-deployments", ctx -> {
            // The seed restart can recreate the deployer moments before this call, and its OIDC
            // tenant needs a not-yet-recovered idp — a seconds-wide window where even reads 500.
            // Cutovers blip; callers retry. Bounded and visible, like every other wait here.
            IllegalStateException last = null;
            for (int attempt = 1; attempt <= 12; attempt++) {
                try {
                    reconcileEnvironmentOnce(ctx);
                    return;
                } catch (IllegalStateException e) {
                    last = e;
                    ctx.status("the deployer is not answering yet (attempt " + attempt + "/12) — "
                            + e.getMessage());
                    Thread.sleep(5_000);
                }
            }
            throw last;
        });
    }

    /**
     * <b>WHAT ONLY THIS INSTALLATION KNOWS, INTO THE DEPLOYER'S SETTINGS STORE</b> (qits-765).
     * <p>
     * The deployer takes every deployment's environment from its {@code pd_setting} rows and
     * nothing else — no extras file, no qits-configuration. So the values no image can ship (the
     * domain, the passwords this run generated, the port, the ACME account) are written here, one
     * {@code PUT /deployments/api/settings/{application}/{environment}/{key}} each, and
     * {@link DeploymentSettings} is the list.
     * <p>
     * <b>Where it sits is the whole of the ordering argument.</b> After {@code seed-health} and
     * {@code environment}, because the store is the running seed deployer's and the environment
     * reconcile is what proves it answers writes. Before the first {@code seed-deploy-*}, because
     * that is the first deployment the deployer makes: qits-githost and qits-projects are
     * seed-deployed with their rows, and the edge — last of the seed
     * deploys — needs its TLS and ACME rows or its cutover takes the certificate away. The
     * deployer's own rows are read at its self-update, last of the train. The seed deployer itself
     * never reads them: it was started from the stack file, before any store existed.
     * <p>
     * <b>Rerun-safe because a PUT is an upsert</b>: the same row written again changes nothing.
     * <b>No value is printed</b> — each line names the place and the key alone.
     */
    public Phase deploymentSettings() {
        return new Phase("deployment-settings",
                "write this installation's settings into qits-deployments", ctx -> {
            String env = boot.config.envName();
            String domain = boot.config.requiredDomain();
            Acme.Mode mode = Acme.mode(boot.config);
            List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                    new DeploymentSettings.Inputs(env, domain, boot.config.port(),
                            mode != Acme.Mode.OFF, mode.word(), Acme.email(boot.config, domain),
                            boot.config.dnsHetznerToken().map(String::strip).orElse(""),
                            PublicIp.of(boot.config), ExtraSans.of(boot.config, domain),
                            boot.state.pgSuperuserPassword, boot.config.pushToken(),
                            boot.state.daemonSha));
            for (DeploymentSettings.Setting setting : settings) {
                ctx.status("writing " + setting + " in " + env);
                Http.Response answer = boot.pd.putSetting(setting.application(), env,
                        setting.key(), setting.value(), setting.secret());
                if (!answer.ok()) {
                    // The status alone: the answer to a write echoes the row, and a plain row's
                    // value is in it.
                    throw new IllegalStateException("the deployer refused the setting " + setting
                            + " in " + env + ": HTTP " + answer.status());
                }
                ctx.log("  " + setting);
            }
            ctx.note(settings.size() + " settings");
        });
    }

    private void reconcileEnvironmentOnce(PhaseContext ctx) throws Exception {
            String name = boot.config.envName();
            Optional<String> existing = boot.pd.environmentId(name);
            if (existing.isPresent()) {
                // Re-asserts the platform flag, which is what carries a platform bootstrapped
                // before the flag existed onto it. Designating is a move on the deployer's side, so
                // asserting it on the row that already holds it changes nothing.
                patch(existing.get(), Json.object("platform", Json.verbatim("true")));
                boot.state.environmentId = existing.get();
                ctx.log("  reconciled the existing '" + name + "' environment");
            } else {
                refuseIfAnotherEnvironmentIsThePlatformOne(name);
                refuseIfAProjectAlreadyHasThisName(ctx, name);
                Http.Response created = boot.pd.createEnvironment(name, Boot.NETWORK);
                if (created.status() == 201) {
                    boot.state.environmentId = Json.text(
                            Json.parse(created.body()).path("environment"), "id");
                } else if (created.status() == 409) {
                    // Created between the listing above and this POST. Take the row and
                    // reconcile it.
                    String id = boot.pd.environmentId(name).orElseThrow(() ->
                            new IllegalStateException("environment create answered 409 but '"
                                    + name + "' is not listed"));
                    patch(id, Json.object("platform", Json.verbatim("true")));
                    boot.state.environmentId = id;
                } else {
                    throw new IllegalStateException("environment create answered "
                            + created.describe());
                }
            }
            ctx.log("  environment " + name + " (" + boot.state.environmentId + ") — network "
                    + Boot.NETWORK + ", the platform environment: every release enters here");
            ctx.note(name);
    }

    /**
     * A platform already stands here under another name: STOP.
     * <p>
     * This used to rename. A row called {@code qits} or {@code dev} — the names environments had
     * before they were named after tiers — was PATCHed onto the wanted name, which kept its
     * applications, its deployments and its containers rather than stranding them behind a second
     * row nothing deploys. That was right for a migration with two known names and one destination.
     * It is wrong for a knob: {@code --platform-env} makes any name reachable, so the rename would
     * fire on a re-bootstrap that simply mistyped, or on one deliberately naming a second tier.
     * <p>
     * And a rename is not what it looks like. The name is inside every wire alias, every deployed
     * container's name and every idp client id, so PATCHing the row leaves the platform running as
     * {@code <old>-qits-*} while every generated file addresses {@code <new>-qits-*}; the recorded
     * secrets are keyed by the old name too, so the idp would be handed clients nothing holds
     * credentials for. Not one of those is repaired by this phase, and half of them are only
     * repaired by redeploying everything.
     * <p>
     * So the boot stops with the two facts a person needs: what is standing here, and that
     * {@code unwrap} is the way out. Moving the plane on a LIVE platform is a different operation —
     * a PATCH on the deployer designating another tier, with the undeploy and redeploy that implies
     * — and it is deliberately not this.
     */
    private void refuseIfAnotherEnvironmentIsThePlatformOne(String wanted) {
        boot.pd.platformEnvironment().ifPresent(environment -> {
            String standing = Json.text(environment, "name");
            throw new IllegalArgumentException(
                    "The platform environment here is '" + standing
                            + "', and this boot asks for '"
                            + wanted + "'. Renaming it would leave every running container on "
                            + standing + "-qits-* aliases and orphan the recorded IDP_SECRET_"
                            + PlatformModel.clientKey(standing)
                            + "_* entries in .qits-bootstrap.env. Run `qits-bootstrap unwrap` first, or "
                            + "bootstrap with --platform-env " + standing + ".");
        });
    }

    /**
     * <b>A project already answers to this name: STOP.</b>
     * <p>
     * An environment name and a project slug are read at the same place. The edge takes at most the
     * first three labels of a Host header, and it asks position 1 whether it is an ENVIRONMENT
     * before it reads it as a PROJECT — so {@code <app>.<project>.<env>.<domain>}, an
     * application of a project, is decided at the same label {@code <app>.<env>.<domain>} spells
     * its tier at. Bootstrapping an environment called after an existing project makes every one of that
     * project's own names read as that tier's: the project label wins as an environment, the rest
     * of the name is taken for an apex, and its applications are served out of the wrong tier at a domain
     * that is not the domain.
     * <p>
     * <b>The other direction is closed at the source.</b> qits-projects is handed
     * {@code QITS_PROJECTS_RESERVED_SLUGS} and refuses every name on it, so a project cannot be
     * created into this collision. That list is wider than this phase's question: it carries the
     * environment names AND every label the platform publishes ({@code registry}, {@code idp}
     * and the rest — see {@link PlatformModel#reservedSlugs}), because a project slug
     * shadows a SERVICE label at position 0 as readily as it collides with a tier at position 1.
     * This phase closes the one direction that service cannot see: an environment named after a
     * project that is already there. Nothing here reserves a service label, and nothing needs to —
     * an environment is not read at position 0.
     * <p>
     * <b>It refuses rather than renames</b>, for the same reason the platform-environment check
     * beside it does — the name is inside every wire alias, every container name and every recorded
     * idp secret key, and none of that is repaired here.
     * <p>
     * <b>On the CREATE arm only, and that is the same line rerun-safety is always drawn on.</b> An
     * environment row that already stands is a platform that is already running under that name;
     * refusing its rerun would strand it rather than repair anything. What this stops is a NEW
     * environment being made into the collision, which is the only moment the choice is still open.
     * <p>
     * <b>A listing that does not answer blocks nothing.</b> The read is one line of evidence, not a
     * gate the boot has to pass through: qits-projects has answered several phases earlier for this
     * run to have got here at all, and refusing a boot because a report-grade read timed out would
     * be a worse failure than the one being prevented.
     */
    private void refuseIfAProjectAlreadyHasThisName(PhaseContext ctx, String wanted) {
        List<String> slugs = projectSlugs();
        if (slugs.isEmpty()) {
            ctx.log("  no project list was read, so the slug collision check is skipped");
            return;
        }
        environmentNameRefusal(wanted, slugs).ifPresent(refusal -> {
            throw new IllegalArgumentException(refusal);
        });
    }

    /**
     * The refusal an environment name earns from the project slugs, or empty. Pure so the rule is
     * provable without a platform.
     */
    static Optional<String> environmentNameRefusal(String wanted, List<String> projectSlugs) {
        String name = wanted.strip().toLowerCase(Locale.ROOT);
        return projectSlugs.stream()
                .filter(slug -> slug.strip().toLowerCase(Locale.ROOT).equals(name))
                .findFirst()
                .map(slug -> "A project on this platform is already called '" + slug + "', and "
                        + "this boot asks for an environment of the same name. The edge reads a "
                        + "host positionally now — <app>[.<env>].<project>.<domain> — so neither "
                        + "name takes the other's place and nothing misroutes; what is left is a "
                        + "pair of names no person can tell apart, ci." + name + "." + slug
                        + ".<domain> being that project's own ci in an environment called "
                        + "after it. This is the only moment either name can still be changed: "
                        + "bootstrap with --platform-env under another name, or rename the project "
                        + "first.");
    }

    private void patch(String id, String json) {
        Http.Response response = boot.pd.patchEnvironment(id, json);
        if (!response.ok()) {
            throw new IllegalStateException("environment " + id + " reconcile failed: "
                    + response.describe());
        }
    }

    // --- push, build, deploy — one application at a time -------------------------------------------

    /**
     * <b>STEP TWO: A SEED IMAGE PUT LIVE BY THE DEPLOYER, before this host's runner exists and
     * before the first build.</b>
     * <p>
     * The bootstrap goes in four steps, and this phase is the second: build locally everything the
     * platform needs; bring the platform up as it runs in steady state; start the runner; and only
     * then build. So each {@link PlatformModel#SEED_DEPLOYED} application is handed to
     * qits-deployments here exactly as it will be for the rest of its life — a released VERSION,
     * whose image the deployer pulls as {@code qits/<application>:<version>} and whose spec it reads
     * at that tag. The image under that tag is the seed build ({@code seed-images-publish} put it
     * there); the version is the real one.
     * <p>
     * <b>Through the manual door, because there is no build to announce it.</b>
     * {@code POST /deployments/api/events/software-released} is the deployer's own door for a
     * release nobody was listening for, and it takes the same {@code (application, version)} its
     * bus subscriber does. It is also not collapsed to the newest version, which is what lets the
     * train hand the SAME version over again once the release run has replaced the image — see
     * {@link #deploy}.
     * <p>
     * <b>RECORDED BEFORE IT IS HANDED OVER</b>, in {@code .qits-bootstrap.env}: once the deployer
     * holds a request for this version, the release run's own {@code SoftwareRelease} of it is not
     * newer and deploys nothing, so the train has to know to hand it over again — on this run, or
     * on a rerun after this process died in between. An application that was already live at this
     * version before this phase looked is not recorded: it is running a release, not a seed.
     * <p>
     * The bootstrap ingress is not retired here any more: no seed deploy takes its port 80
     * (qits-3273). It serves the progress page until it expires.
     */
    public Phase seedDeploy(String name) {
        String repo = PlatformModel.repo(name);
        String application = PlatformModel.application(name);
        return new Phase("seed-deploy-" + name, repo + ": deploy the seed image at its release tag",
                ctx -> {
            Path src = boot.state.repoDir(name);
            // Before anything is handed over, for the reason deploy() gives.
            String baselineRowId = boot.pd.newestDeployment(boot.state.environmentId, application)
                    .map(r -> Json.text(r, "id")).orElse(null);
            String version = restoreRelease(ctx, name);
            if (version.isBlank()) {
                return;
            }
            BootstrapState recorded = new BootstrapState(
                    boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
            recorded.read();
            if (alreadyLive(ctx, name, application, version)) {
                seedRecord(ctx, name, application);
                ctx.note("already live at " + version
                        + (recorded.seedDeployed(application).map(version::equals).orElse(false)
                                ? ", from its seed image" : ""));
                return;
            }
            recorded.putSeedDeployed(application, version);
            recorded.write();
            ctx.status("handing " + application + " " + version + " to the deployer");
            Http.Response answer = boot.pd.softwareReleased(boot.storageId(name),
                    boot.state.projectId, repo, application, version);
            if (!answer.ok()) {
                throw new IllegalStateException("the deployer refused " + application + " "
                        + version + " at its manual door: " + answer.describe());
            }
            ctx.log("  " + application + " " + version + " handed to the deployer — the seed "
                    + "image, until the train replaces it with its release run's");
            awaitDeployment(ctx, name, application, version, null,
                    boot.git.commitOf(src, "main"), baselineRowId, false);
            seedRecord(ctx, name, application);
        });
    }

    /**
     * <b>The private name of a service deployed before qits-dns, written into the public zone</b>
     * (qits-3261) — {@link SeedRecords}: {@code <host>.qits} A with the VIP the deployer just gave
     * it, in qits-dns's shape, so qits-dns and the services before it can resolve it, and qits-dns
     * adopts it unchanged. Asks the zone, never a resolver, for the reason {@link #dnsRecords}
     * gives. Any other application writes nothing.
     */
    void seedRecord(PhaseContext ctx, String name, String application) throws Exception {
        if (!SeedRecords.wanted(name)) {
            return;
        }
        String domain = boot.config.requiredDomain();
        String relative = SeedRecords.relativeName(name);
        String token = boot.config.dnsHetznerToken().map(String::strip).orElse("");
        if (token.isEmpty()) {
            throw new IllegalStateException("QITS_DNS_HETZNER_TOKEN is unset, so this run cannot "
                    + "write " + relative + "." + domain + " into the zone. Set it and rerun.");
        }
        PrivateEdgeResolvers.Vip vip = new PrivateEdgeResolvers(boot.docker).vip(application);
        if (vip.address() == null) {
            throw new IllegalStateException(application + " has no VIP on "
                    + Boot.PRIVATE_NETWORK + " (" + vip.why() + "), so " + relative + "."
                    + domain + " cannot be written. Rerun once it is deployed.");
        }
        HetznerZone zone = new HetznerZone(boot.http, token, domain);
        List<SeedRecords.Owned> owned = new ArrayList<>();
        for (String exposure : List.of(HetznerZone.PRIVATE, HetznerZone.PUBLIC)) {
            HetznerZone.Listing listing = zone.labelled(exposure);
            if (!listing.ok()) {
                throw new IllegalStateException("the zone was not read: " + listing.failure()
                        + " — rerun to write " + relative + "." + domain);
            }
            listing.rrsets().forEach(rrset -> owned.add(new SeedRecords.Owned(rrset, exposure)));
        }
        List<SeedRecords.Step> steps = SeedRecords.plan(owned, relative, vip.address());
        if (steps.isEmpty()) {
            ctx.log("  " + relative + " A " + vip.address() + " is in the zone already");
            return;
        }
        for (SeedRecords.Step step : steps) {
            Http.Response answer = switch (step.action()) {
                case CREATE -> zone.create(relative, step.type(), step.values(),
                        HetznerZone.PRIVATE);
                case SET_RECORDS -> zone.setRecords(relative, step.type(), step.values());
                case SET_EXPOSURE -> zone.setExposure(relative, step.type(), HetznerZone.PRIVATE);
                case CHANGE_TTL -> zone.changeTtl(relative, step.type());
                case DELETE -> zone.delete(relative, step.type());
            };
            String what = step.action().name().toLowerCase(java.util.Locale.ROOT) + " "
                    + relative + " " + step.type()
                    + (step.values().isEmpty() ? "" : " " + String.join(", ", step.values()));
            if (step.action() == SeedRecords.Action.CREATE && answer.status() == 409) {
                // An unlabelled record at the name: a person's, which qits-dns never touches either.
                ctx.warn(what + " answered 409: the zone holds an unlabelled record at "
                        + relative + ", which this run leaves alone. qits-dns and the services "
                        + "before it resolve that record, not " + vip.address() + ".");
                return;
            }
            if (!answer.ok()) {
                throw new IllegalStateException(what + " answered " + answer.describe()
                        + " — rerun to write it");
            }
            ctx.log("  " + what + " (qits-exposure=private, TTL " + HetznerZone.TTL + ")");
        }
    }

    /**
     * Sequential on purpose: each release build is a cold native build on the host daemon, and a
     * workstation rarely wants eight at once.
     * <p>
     * <b>TWO PUSHES AND ONE WORD, and the word is what deploys.</b> The third push is gone with the
     * ref it moved: {@code environment/<name>} is not a branch anything listens to any more, so
     * there is nothing to point at a commit. What a deployment comes from now is a RELEASE —
     * qits-deployments enters a deployment request from a {@code SoftwareRelease} and pulls
     * {@code qits/<app>:<version>} — so this phase re-establishes the two SCM facts a release is
     * made of and then asks for the release build:
     * <ol>
     *   <li><b>main, an ordinary push.</b> The trunk, and the tree qits-ci discovers a trigger file
     *       in. CI is gated only by release requests now, so there is no build for a push to queue
     *       and nothing left for a push option to suppress.
     *   <li><b>the newest release tag, quietly.</b> The stamp that says this commit is that
     *       release. It starts nothing by itself: a deployable's release recipe selects
     *       {@code SCMRelease}, not {@code SCMPublishTag}.
     *   <li><b>the {@code SCMRelease} itself</b>, through qits-ci's manual door, which runs that
     *       recipe: it checks the tag out, builds and pushes {@code qits/<app>:<version>}, and its
     *       green run announces the {@code SoftwareRelease} the deployer is waiting for.
     * </ol>
     * <b>A boot still RESTORES, and the restore is now the version rather than a ref.</b> The
     * platform comes back as its last released self because the version this phase names is the
     * newest release tag reachable from main — the same tag the {@code sources} phase already stood
     * the checkout at, by construction, so the seed container this deployment replaces was built
     * from the tree its successor is built from. A seed that applied a migration its successor has
     * never heard of leaves that successor crash-looping on Flyway validation.
     * <p>
     * <b>An unreleased main cannot deploy at all now, and {@code --ship-mains} is ignored.</b>
     * There is no sha-addressed image and no ref to point at one; the only coordinate the deployer
     * takes is a version, and versions are minted by the release flow in qits-projects. Local mains
     * are still pushed — that is what the flag always did first, and it is now what every boot
     * does — while the {@code sources} phase warns that the flag itself changes nothing. The
     * 2026-08-08 accident it was invented against cannot happen for a stronger reason than a flag:
     * unreleased code has no coordinate.
     */
    public Phase deploy(String name) {
        String repo = PlatformModel.repo(name);
        // THE DEPLOYER'S OWN KEY, and it is not the repository's name. qits-ci is built from
        // qits-ci-service, the row is written under the application, and the image is
        // qits/qits-ci — so a lookup by repository name matches no row and waits out its timeout.
        String application = PlatformModel.application(name);
        return new Phase("deploy-" + name, repo + ": push -> release build -> deploy", ctx -> {
            Path src = boot.state.repoDir(name);

            // BEFORE ANYTHING IS ANNOUNCED, and that is the whole point of where this line sits. A
            // terminal row carrying the baseline id belongs to an earlier run, not this one — but
            // the announcement below is what creates this one, and the deployer can write its row
            // before the read returns. Captured after, the baseline is this phase's OWN deployment:
            // every later poll calls it stale and the wait never ends on it. Found by the
            // 2026-08-07 teardown run, where qits-projects did exactly that.
            String baselineRowId = boot.pd.newestDeployment(boot.state.environmentId, application)
                    .map(r -> Json.text(r, "id")).orElse(null);
            // The run rows of this repository are keyed by its STORAGE id — what a push announced —
            // never by the name the deployer keys its own rows by.
            String storageId = boot.storageId(name);

            String version = restoreRelease(ctx, name);
            if (version.isBlank()) {
                return;
            }
            // MAIN'S HEAD, because that is where an event-triggered run is cloned and recorded —
            // the tag checkout is the release recipe's own business, invisible to the run row. Read
            // as the BRANCH, never as HEAD: this checkout stands at the release tag.
            String mainSha = boot.git.commitOf(src, "main");

            // A SEED IMAGE UNDER THIS VERSION IS NOT THIS VERSION, and "already live" must not be
            // asked of it: the row is ACTIVE at the right version and its container is healthy, so
            // the answer would be yes and the placeholder would stay for good. The record is what
            // tells the two apart — see seedDeploy.
            BootstrapState recorded = new BootstrapState(
                    boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
            recorded.read();
            Optional<String> seedVersion = recorded.seedDeployed(application);
            boolean seeded = redeploysAfterGreen(seedVersion, version);
            if (seeded) {
                ctx.log("  " + application + " runs its SEED image at " + version + " — the release "
                        + "run replaces it, and the version is handed to the deployer again once "
                        + "that run is green");
            } else if (alreadyLive(ctx, name, application, version)) {
                ctx.note("already live at " + version);
                return;
            }

            // ASK FOR THE BUILD, OR ASK FOR THE DEPLOYMENT — never both, and the question that
            // decides is whether the release pipeline has already run green at this commit. Green
            // means the image is published and the announcement was made to a platform that has
            // since been rebuilt; what is missing then is the deployment, not the build.
            String runId = null;
            if (!mainSha.isBlank() && boot.ci.greenReleaseRunAt(storageId, mainSha)) {
                ctx.log("  " + repo + "'s release run at " + SeedPhases.shortSha(mainSha)
                        + " is already green — qits/" + application + ":" + version
                        + " is published, so its SCMRelease is replayed to deploy it");
            }
            // ONE PATH, AND IT IS THE SCMRelease REPLAY. A green run at this sha means the image is
            // already published, which used to be a reason to ask the deployer for the version
            // directly — but there is no third state between "the right version is running" and
            // "it rebuilds", and the direct ask was the only way to file a deployment that the bus
            // had not announced. Replaying costs a build on a re-boot and buys one way in.
            List<String> runs = announceRelease(ctx, name, src, version);
            if (runs.isEmpty()) {
                // Nothing will publish the image, and nothing can be handed over instead: a
                // repository with no release recipe is a configuration error to fix, not a
                // deployment to force.
                ctx.warn(repo + " has no release pipeline that selects its own SCMRelease, so"
                        + " nothing will publish qits/" + application + ":" + version
                        + " and nothing will deploy it");
            } else {
                runId = runs.getFirst();
            }
            boolean landed = awaitDeployment(ctx, name, application, version, runId, mainSha,
                    baselineRowId, seeded);
            if (landed && seedVersion.isPresent()) {
                // The release run's image is what runs now — of this version, or of a newer one
                // than the seed's — so there is nothing left for a rerun to hand over again.
                recorded.putSeedDeployed(application, "");
                recorded.write();
            }
        });
    }

    /**
     * <b>Does this deployment hand its version to the deployer AGAIN once the release run is
     * green?</b> Only when that same version is running as a seed image — see {@link #seedDeploy}.
     * The deployer then holds a request for it already, so the run's own SoftwareRelease is not
     * newer and deploys nothing; the manual door is not collapsed that way, and two announcements
     * of one version are two deployments.
     * <p>
     * A seed deployed at an OLDER version is not this case: the newer release is newer, and the
     * bus deploys it like any other.
     */
    static boolean redeploysAfterGreen(Optional<String> seedVersion, String version) {
        return seedVersion.map(version::equals).orElse(false);
    }

    /**
     * <b>The two SCM facts a release is made of, on the git host: main, then the newest release
     * tag — both quietly.</b> Answers that version, or blank when the repository has none, which
     * has been WARNED here and leaves the caller nothing to deploy.
     * <p>
     * Both deploying phases start this way — the seed deploy of step two and the train's — and
     * both for the same reasons, which are the comments below. The EDGE's phases also retire the
     * bootstrap ingress here, after its source is safely up and before its service is created:
     * the two edges want the same host ports, and the cutover is a short closed interval, never
     * two authorities. Whichever of the two phases gets there first does it; the other finds
     * nothing to stop.
     */
    private String restoreRelease(PhaseContext ctx, String name) throws Exception {
        String repo = PlatformModel.repo(name);
        String application = PlatformModel.application(name);
        Path src = boot.state.repoDir(name);
        ctx.status("pushing " + repo + " to main");
        // THE BRANCH, NOT HEAD. A restoring boot leaves the checkout detached at the release
        // tag, so HEAD:refs/heads/main would push the RELEASE onto main — a rewind of the trunk
        // on the git host, refused as a non-fast-forward and wrong even where it was accepted.
        // The trunk is the local main branch and goes up as itself.
        boot.push(ctx, repo + " to main", src, boot.gitUrl(name),
                List.of("qits.token=" + boot.config.pushToken()),
                "main:refs/heads/main");

        // WHICH VERSION DEPLOYS, read after main is up so the commit it names is already in the
        // store. A fact about the checkout, which an earlier phase of this same run refreshed.
        //
        // THE NEWEST RELEASE, NOT THE NEAREST TAG, and the two are different questions: a
        // release cut on an older commit and tagged later is nearer in history while being
        // older. It is asked exactly as the `sources` phase asks it — one function,
        // PlatformModel.newestRelease over the version-sorted merged tags — because that phase
        // stood this checkout at a tag and built the seed image from it. A deployment of
        // another version is a successor whose Flyway lineage its own seed has already run
        // past.
        String version = PlatformModel.newestRelease(boot.git.tagsNewestFirst(src, "main"));
        if (version.isBlank()) {
            // Not a failed boot: the applications behind this one still deserve their turn, and
            // this is a fact about the repository rather than a contradiction in the platform.
            ctx.warn(repo + " has no release tag reachable from main, so there is no version to"
                    + " deploy — a deployment is qits/" + application + ":<version> and nobody"
                    + " has minted one. Cut a release through qits-projects and rerun");
            ctx.note("no release to deploy");
            return "";
        }
        ctx.log("  " + repo + " restores " + version);

        // ONE TAG, THE NEWEST, and that is a trade: pushing every tag would restore the whole
        // release history in one go, at one bus event and one full candidate sweep per tag
        // across every repository qits-ci knows. The older tags restore nothing this boot needs.
        ctx.status("pushing " + repo + " " + version);
        boot.push(ctx, repo + " " + version, src, boot.gitUrl(name),
                List.of("qits.token=" + boot.config.pushToken()),
                "refs/tags/" + version);

        return version;
    }

    /**
     * <b>The one word that starts a release build: an {@code SCMRelease} for this repository at the
     * version it is standing at, through qits-ci's manual door.</b> Answers the run it started, or
     * null when no recipe selected it.
     * <p>
     * <b>Why the bring-up says it at all.</b> On a live platform qits-projects publishes this event
     * when it creates a release tag, and everything downstream follows. A bootstrap has no release
     * to cut — it restores tags that were minted long ago — but the artifact the restore needs is
     * an IMAGE at the released version, and the release recipe is the only pipeline that publishes
     * one. So this hands qits-ci the event the recipe selects and nothing else: no new tag, no new
     * version, no release request. The RELEASE REPLAYS above say the same word for the same reason
     * since 2026-09-04, which is why this is one helper and not two.
     * <p>
     * <b>Both spellings of the name, because a real one carries both.</b> {@code repository} is the
     * row id and {@code repositoryName} the stable name, and a trigger file may match either; a
     * condition on the id path is evaluated against the name field whenever the payload has one.
     * The replay that omitted the second evaluated clean against nineteen repositories and matched
     * none — 200 with an empty run list, measured, third bus-only proving run.
     * <p>
     * <b>The run ids come back rather than one of them</b>, because the two callers say different
     * things when no recipe selected the event: a deployable asks the deployer for the version
     * anyway, a release publisher has nothing to fall back on.
     * <p>
     * <b>A refusal stops the boot.</b> The trigger evaluates on the request thread, so 200 means
     * the runs exist as the call returns and 503 means nothing was accepted — qits-ci's own
     * contract, written so a retry loses nothing. Three tries for the one measured refusal cause, a
     * candidate read meeting a service mid-cutover. Past that it is a misconfiguration, and
     * discovering it eighteen times over eighteen timeouts is an hour each; the boot stops with
     * qits-ci's own words instead.
     */
    private List<String> announceRelease(PhaseContext ctx, String name, Path src, String version) {
        String repo = PlatformModel.repo(name);
        // THE COMMIT THE TAG POINTS AT, peeled: a recipe declaring `sha: commitSha` records and
        // builds it, and one that does not is unaffected. Read from the checkout rather than asked
        // of the git host — the tag was pushed from here moments ago.
        // THE PROJECT BY ITS SLUG, not boot.state.projectId: a real SCMRelease names it so since
        // qits-2952 (qits-2909), and this replay sits beside those in the event store.
        String event = releaseEvent(PlatformModel.PROJECT, boot.storageId(name), repo, version,
                boot.git.commitOf(src, version));
        ctx.status("announcing " + repo + " " + version + " to qits-ci");
        Http.Response answer = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            answer = boot.ci.trigger(event);
            if (answer.ok()) {
                break;
            }
            ctx.log("  release announcement attempt " + attempt + " refused: " + answer.describe());
            sleep(5000);
        }
        if (answer == null || !answer.ok()) {
            throw new IllegalStateException("the SCMRelease for " + repo + " " + version
                    + " was refused by qits-ci: "
                    + (answer == null ? "no answer" : answer.describe()));
        }
        List<String> runs = CiApi.triggeredRunIds(answer);
        // ZERO RUNS FROM A REPOSITORY THAT PLAINLY DECLARES A RELEASE PIPELINE IS A RACE, NOT AN
        // ANSWER. Measured on the 2026-09-05 cold run: qits-containers' main had reached the git
        // host ten seconds earlier and dev-qits-githost had just been cut over, qits-ci answered 200
        // with no run and logged nothing for the event — its config read met the service
        // mid-cutover — and the boot took that as "no release pipeline" for good, so the deploy
        // ended IMAGE_MISSING. The checkout beside this program holds the declaration, so it can
        // tell the two apart: when the file declares a release phase, the announcement is repeated
        // a few times before the empty answer is believed. A repository that really declares none
        // still gets one call.
        for (int again = 1; runs.isEmpty() && again <= 5 && declaresReleasePhase(src); again++) {
            ctx.log("  " + repo + " declares a release phase but qits-ci started no run — "
                    + "asking again (" + again + "/5)");
            sleep(10_000);
            answer = boot.ci.trigger(event);
            if (answer.ok()) {
                runs = CiApi.triggeredRunIds(answer);
            } else {
                ctx.log("  release announcement refused: " + answer.describe());
            }
        }
        if (!runs.isEmpty()) {
            ctx.log("  release run " + String.join(", ", runs) + " started — a cold native build, "
                    + "be patient");
        }
        return runs;
    }

    /**
     * Does the checkout declare a release phase at all? Read from the file the seed pushed, which
     * is the file qits-ci reads from main's head: a declaration means the announcement has a
     * pipeline to start, and an empty answer from the door is then a read that failed rather than a
     * repository that publishes nothing.
     * <p>
     * <b>The question used to be "does the recipe select {@code SCMRelease}", and that grammar is
     * gone.</b> Every repository on the estate declares {@code .config/qits/release.yml} — SLOTS,
     * {@code release-request:} for phase one and {@code release:} for phase two, usually reached
     * through an {@code archetype:} qits-ci holds the steps for — and the hand-written trigger
     * pair that spelled {@code event: SCMRelease} survives nowhere. A file with no {@code event:}
     * key in it made this answer false forever, which is this guard dead with no symptom until the
     * race it exists for comes round again.
     * <p>
     * <b>A declared {@code archetype:} counts, and the asymmetry is deliberate.</b> A repository
     * may declare nothing but an archetype and its artifacts and still have a full publish phase,
     * because the steps live in qits-ci (shipped in qits-ci-service, or in a repository's own copy
     * at that path, at some revision this one checkout may not hold); this program reads one
     * checkout and still cannot resolve that, so it errs toward yes. The two costs
     * are not comparable: a false negative is the IMAGE_MISSING boot above, while a false positive
     * is at most five more announcements ten seconds apart against a repository that really has no
     * release phase — and each of those is one call to a door that publishes nothing.
     * <p>
     * A file that cannot be READ is the same trade one step further on: the declaration is there
     * and this program could not see it, which is exactly the case that must not be read as "no
     * release pipeline". Only an ABSENT file is a no.
     */
    static boolean declaresReleasePhase(Path src) {
        Path slots = src.resolve(CiApi.RELEASE_SLOTS);
        if (!Files.exists(slots)) {
            return false;
        }
        try {
            // Top-level keys only — a column-zero `release:` or `archetype:`. The anchoring is the
            // whole of the parsing and it is what keeps `release-request:` (phase one, QA, which
            // publishes nothing) and a nested `release:` inside somebody's script out of the answer.
            return Files.readString(slots).lines()
                    .anyMatch(line -> line.matches("(release|archetype):\\s*(\\S.*)?"));
        } catch (IOException e) {
            return true;
        }
    }

    /**
     * <b>The event itself, in the shape qits-workspaces really publishes.</b> This is the one
     * announcement this program makes that another service's committed trigger file has to select,
     * so the shape is pinned here and read out of the live event store rather than guessed:
     * {@code {branch, commitSha, projectId, repository, repositoryName, version}}.
     * <p>
     * <b>{@code projectId} is the project SLUG, not its UUID</b> (qits-3213). The events name
     * things by their logical id since epic qits-2909: qits-projects' own SCMRelease and qits-ci's
     * release and build events carry the slug, and every consumer reads either form. qits-ci's
     * trigger door does not read the field at all; it scopes by the caller and places a candidate
     * by its own catalogue.
     * <p>
     * <b>{@code repository} is the STORAGE UUID, not the name.</b> That is what a real event
     * carries, and it is what qits-ci's platform pass needs: {@code evaluatePlatform} looks the
     * payload's {@code repository} up among its candidates by name FIRST and by id second, and
     * during the seed window that catalogue is the git host's own listing, which answers ids and no
     * names at all. A name there therefore matched nothing and no platform pipeline ran. Selection
     * is unaffected: qits-ci aliases a condition on {@code repository} onto {@code repositoryName}
     * whenever the payload carries one, which is why a hand-written release trigger could spell
     * {@code repository: {exact: qits-…-service}} at all. No repository writes that line any more —
     * qits-ci composes the release document from {@code .config/qits/release.yml} and writes the
     * {@code when: [{repository: {exact: <public name>}}]} itself — and the alias is what keeps
     * this payload selecting it.
     * <p>
     * <b>{@code branch} is the TAG, not the release request's backing branch.</b> A real event
     * names {@code release/<uuid>}, and that branch is deleted in the same operation that creates
     * the tag — so a replay naming it would name a ref that no longer exists. The tag is a ref, it
     * is what {@code clone --branch} resolves, and it is the ref column a replayed run should read
     * as. Nothing consumes the field either way: every release recipe that declares {@code
     * checkout:} points it at {@code version}, and one that declares none builds main by
     * convention.
     */
    static String releaseEvent(String projectSlug, String repositoryId, String repoName,
                               String version, String commitSha) {
        // KEYS IN ALPHABETICAL ORDER, which is the order the bus stores them in: qits-eventstream's
        // canonical JSON sorts them, so a payload written this way reads identically to a real one
        // beside it in the event store.
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("branch", version);
        payload.put("commitSha", commitSha);
        payload.put("projectId", projectSlug);
        payload.put("repository", repositoryId);
        payload.put("repositoryName", repoName);
        payload.put("version", version);
        // A VALUE THIS RUN DOES NOT KNOW IS AN ABSENT KEY, never an empty string and never a JSON
        // null: absent is what a release published before the field existed looks like, which is
        // the case every reader already handles — `sha: commitSha` under `optional: true` falls
        // back to main's head rather than fetching the four characters `null`.
        String fields = payload.entrySet().stream()
                .filter(entry -> entry.getValue() != null && !entry.getValue().isBlank())
                .map(entry -> Json.quote(entry.getKey()) + ":" + Json.quote(entry.getValue()))
                .collect(Collectors.joining(","));
        return "{\"name\":\"SCMRelease\",\"payload\":{" + fields + "}}";
    }

    /**
     * "Is it live at this version?" has ONE answer now: the deployment row under this tier.
     * <p>
     * It had two while there were two planes. A platform service was read from its CONTAINER
     * instead — the deployer named it qits-pd-&lt;app&gt;-&lt;id8&gt; with the tier segment dropped
     * rather than filled, and that was the stronger evidence precisely because the row was keyed by
     * an absent environment. There is no absent environment left, so every application has a row
     * under a real tier and the container arm was reading the same fact the long way round.
     */
    private boolean alreadyLive(PhaseContext ctx, String name, String application, String version) {
        Optional<JsonNode> row = boot.pd.newestDeployment(boot.state.environmentId, application);
        if (row.isPresent() && "ACTIVE".equals(Json.text(row.get(), "status"))
                && version.equals(Json.text(row.get(), "version"))) {
            // The row alone is not proof: an unwrap keeps the deployer's volume, so rows survive
            // containers. Trusting a row whose container is gone skipped the dev plane on a warm
            // boot. The container named on the row must actually be running and not unhealthy.
            String containerName = Json.text(row.get(), "containerName");
            boolean running = !containerName.isBlank()
                    && boot.docker.ps("{{.Names}}|{{.Status}}").stream()
                            .map(line -> line.split("\\|"))
                            .anyMatch(parts -> parts.length >= 2
                                    && parts[0].equals(containerName)
                                    && !parts[1].contains("unhealthy"));
            if (running) {
                ctx.log("  " + application + " already ACTIVE at " + version);
                return true;
            }
            ctx.log("  " + application + " has an ACTIVE row at " + version
                    + " but its container is gone — redeploying");
        }
        return false;
    }

    /**
     * The container name of a platform service running this version, once docker says it is
     * serving. The health check is this port's one addition to the script: a running/unhealthy
     * container counted as live once, and the rollback that followed looked like a success.
     */
    private Optional<String> platformContainer(String name, String version) {
        return platformContainerAt(name, version).filter(container -> serving(container[1]))
                .map(container -> container[0]);
    }

    /**
     * The container of a platform service at this version as {name, docker's status text} — serving
     * or not, and preferring one that is.
     * <p>
     * The status travels with the name because whether the wait is over is one question and what to
     * SAY while it is not is another. "no healthy container at this version" never mentioned that
     * the container was there and restarting, so the operator could not tell a build that had not
     * finished from one that had crash-looped.
     */
    private Optional<String[]> platformContainerAt(String name, String version) {
        String prefix = PlatformModel.pdNamePrefix(name, boot.config.envName());
        // The swarm driver deploys a SERVICE under the wire alias, and swarm names its task
        // containers <service>.<slot>.<taskid> — no qits-pd- prefix anywhere. Matching only the
        // docker driver's names left this wait blind while the deployer's log said "Deployed …
        // into the platform": measured on the third flip boot, 44 minutes staring at a healthy
        // healthy task.
        String alias = PlatformModel.wireAlias(name, boot.config.envName());
        String[] notServing = null;
        // A pipe separator, deliberately: the process pipeline strips control characters — tabs
        // become spaces before a line reaches this loop (Ansi.clean), so a tab-separated format
        // parses as one field and no container ever matches. Found by the v3 proving run.
        for (String line : boot.docker.ps("{{.Names}}|{{.Image}}|{{.Status}}")) {
            String[] parts = line.split("\\|");
            // The seed stack owns the very first deployer service, so its swarm tasks carry the
            // stack prefix: qits_<alias>.<slot>.<taskid>. A self-update keeps that name — the
            // driver replaces the service in place — so the platform shape has THREE spellings.
            if (parts.length < 3
                    || !(parts[0].startsWith(prefix)
                            || parts[0].startsWith(alias + ".")
                            || parts[0].startsWith("qits_" + alias + "."))) {
                continue;
            }
            // A swarm task's image carries the manifest digest after the tag; the version this wait
            // matches is the TAG.
            String image = parts[1];
            int digest = image.indexOf('@');
            if (digest >= 0) {
                image = image.substring(0, digest);
            }
            if (!image.endsWith(":" + version)) {
                continue;
            }
            String[] container = {parts[0], parts[2]};
            if (serving(container[1])) {
                return Optional.of(container);
            }
            // A cutover has two containers at one version for a moment; keep looking past the one
            // that is not serving, and remember it in case none of them is.
            notServing = notServing == null ? container : notServing;
        }
        return Optional.ofNullable(notServing);
    }

    /**
     * Does docker's status text say this container is SERVING?
     * <p>
     * Where there is a healthcheck its verdict is the only one worth reading: {@code (healthy)} ends
     * the wait, {@code (health: starting)} and {@code (unhealthy)} are both "not yet". Neither is a
     * failure decided here — the phase's own timeout bounds this wait, and a container still
     * starting is precisely what a wait is for.
     * <p>
     * Where there is no healthcheck there is no verdict, so being Up is the whole test. That also
     * settles {@code Restarting (1) 4 seconds ago}, which carries no health suffix and is not Up.
     * A crash-looping container used to pass this test: on the first PG-era bootstrap, phase 39
     * reported qits-platform-idp "ACTIVE qits-pd-qits-platform-idp-f325ef80" while the deployer's
     * own gate was marking that same deployment FAILED. The boot marched on and stalled two phases
     * later.
     */
    static boolean serving(String status) {
        String text = status.toLowerCase(Locale.ROOT);
        if (text.contains("(healthy)")) {
            return true;
        }
        if (text.contains("health: starting") || text.contains("unhealthy")) {
            return false;
        }
        return text.startsWith("up");
    }

    /**
     * Did this push move NOTHING? Two phases ask it and both act on the answer, so it is one
     * function: a deploy push that moved nothing announced no build, and a tag push that moved
     * nothing announced no release.
     * <p>
     * git spells it "Everything up-to-date" — hyphens. Matching only the spaced form meant no event
     * was ever posted for an unchanged repo: environment applications were rescued by the stale-row
     * replay, and a platform service hung for its whole timeout on an event nobody sent. Found by
     * the tenth proving run. Match both spellings, and read the TAIL as well as the captured head:
     * git says it last, and a long push fills the capture.
     */
    static boolean upToDate(ProcessResult push) {
        String text = (push.tailText(50) + "\n" + push.out()).toLowerCase(Locale.ROOT);
        return text.contains("up to date") || text.contains("up-to-date");
    }

    /**
     * WHAT A DEPLOYMENT ROW AT THE PUSHED SHA SAYS, or null while it says nothing yet and the wait
     * goes on. Kept pure so the deployer's status vocabulary can be read without a deployer.
     * <p>
     * The shape of the answer carries its meaning: the wait notes an outcome that starts with
     * ACTIVE and WARNS about every other one, so a terminal row reads
     * {@code DEPLOY <status>: <detail>} and ends the boot's wait as a warning. That is this
     * program's posture — a deployment that did not land does not abandon the applications behind
     * it — and it is the same answer for all five terminal words.
     */
    static String deploymentVerdict(String status, String containerName, String detail) {
        if ("ACTIVE".equals(status)) {
            return "ACTIVE " + containerName;
        }
        if (TERMINAL_DEPLOYMENT_STATUSES.contains(status)) {
            return "DEPLOY " + status + ": " + (detail.isBlank() ? "no detail" : detail);
        }
        return null;
    }

    /**
     * The wait: the release build, then the deployment it announces.
     * <p>
     * <b>{@code runId} is the run this phase started, or null when it started none</b> — the
     * already-green arm and the no-recipe arm both hand the deployer the release directly and have
     * no build to watch. A known id is a better question than the old baseline dance: it is read
     * whole ({@code GET /ci/api/runs/{id}} carries the status beside the steps), so a repository
     * holding several runs at one commit cannot answer for another.
     * <p>
     * {@code runSha} is main's head, and it is only for the operator's line: an event-triggered run
     * is cloned and recorded there while the release recipe checks the tag out itself.
     * <p>
     * {@code handOverAfterGreen} is the one case where this wait says something to the deployer:
     * see {@link #redeploysAfterGreen}.
     *
     * @return whether the deployment landed ACTIVE; every other ending has been warned here
     */
    boolean awaitDeployment(PhaseContext ctx, String name, String application, String version,
            String runId, String runSha, String baselineRowId, boolean handOverAfterGreen) {
        boolean[] handedOver = {false};
        CiLogStream ciLog = new CiLogStream(boot.ci, ctx);
        DeployLogStream pdLog = new DeployLogStream(boot.docker, ctx, application,
                PlatformModel.wireAlias("deployments", boot.config.envName()),
                PlatformModel.pdNamePrefix("deployments", boot.config.envName()));
        long interval = boot.config.pollInterval().toMillis();
        String target = "a deployment row for " + application + " at " + version + " in "
                + boot.config.platformDeploymentsUrl() + "/api/deployments";
        try {
            String outcome = Waiter.await(ctx, target, boot.config.deployTimeout(),
                    boot.config.pollInterval(), () -> {
                        // The deployer's account of this application, before the verdict is read, so
                        // "what is it doing" is answered in the same breath as "is it done".
                        pdLog.follow();
                        String deploymentState = "no row yet";
                        {
                            Optional<JsonNode> row = boot.pd.newestDeployment(
                                    boot.state.environmentId, application);
                            if (row.isPresent()) {
                                String status = Json.text(row.get(), "status");
                                deploymentState = status.isBlank() ? "PENDING" : status;
                                boolean stale = Json.text(row.get(), "id").equals(baselineRowId);
                                if (version.equals(Json.text(row.get(), "version")) && !stale) {
                                    String verdict = deploymentVerdict(status,
                                            Json.text(row.get(), "containerName"),
                                            Json.text(row.get(), "detail"));
                                    if (verdict != null) {
                                        return Waiter.Poll.done(verdict, status);
                                    }
                                }
                                if (stale) {
                                    // Whatever the word is. A stale row is tolerated by its ID, not
                                    // by its status, so every terminal status gets the same
                                    // "an earlier run left this" reading and none of them ends this
                                    // phase's wait.
                                    deploymentState = "stale " + deploymentState
                                            + " row from an earlier run";
                                }
                            }
                        }
                        // Read the build out loud while it runs, and read its status from the same
                        // row. The relay reads the run on this same interval and turns itself off
                        // rather than failing; a run this phase did not start is not followed at
                        // all, because an earlier one's log says nothing about what is waited for.
                        ciLog.follow(runId);
                        String runStatus = runId == null ? ""
                                : boot.ci.run(runId).map(r -> Json.text(r, "status")).orElse("");
                        if (isRedRunStatus(runStatus)) {
                            boot.ci.failedStepOutput(runId).ifPresent(output -> {
                                ctx.log("  the step that stopped the run said:");
                                output.lines().forEach(line -> ctx.log("    " + line));
                            });
                            return Waiter.Poll.done("RELEASE BUILD " + runStatus, runStatus);
                        }
                        // <b>A green run with no deployment row is WAITED OUT, never handed
                        // over.</b> qits-ci publishes SoftwareRelease when the run closes and the
                        // deployer's subscriber is DURABLE, so the frame is owed rather than lost
                        // even when the deployer is mid-cutover — which it is, because the deployer
                        // is an application this boot redeploys. The hand-over that used to run
                        // here after a minute was impatience, and it was the only caller of an
                        // intake that could file a deployment the bus had not announced. What
                        // catches up is the consumer's own sweep.
                        //
                        // <b>With ONE exception, and it is not impatience: a version that runs as
                        // a seed image.</b> The deployer already holds a request for it — the seed
                        // deploy's — so the run's SoftwareRelease is not newer and no sweep will
                        // ever deploy it. The run has just published the real image under the same
                        // tag, and the manual door is the only way to put it live: once, the moment
                        // the run is green, and never before it.
                        if (handOverAfterGreen && !handedOver[0] && "SUCCESS".equals(runStatus)) {
                            handedOver[0] = true;
                            Http.Response answer = boot.pd.softwareReleased(boot.storageId(name),
                                    boot.state.projectId, PlatformModel.repo(name), application,
                                    version);
                            if (!answer.ok()) {
                                return Waiter.Poll.done("REDEPLOY REFUSED: the deployer's manual "
                                        + "door answered " + answer.describe(), "refused");
                            }
                            ctx.log("  release run green — " + application + " " + version
                                    + " handed to the deployer again, so its release image "
                                    + "replaces the seed's");
                        }
                        return Waiter.Poll.pending((runId == null ? ""
                                : "release build " + (runStatus.isBlank() ? "starting" : runStatus)
                                        + (runSha.isBlank() ? ""
                                                : " at " + SeedPhases.shortSha(runSha)) + ", ")
                                + "deployment " + deploymentState);
                    });
            if (outcome.startsWith("ACTIVE")) {
                ctx.log("  " + application + " " + outcome);
                ctx.note(outcome);
                return true;
            }
            ctx.warn(application + " " + outcome);
            return false;
        } catch (TimeoutException e) {
            // The script's posture: a deployment that never lands is a warning on an otherwise
            // finished boot, not a reason to abandon the applications behind it.
            ctx.warn(application + ": no terminal deployment after "
                    + boot.config.deployTimeout().toSeconds() + "s (the release build may still be "
                    + "running — watch docker ps and docker logs qits-ci)");
            return false;
        } catch (Exception e) {
            throw new IllegalStateException("waiting for " + application + " failed: " + e, e);
        }
    }

    /**
     * Only the GUARD's own answers count as warm. 401 and 403 are the token being read and refused,
     * which is the thing being waited for; a 400 or a 404 is the request never reaching the guard,
     * and treating those as warm is what let a cold auth plane through — the release replay's
     * authenticated call was then the first request to touch OIDC, and it 500'd.
     */
    private static Http.Response warmWhenGuardRefused(Http.Response response) {
        return response.status() == 401 || response.status() == 403
                ? new Http.Response(200, "auth plane warm (" + response.status() + ")")
                : response;
    }

    /**
     * A ci run that ended red. Three words and qits-ci writes all three: {@code FAILED} is a step
     * that returned non-zero, {@code CONFIG_ERROR} a recipe that could not be read, and
     * {@code TIMED_OUT} a step aborted at its deadline. A word missing from here reads as "still
     * running", so the wait sits on a finished run for its whole timeout.
     */
    static boolean isRedRunStatus(String status) {
        return "FAILED".equals(status)
                || "CONFIG_ERROR".equals(status)
                || "TIMED_OUT".equals(status);
    }

    // BOTH RE-ANNOUNCEMENTS ARE GONE NOW, and the rule they served is not.
    //
    // "An announcement the platform makes once, this program re-makes once" had two halves and
    // neither survives. The RELEASE half was postSoftwareReleased, which handed the deployer a
    // SoftwareRelease over its HTTP intake when a green run's own frame had not produced a
    // deployment row yet. That intake is gone from the deployer and this was its only caller. It
    // was never needed: the deployer's subscriber is DURABLE, so a frame offered while the deployer
    // was mid-cutover is owed and picked up by its own sweep — waiting is the whole fix, and the
    // hand-over was impatience wearing a recovery's clothes. What it did buy was a way to file a
    // deployment the bus had never announced, which is how an IMAGE_MISSING row gets written for a
    // version whose image is still building.
    //
    // The PUSH half is retired, because there is no longer an announcement to lose: qits-githost
    // writes SCMPublishCommit to its outbox inside the push's own transaction, and qits-ci's
    // durable listener reads it back after any outage of its own. POST /ci/api/events/post-receive
    // is gone from that service too. A push starts nothing this boot waits for in any case — CI is
    // gated only by release requests now, so no push this program makes starts a build at all.

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * <b>One repository the boot hosts and does not deploy, pushed to the git host</b> — main, by
     * the same protected-main bootstrap door every push takes. A deploy pushes in its own phase;
     * everything else the derivation hosts ({@link BootOrder#pushes}) comes through here, before
     * the first replay, for two reasons: a deployable's gitlinks to its frontend have to be
     * advertised before CI clones it (qits-ci points at qits-spa-ci, and pushing that SPA after the
     * train makes the git host correctly refuse CI's request for an unadvertised object), and a
     * replay's recipe is read from MAIN on the git host, so a repository with no main there matches
     * no trigger file. There is deliberately no deployment lookup, image replay or health wait: none
     * of these is an application of the deployer. A push starts no build either — CI is gated only by
     * release requests.
     */
    public Phase push(String name) {
        String repo = PlatformModel.repo(name);
        return new Phase("push-" + name, "push " + repo + " to the git host", ctx -> {
            Path src = boot.state.repoDir(name);
            ctx.status("pushing " + repo);
            ProcessResult result = boot.push(ctx, repo + " main", src, boot.gitUrl(name),
                    List.of("qits.token=" + boot.config.pushToken()), "main");
            // The BRANCH's sha, like the refspec above: this checkout may stand at a release
            // tag, and what went up is main.
            String sha = boot.git.shortRef(src, "main");
            ctx.log("  " + repo + (upToDate(result) ? " already at main" : " pushed " + sha));
            ctx.note(upToDate(result) ? "already at main" : "pushed " + sha);
        });
    }

    /**
     * <b>THE TRAIN, PLANNED FROM WHAT THE CHECKOUTS DECLARE</b> (qits-3): one {@link #push} per
     * repository the boot hosts and does not deploy, one {@link #releaseReplay} per publisher
     * another repository pins at a release, and one {@link #deploy} per deployable in deploy order
     * — {@link BootOrder}, over {@link CutoverRules} — inserted right after this phase. A cycle in
     * the declarations fails it, naming every member, before any train phase runs.
     * <p>
     * It re-derives nothing a phase before it has already read ({@code Boot.estate()} is derived
     * once per run), and a rerun plans again from scratch, so its phases are the same ids every
     * time: {@code push-<name>}, {@code release-<name>}, {@code deploy-<name>}.
     */
    public Phase planTrain() {
        return new Phase("plan-train", "plan the release train from the checkouts", ctx -> {
            BootOrder order = boot.estate().order();
            List<Phase> train = new ArrayList<>();
            order.pushes().forEach(name -> train.add(push(name)));
            order.replays().forEach(name -> train.add(releaseReplay(name)));
            order.deploys().forEach(name -> train.add(deploy(name)));
            ctx.log("  pushes:  " + String.join(", ", order.pushes()));
            ctx.log("  replays: " + String.join(", ", order.replays()));
            ctx.log("  deploys: " + String.join(", ", order.deploys()));
            ctx.then(train);
            ctx.note(order.pushes().size() + " pushes, " + order.replays().size() + " replays, "
                    + order.deploys().size() + " deploys");
        });
    }

    // --- what the platform's applications are called ----------------------------------------------

    /**
     * The application that owns the projects — a SEED service since 2026-08-21, which is what
     * lets {@code git-repos} give every repository its public address before the first push: the
     * {@code qits} project exists to register it under. Spelled here because two phases name the
     * same service for two different reasons: the seed one's self-seed is released by
     * {@code qits-project}, and its own deployment is where the successor takes the projects over.
     */
    public static final String PROJECTS = "projects";

    // --- the platform's own door, before the target dials it -------------------------------------

    /**
     * One thing the edge has to answer before the target is started: the URL, the public label it
     * is asked at, and whether it is asked THROUGH THE RESOLVER EDGE — from a helper container
     * resolving as this host's runner does — or straight from this process, through the public
     * edge (qits-2811).
     */
    record EdgeProbe(String what, String label, boolean viaResolverEdge) {
    }

    /** The paths each label is asked at, in the order the probes are listed. */
    private static final List<String[]> EDGE_PROBES = List.of(
            new String[] {"system", "/system/api/targets/install.sh"},
            new String[] {"ci", "/ci/q/health/ready"},
            new String[] {"idp", "/idp/token"}, new String[] {"registry", "/v2/"},
            new String[] {Boot.PROJECTS_LABEL, "/projects/q/health/ready"});

    /**
     * <b>What the target and its CI slots are about to dial, asked the way they will dial it.</b>
     * <p>
     * The public names {@code https://<host>.qits.<domain>} — the platform project's applications,
     * with no environment label — each at a path the dialler uses: qits-system's target install
     * script (the door the target's runner registers through), the idp's token endpoint, the
     * registry's {@code /v2/} the runner and every CI slot pull from, and qits-ci's readiness,
     * which the ci-daemon inside a slot dials by the same name. The probe of qits-ci's retired
     * runner install script went with that door (qits-1547). And qits-projects' readiness, because
     * a pass here is also what the latch records ({@link eu.wohlben.qits.cli.bootstrap.api.EdgeAddresses}):
     * every name it records has to be one the edge was seen to serve. Over HTTPS with the JVM's own
     * trust store, so an answer at all is a certificate a machine trusts; a placeholder or a staging
     * certificate is a failed handshake, which is no answer.
     * <p>
     * <b>A PRIVATE application's name is asked through qits-dns</b> (qits-2811) — today
     * that is every one of the five. A container on this host resolves its name to the service's
     * VIP only through qits-dns's VIP on {@code qits-private}; that is how the runner and every lease it starts reach it, so that is
     * how it is proved ({@link #askThroughResolverEdge}). Only a PUBLIC application's name
     * ({@link PlatformModel#publicLabel}) is asked of the public edge, from this process.
     */
    List<EdgeProbe> edgeProbes(String domain) {
        List<EdgeProbe> probes = new ArrayList<>();
        for (String[] entry : EDGE_PROBES) {
            probes.add(new EdgeProbe("https://" + EdgeAddresses.host(entry[0], domain) + entry[1],
                    entry[0], !PlatformModel.publicLabel(entry[0])));
        }
        return probes;
    }

    /**
     * Does the name SERVE this? Any answer of the service's own does: a 401 from a guarded API is
     * the API. No answer does not (with a domain that includes a certificate nobody trusts), a 5xx
     * is a service not up, and a 404 is a path nothing serves yet. <b>A 421 does not either</b>
     * (qits-2811, qits-3260): the service's direct ingress refuses a host it does not serve, so it
     * proves nothing a dialler can use.
     */
    static boolean edgeServes(Http.Response answer) {
        return answer.reached() && answer.status() < 500 && answer.status() != 404
                && answer.status() != 421;
    }

    /**
     * <b>THE PLATFORM'S NAMES SERVE WHAT THE TARGET IS ABOUT TO DIAL — before the target's
     * runner is started.</b>
     * <p>
     * The runner reaches qits-system, the idp and the registry by name and nothing else, and so
     * does the ci-daemon in every CI slot it starts; a certificate it does not trust is a target
     * that never connects, and waiting that out in {@code target-connected} would say "not
     * connected" about a TLS problem. So this waits, bounded ({@code QITS_EDGE_READY_TIMEOUT}), and
     * names each host's last answer while it does. Since qits-3273 no edge serves these names:
     * each service serves its own ({@code ingress: direct}) with what qits-certificates holds, the
     * temporary platform-CA certificate first, which this run trusts after {@code docker-anchor}.
     * <p>
     * <b>Private hosts are proved through the resolver</b> (qits-2811). Every one of the five
     * names is a private application's, which a container here reaches only through a resolver
     * VIP on {@code qits-private}. So the wait first waits for the resolver to answer the lookup
     * ({@link PrivateEdgeResolvers}, from the same budget) — qits-dns, up since
     * {@code seed-deploy-dns} — and then asks each private name from a
     * short-lived helper on {@code qits-private} created with {@code --dns <vip> --dns
     * <upstream>…}, exactly the resolvers {@code target-localhost} starts the runner with.
     * <p>
     * <b>No domain, or ACME off or on staging, is refused</b>, here and before the boot started
     * ({@link BootstrapConfig#requiredDomain}, {@link Acme#edgeRunnerRefusal}): none can ever pass.
     * <p>
     * <b>A pass is THE names-ready signal of the run</b>: it latches {@link Boot#addresses} for the
     * labels it proved. Only a PUBLIC application's label then moves this run's calls onto its
     * public name; a private one — today every one — stays on its alias over {@code qits-private}
     * for the whole run (see {@link EdgeAddresses}). The deployer is not among them — it is not
     * seed-deployed, so its name is projected only by its own self-update at the end of the train —
     * and stays on its alias.
     */
    public Phase namesReady() {
        return new Phase("names-ready", "wait for the platform's names to serve what the target dials",
                ctx -> {
            String domain = boot.config.requiredDomain();
            String refusal = Acme.edgeRunnerRefusal(Acme.mode(boot.config));
            if (refusal != null) {
                throw new IllegalStateException(refusal);
            }
            List<EdgeProbe> probes = edgeProbes(domain);
            long started = System.currentTimeMillis();
            Duration budget = boot.config.edgeReadyTimeout();
            PrivateEdgeResolvers.Resolvers resolvers = null;
            String image = null;
            if (probes.stream().anyMatch(EdgeProbe::viaResolverEdge)) {
                image = boot.probeImage.get();
                if (image == null || image.isBlank()) {
                    throw new IllegalStateException("cannot identify this bootstrap payload image,"
                            + " which the probes of the private hosts run in — names-ready asks"
                            + " them from a helper container on " + Boot.PRIVATE_NETWORK);
                }
                resolvers = awaitResolverEdge(ctx, budget, "The private hosts' probes");
            }
            Duration left = budget.minusMillis(System.currentTimeMillis() - started);
            awaitServed(ctx, "the platform's names", probes, resolvers, image,
                    left.isNegative() ? Duration.ZERO : left);
            List<String> labels = probes.stream().map(EdgeProbe::label).toList();
            boot.addresses.ready(labels);
            // Only a PUBLIC application moves (qits-2811): a private one stays on its alias,
            // resolved over qits-private, for the whole run — see EdgeAddresses.
            List<String> moved = labels.stream()
                    .filter(label -> !"system".equals(label))
                    .filter(boot.addresses::throughEdge).toList();
            ctx.log(moved.isEmpty()
                    ? "  every name proved is a private application's, so this run stays on their"
                            + " aliases over " + Boot.PRIVATE_NETWORK
                    : "  from here on this run dials " + moved.stream()
                            .map(label -> EdgeAddresses.host(label, domain))
                            .collect(java.util.stream.Collectors.joining(", "))
                            + " at their public names — never their aliases again");
            ctx.note(probes.size() + " names served");
        });
    }

    /**
     * <b>Waits, bounded, for qits-dns to answer the lookup</b> — the VIP and upstreams a
     * container on this host needs to reach a private application by its public name. The one
     * wait {@code names-ready} and {@code target-localhost} share, so both start what they start
     * with the same resolvers. A timeout fails the phase naming the lookup's last miss, and never
     * falls back to a container without qits-dns.
     *
     * @param forWhat what the resolvers are for, in the failure's words
     */
    private PrivateEdgeResolvers.Resolvers awaitResolverEdge(PhaseContext ctx, Duration timeout,
                                                             String forWhat) throws Exception {
        try {
            PrivateEdgeResolvers.Resolvers resolvers = new PrivateEdgeResolvers(boot.docker)
                    .await(ctx, timeout, boot.config.pollInterval(), boot.resolvConf);
            ctx.log("  resolver: qits-dns VIP " + resolvers.vip() + " on " + resolvers.network()
                    + ", then " + String.join(", ", resolvers.upstreams()));
            return resolvers;
        } catch (TimeoutException gaveUp) {
            throw new IllegalStateException(gaveUp.getMessage() + "\n" + forWhat + " need "
                    + "qits-dns: a container on this host reaches a private application's "
                    + "public name only by resolving through its VIP on " + Boot.PRIVATE_NETWORK
                    + ", and nothing is started without it. qits-dns comes up at seed-deploy-dns"
                    + " — rerun once it is deployed.");
        }
    }

    /**
     * Waits, bounded, until every probe is served over a certificate the JVM trusts — the
     * one wait {@code registry-ready} and {@code names-ready} share, so "served" means the same
     * thing in both. Each poll asks the public probes from this process and every private probe
     * in ONE helper container ({@link #askThroughResolverEdge}).
     *
     * @param resolvers qits-dns's, or null when no probe goes through it
     * @param image     the helper's image, or null when no probe goes through it
     */
    private void awaitServed(PhaseContext ctx, String what, List<EdgeProbe> probes,
                             PrivateEdgeResolvers.Resolvers resolvers, String image,
                             Duration timeout) throws Exception {
        probes.forEach(probe -> ctx.log("  " + probe.what()
                + (probe.viaResolverEdge() ? "  (through qits-dns)" : "")));
        List<String> privateUrls = probes.stream().filter(EdgeProbe::viaResolverEdge)
                .map(EdgeProbe::what).toList();
        if (!privateUrls.isEmpty()) {
            ctx.log("  $ " + String.join(" ", resolverEdgeProbe(resolvers, image, privateUrls)));
        }
        try {
            Waiter.await(ctx, what, timeout, boot.config.pollInterval(), () -> {
                Map<String, Http.Response> answers = privateUrls.isEmpty() ? Map.of()
                        : askThroughResolverEdge(resolvers, image, privateUrls);
                List<String> waiting = new ArrayList<>();
                for (EdgeProbe probe : probes) {
                    Http.Response answer = probe.viaResolverEdge() ? answers.get(probe.what())
                            : boot.http.get(probe.what(), Map.of());
                    if (!edgeServes(answer)) {
                        waiting.add(probe.what() + ": " + answer.describe());
                    }
                }
                return waiting.isEmpty() ? Waiter.Poll.done("served", "served")
                        : Waiter.Poll.pending(String.join("; ", waiting));
            });
        } catch (TimeoutException gaveUp) {
            throw new IllegalStateException(gaveUp.getMessage() + "\nA failed handshake is a "
                    + "certificate this host does not trust yet: qits-certificates orders it "
                    + "over DNS-01, so the records have to resolve — rerun once they do. A 421 is "
                    + "a service refusing a host it does not serve.");
        }
    }

    /** {@code names-ready}'s registry probe only, for registry-ready's wait. */
    private void awaitServed(PhaseContext ctx, String what, List<EdgeProbe> probes)
            throws Exception {
        awaitServed(ctx, what, probes, null, null, boot.config.edgeReadyTimeout());
    }

    /** How long one helper round may take: every private host in turn, each with its own budget. */
    static final Duration PROBE_HELPER_TIMEOUT = Duration.ofMinutes(2);

    /** The JVM heap the helper is given: one HTTP client at a time, nothing else. */
    static final String PROBE_HELPER_HEAP = "-Xmx96m";

    /**
     * <b>The helper that asks the private hosts where the runner stands</b> (qits-2811):
     * {@code docker run --rm --network qits-private --dns <vip> --dns <upstream>… --entrypoint java
     * <payload image> -Xmx96m -cp /opt/qits/app/* …HttpProbe <url>…}. On {@code qits-private}, so
     * the VIP is reachable; with qits-dns first, so the private names resolve to their services'
     * VIPs; and in the payload image, whose JVM and trust store answered
     * every probe before — see {@link HttpProbe}.
     */
    static List<String> resolverEdgeProbe(PrivateEdgeResolvers.Resolvers resolvers, String image,
                                          List<String> urls) {
        HostRunSpec.Builder spec = HostRunSpec.removed(image).network(resolvers.network());
        resolvers.dns().forEach(spec::dns);
        // The platform CA this run trusts, so the helper trusts it too (qits-3273).
        if (!PlatformTrust.anchors().isBlank()) {
            spec.env(PlatformTrust.ANCHORS_ENV, PlatformTrust.anchors());
        }
        List<String> args = new ArrayList<>(List.of(PROBE_HELPER_HEAP, "-cp", HttpProbe.CLASSPATH,
                HttpProbe.class.getName()));
        args.addAll(urls);
        return Docker.argv(spec.entrypoint("java").args(args).build());
    }

    /**
     * One helper round: every private URL's answer, by URL. A helper that did not run — a missing
     * image, the network gone, its deadline — is no answer for each of them, carrying docker's own
     * last words; a URL the helper printed nothing for is no answer naming that.
     */
    private Map<String, Http.Response> askThroughResolverEdge(
            PrivateEdgeResolvers.Resolvers resolvers, String image, List<String> urls) {
        ProcessResult ran = boot.docker.run(Cmd.of(resolverEdgeProbe(resolvers, image, urls))
                .timeout(PROBE_HELPER_TIMEOUT), null);
        Map<String, Http.Response> read = ran.ok() ? HttpProbe.read(ran.captured()) : Map.of();
        Map<String, Http.Response> answers = new LinkedHashMap<>();
        for (String url : urls) {
            Http.Response answer = read.get(url);
            if (answer == null) {
                String why = ran.ok() ? "the probe helper printed no answer for it"
                        : "the probe helper " + (ran.timedOut() ? "did not finish in "
                                + PROBE_HELPER_TIMEOUT : "exited " + ran.exitCode())
                                + (ran.tailText(1).isBlank() ? "" : ": " + ran.tailText(1).strip());
                answer = new Http.Response(0, why);
            }
            answers.put(url, answer);
        }
        return answers;
    }

    /**
     * The registry's own probe: {@code https://registry.qits.<domain>/v2/}, names-ready's entry —
     * but asked from THIS process through the host's own resolvers, never through qits-dns.
     * {@code registry-ready} runs before the seed images are pushed, long before
     * {@code seed-deploy-dns} brings qits-dns up, and what it proves is the name the
     * HOST's daemon pushes to: the seed registry on this host's 443 ({@code dns-records}). After
     * {@code host-join}, the host's daemon reaches the deployed registry through its {@code qits0}
     * node tunnel.
     */
    List<EdgeProbe> registryProbes(String domain) {
        return edgeProbes(domain).stream()
                .filter(probe -> Boot.REGISTRY_LABEL.equals(probe.label()))
                .map(probe -> new EdgeProbe(probe.what(), probe.label(), false)).toList();
    }

    /**
     * <b>THE HOST'S DOCKER DAEMON TRUSTS THE PLATFORM CA FOR THE REGISTRY, before the first push by
     * name</b> (qits-3273).
     * <p>
     * qits-certificates serves a TEMPORARY certificate signed by the platform CA until the Let's
     * Encrypt wildcard exists, and the seed registry serves whatever it holds. The host's docker
     * daemon trusts only public roots, so this phase reads the CA bundle from qits-certificates
     * ({@code GET /certificates/api/anchors}, open to anyone: it holds no key) and writes it to
     * {@code /etc/docker/certs.d/registry.qits.<domain>/ca.crt}. The daemon adds that file to its
     * public roots for that host alone, so the file stays harmless once the real certificate is
     * served. No daemon restart: the daemon reads the directory on every connection.
     * <p>
     * This run trusts the same bundle from here on ({@link PlatformTrust}), so {@code registry-ready}
     * accepts a certificate that chains to the platform CA or to a public root.
     */
    public Phase dockerAnchor() {
        return new Phase("docker-anchor",
                "give the host's docker daemon the platform CA for registry.qits.<domain>", ctx -> {
            String anchorsUrl = boot.config.certificatesUrl() + "/api/anchors";
            String pem = Waiter.await(ctx, "the platform CA at " + anchorsUrl,
                    boot.config.edgeReadyTimeout(), boot.config.pollInterval(), () -> {
                Http.Response answer = boot.http.get(anchorsUrl, Map.of("Accept", "text/plain"));
                return answer.ok() && answer.body().contains("BEGIN CERTIFICATE")
                        ? Waiter.Poll.done(answer.body(), "read")
                        : Waiter.Poll.pending(answer.describe());
            });
            PlatformTrust.add(pem);
            String registryHost = publicRegistryHost(boot.config.requiredDomain());
            ProcessResult wrote = boot.docker.run(Cmd.of(dockerAnchorCommand(registryHost, pem)),
                    ctx::log);
            Boot.must(wrote, "writing " + dockerAnchorPath(registryHost) + " on this host failed");
            ctx.log("  " + dockerAnchorPath(registryHost) + " holds the platform CA");
            ctx.note(PlatformTrust.parseCount(pem) + " anchor(s) for " + registryHost);
        });
    }

    /** Where docker reads a registry's extra CA from. */
    static String dockerAnchorPath(String registryHost) {
        return "/etc/docker/certs.d/" + registryHost + "/ca.crt";
    }

    /**
     * The host command: the bundle written beside the target and moved over it, so the daemon
     * never reads half a file. The PEM is data in a quoted here-document: nothing in it expands.
     */
    static List<String> dockerAnchorCommand(String registryHost, String pem) {
        String path = dockerAnchorPath(registryHost);
        String script = "set -eu\n"
                + "mkdir -p '/etc/docker/certs.d/" + registryHost + "'\n"
                + "cat > '" + path + ".new' <<'QITS_PLATFORM_CA'\n"
                + pem.strip() + "\n"
                + "QITS_PLATFORM_CA\n"
                + "chmod 0644 '" + path + ".new'\n"
                + "mv '" + path + ".new' '" + path + "'\n"
                + "echo 'wrote " + path + "'\n";
        return SeedPhases.onHost(script);
    }

    /**
     * <b>THE REGISTRY'S RECORD IS IN THE ZONE BEFORE ANYTHING LOOKS THE NAME UP</b> (qits-2293).
     * <p>
     * {@code registry-ready} dials {@code registry.qits.<domain>} through the host's resolver. A
     * lookup made before the record exists caches NXDOMAIN for the zone's negative TTL — an hour
     * on wohlben.eu — and a record arriving a minute later still stalls the boot. So this asks the
     * ZONE, never a resolver: the Hetzner API with this run's token, every page of the RRSets
     * labelled {@code qits-exposure=public}, until {@code node} A holds {@code QITS_PUBLIC_IP} and
     * the registry host is a CNAME to {@code node.<domain>.}. Bounded by
     * {@code QITS_EDGE_READY_TIMEOUT}, because it is the first half of the same wait.
     * <p>
     * <b>This run writes the two records itself</b> (qits-3273). The seed edge wrote them until
     * qits-3256's D3 took the record writer out of the edge; qits-dns, the zone's writer since,
     * starts only at its seed deploy, long after the first push. So whatever of the two is
     * missing is created here first ({@link #recordsToCreate}), in qits-dns's shape, and qits-dns
     * adopts both. A record that exists is never changed: a refused write (409 for a name that
     * exists unlabelled) or a record with another value is left as it is, and the wait names it.
     * <p>
     * No phase before this one dials a name in the zone: everything up to here dials wire aliases
     * on qits-net and qits-private, and a {@code docker tag} under the registry host is a local
     * name, not a dial.
     */
    public Phase dnsRecords() {
        return new Phase("dns-records",
                "write node.<domain> and registry.qits.<domain> and wait for them", ctx -> {
            String domain = boot.config.requiredDomain();
            String registry = EdgeAddresses.host(Boot.REGISTRY_LABEL, domain);
            if (boot.registryCertificateProven()) {
                ctx.skip(registry + " is already proven");
            }
            String address = PublicIp.of(boot.config);
            String token = boot.config.dnsHetznerToken().map(String::strip).orElse("");
            if (token.isEmpty()) {
                throw new IllegalStateException("QITS_DNS_HETZNER_TOKEN is unset, so this run "
                        + "cannot write " + registry + " into the zone. Set it to "
                        + "the Hetzner Cloud token for " + domain + " and rerun.");
            }
            HetznerZone zone = new HetznerZone(boot.http, token, domain);
            HetznerZone.Listing before = zone.labelled(HetznerZone.PUBLIC);
            if (before.ok()) {
                for (HetznerZone.RrSet wanted : recordsToCreate(before, domain, address)) {
                    String what = wanted.name() + " " + wanted.type() + " "
                            + String.join(", ", wanted.values());
                    Http.Response created = zone.create(wanted.name(), wanted.type(),
                            wanted.values(), HetznerZone.PUBLIC);
                    // A refusal is logged, not thrown: the wait below names what the zone holds,
                    // which says more than Hetzner's answer to one write.
                    ctx.log(created.ok() ? "  wrote " + what + " (TTL " + HetznerZone.TTL + ")"
                            : "  writing " + what + " answered " + created.describe()
                                    + " — left as it is");
                }
            }
            ctx.log("  asking the Hetzner zone, not a resolver, for node." + domain + " A " + address
                    + " and " + registry + " CNAME node." + domain + ".");
            try {
                Waiter.await(ctx, "the records in " + domain, boot.config.edgeReadyTimeout(),
                        boot.config.pollInterval(), () -> {
                            List<String> missing = recordsMissing(
                                    zone.labelled(HetznerZone.PUBLIC), domain, address);
                            return missing.isEmpty() ? Waiter.Poll.done("listed", "listed")
                                    : Waiter.Poll.pending(String.join("; ", missing));
                        });
            } catch (TimeoutException gaveUp) {
                throw new IllegalStateException(gaveUp.getMessage() + "\nThis run creates a "
                        + "missing record and changes none that exists. A record named above with "
                        + "another value is someone else's: correct it in the zone, then rerun.");
            }
            ctx.note("node and " + relativeName(registry, domain) + " listed");
        });
    }

    /**
     * <b>THE PUBLIC REGISTRY NAME ANSWERS OVER A CERTIFICATE THIS HOST TRUSTS — and not one image
     * is pushed before this passes</b> (owner ruling 2026-11-05; qits-3273).
     * <p>
     * Every image this boot pushes goes to {@code registry.qits.<domain>}, the name the deployer,
     * the target and every CI slot pull by. The seed registry (qits-artifacts-goservice since
     * qits-3560) serves that name on 443 itself. It starts from what qits-certificates exported:
     * the TEMPORARY certificate, signed by the platform CA, until the Let's Encrypt one exists. It
     * then fetches the newer one from qits-certificates itself; a start after the export holds it
     * already. {@code docker-anchor} has by now given the
     * docker daemon the CA and this process trusts it ({@link PlatformTrust}), so either passes.
     * The probe is {@code /v2/}, where the service's own 401 of the token dance is the answer.
     * ACME off or on staging is refused before a poll: a staging certificate chains to neither.
     * <p>
     * <b>Why nothing needs an earlier push.</b> The seed registry and qits-certificates start from
     * local images, so they need nothing from the registry. Every seed deploy pulls
     * {@code registry.qits.<domain>/qits/<app>:<version>} through this same name.
     * <p>
     * A pass latches the {@code registry} label in {@link Boot#addresses}. The store is still READ
     * at its alias, over qits-private. Every host pull after the registry's own seed deploy goes
     * through the {@code qits0} tunnel {@code host-join} joins ({@code registry-tunnel} proves it).
     */
    public Phase registryReady() {
        return new Phase("registry-ready",
                "wait for registry.qits.<domain> to answer over a certificate this host trusts",
                ctx -> {
            String domain = boot.config.requiredDomain();
            String refusal = Acme.edgeRunnerRefusal(Acme.mode(boot.config));
            if (refusal != null) {
                throw new IllegalStateException(refusal);
            }
            if (boot.registryCertificateProven()) {
                ctx.skip(EdgeAddresses.host(Boot.REGISTRY_LABEL, domain) + " is already proven");
            }
            awaitServed(ctx, EdgeAddresses.host(Boot.REGISTRY_LABEL, domain),
                    registryProbes(domain));
            boot.addresses.ready(List.of(Boot.REGISTRY_LABEL));
            ctx.log("  every push of this run goes to " + boot.registryHost()
                    + "; the store is still read at its alias over " + Boot.PRIVATE_NETWORK);
            ctx.note(boot.registryHost() + " served");
        });
    }

    // --- the platform host's target: the decision and the rerun arms ------------------------------

    /**
     * The target's name in qits-system, and the name the CI runner's row had in qits-ci before
     * the target replaced it (qits-1547).
     */
    static final String LOCALHOST_RUNNER = "localhost";

    /** What the guard decided about the targets qits-system lists. */
    enum RunnerClaim {
        /** qits-system lists no target at all: this installation declares its own. */
        DECLARE,
        /** The {@code localhost} target is this installation's. */
        OURS,
        /** Anything else. Nothing is started. */
        NOT_OURS
    }

    /**
     * The decision, the row it is about, and the sentence a skip is made of.
     *
     * @param row    the {@code localhost} row when it is ours, null otherwise
     * @param reason why nothing is started, when nothing is
     */
    record RunnerDecision(RunnerClaim claim, JsonNode row, String reason) {
    }

    /** A row nothing has ever run as: not registered, not connected, never seen. */
    private static boolean neverUsed(JsonNode runner) {
        JsonNode lastSeen = runner.get("lastSeenAt");
        return !runner.path("registered").asBoolean(false)
                && !runner.path("connected").asBoolean(false)
                && (lastSeen == null || lastSeen.isNull());
    }

    /** The first eight characters of a runner id, as the install line cuts them. */
    static String id8(String runnerId) {
        return runnerId.substring(0, Math.min(8, runnerId.length()));
    }

    /** {@code <name> <state>} as {@code docker ps} printed it: the name. */
    private static String name(String line) {
        int space = line.indexOf(' ');
        return space < 0 ? line : line.substring(0, space);
    }

    // --- the arms both runners share --------------------------------------------------------------

    /**
     * What a create or a rotation handed over: the registration token, or null for a runner that
     * needs none, and the address the answer named, or null to compose it. The token is a value
     * this record carries and nothing prints: never log it, never put it in an exception.
     */
    record Issued(String token, String url) {
        @Override
        public String toString() {
            return "Issued[url=" + url + "]";
        }
    }

    /** A rotation of one runner's registration token, at its own service's door. */
    @FunctionalInterface
    interface RotateDoor {
        Http.Response rotate(String runnerId);
    }

    /** What a rotation's 2xx answer hands over, read the way that service writes it. */
    @FunctionalInterface
    interface IssuedReader {
        Issued read(JsonNode answer, String what);
    }

    /**
     * The container's whole {@code docker create}, as that runner's install line starts it plus one
     * {@code --dns} per entry of {@code dns} — qits-dns first (qits-2811).
     */
    @FunctionalInterface
    interface RunCommand {
        Cmd of(String runnerId, String version, String image, int slots, String token, String url,
               List<String> dns);
    }

    /**
     * <b>WHAT A RUNNER IS MADE OF, as the arms below need it.</b> Every runner of this platform is
     * one shape — qits-runner-toolkit's lifecycle, a {@code <prefix>-<id8>-<version>} container on
     * a {@code <prefix>-state-<id8>} volume, found by its process label, registering with a token
     * and rolling itself over afterwards — so the arms that start, restart and re-key one are
     * written once, in {@link #startOrResume}. The CI and workspaces runners were the other two
     * kinds; the target is the one left (qits-1547).
     *
     * @param noun          what a line calls it: {@code target}
     * @param processLabel  the label a rollover finds its predecessor by
     * @param stateDir      where its state volume is mounted, and its {@code client.json} lives
     * @param stateVolume   the state volume, by runner id
     * @param containerName the container, by runner id and version
     * @param defaultUrl    where it dials, by domain, when no answer has just said so
     * @param rotate        a fresh registration token
     * @param issued        what a rotation's answer hands over
     * @param deleteAdvice  how a person deletes a row whose credential is gone for good
     * @param run           its {@code docker create}
     */
    record RunnerKind(String noun, String processLabel, String stateDir,
                      java.util.function.UnaryOperator<String> stateVolume,
                      java.util.function.BinaryOperator<String> containerName,
                      java.util.function.UnaryOperator<String> defaultUrl,
                      RotateDoor rotate, IssuedReader issued,
                      java.util.function.UnaryOperator<String> deleteAdvice, RunCommand run) {
    }

    /**
     * <b>THE RERUN ARMS, for a runner this installation owns</b> — every state a real boot can be
     * resumed in, once the row is known to be ours:
     * <ul>
     *   <li>A container labelled with the runner's id exists — this run's, or a successor the
     *       runner started itself: it is started if it is stopped and otherwise left alone. One that
     *       was CREATED and never started is removed first and counts as none: a run that died
     *       between the create and the start may have left it unjoined to {@code qits-private},
     *       and starting it would be the bridge-only runner this phase never starts (qits-2811).
     *   <li>No container, and the row never registered: a fresh token unless this run was just
     *       handed one (the first one's value was answered once, to whichever run asked), the
     *       volume's stale client removed, and the container started with it.
     *   <li>No container, and the row registered: started WITHOUT a token, on the client its state
     *       volume still holds. A registered row with no volume is a runner whose credential is
     *       gone for good, which no rerun can mend; it stops the boot and names the row.
     * </ul>
     * Every container this starts is started the way qits-2775 starts the runner's own successor
     * ({@link #createJoinStart}): created with qits-dns's {@code --dns} list, joined to
     * {@code qits-private}, then started.
     *
     * @param issued    what the create answered, or nothing when the row was found rather than made
     * @param resolvers qits-dns's, from {@code target-localhost}'s own lookup
     * @return the container the runner runs as
     */
    private String startOrResume(PhaseContext ctx, RunnerKind kind, String id, boolean registered,
                                 Issued issued, String version, String image, int slots,
                                 PrivateEdgeResolvers.Resolvers resolvers)
            throws IOException {
        String token = issued.token();
        String url = issued.url();
        ProcessResult found = boot.docker.psAll(
                List.of("label=" + kind.processLabel() + "=" + id), "{{.Names}} {{.State}}");
        Boot.must(found, "listing the " + kind.noun() + "'s containers failed");
        List<String> containers = new ArrayList<>();
        for (String line : found.captured().stream().map(String::strip)
                .filter(line -> !line.isBlank()).toList()) {
            if (line.endsWith(" created")) {
                String leftover = name(line);
                ctx.log("  " + leftover + " was created and never started — removed, so the "
                        + kind.noun() + " is created again on " + resolvers.network());
                Boot.must(boot.docker.removeContainer(leftover, ctx::log),
                        "removing the never-started " + leftover + " failed");
            } else {
                containers.add(line);
            }
        }
        if (!containers.isEmpty()) {
            // The newest is first. One that runs is the runner; otherwise the newest is
            // what a reboot or a stop left behind.
            String running = containers.stream()
                    .filter(line -> line.endsWith(" running") || line.endsWith(" restarting"))
                    .findFirst().orElse(null);
            String container = name(running != null ? running : containers.getFirst());
            if (running != null) {
                ctx.log("  " + container + " is already up");
            } else {
                Boot.must(boot.docker.start(container, ctx::log),
                        "starting " + container + " failed");
            }
            return container;
        }
        if (!registered && token == null) {
            Http.Response rotated = kind.rotate().rotate(id);
            if (rotated.status() == 409) {
                // Registered between the listing and the rotation: the arm below.
                registered = true;
            } else if (!rotated.ok()) {
                throw new IllegalStateException("a fresh registration token for " + kind.noun()
                        + " " + LOCALHOST_RUNNER + " answered " + rotated.describe());
            } else {
                Issued fresh = kind.issued().read(Json.parse(rotated.body()), "the rotation");
                token = fresh.token();
                url = fresh.url();
                ctx.log("  " + kind.noun() + " " + LOCALHOST_RUNNER + " (" + id + ") never "
                        + "registered — a fresh registration token was minted");
            }
        }
        String volume = kind.stateVolume().apply(id);
        if (registered) {
            token = null;
            if (!boot.docker.volumeExists(volume)) {
                throw new IllegalStateException(kind.noun() + " " + LOCALHOST_RUNNER + " (" + id
                        + ") is registered, and neither a container nor the volume "
                        + volume + " that held its client is on this host. Its "
                        + "credential is gone and a registered runner is given no new "
                        + "token — " + kind.deleteAdvice().apply(id) + " and rerun");
            }
            ctx.log("  no container, and the " + kind.noun() + " is registered — starting it on "
                    + "the client " + volume + " holds");
        } else {
            // The volume is KEPT — it is the runner's state — but its client goes: the
            // runner registers with the token on this line, which is a new one.
            Boot.must(boot.docker.run(Cmd.of(Docker.argv(HostRunSpec.removed(image)
                            .entrypoint("rm")
                            .volume(volume + ":" + kind.stateDir())
                            .args("-f", kind.stateDir() + "/client.json")
                            .build())), ctx::log),
                    "clearing the " + kind.noun() + "'s stale client failed");
        }
        String container = kind.containerName().apply(id, version);
        if (url == null) {
            url = kind.defaultUrl().apply(boot.config.requiredDomain());
        }
        ctx.log("  " + container + ": dialling " + url + ", resolving through "
                + String.join(", ", resolvers.dns()));
        createJoinStart(ctx, kind,
                kind.run().of(id, version, image, slots, token, url, resolvers.dns()),
                resolvers.network());
        return container;
    }

    /** A container id as {@code docker create} prints one. */
    private static final java.util.regex.Pattern CONTAINER_ID =
            java.util.regex.Pattern.compile("[0-9a-f]{12,64}");

    /**
     * <b>The runner's start, in qits-2775's three steps</b> (qits-runner-toolkit
     * {@code SelfUpdate.startSuccessor}): {@code docker create} — the contract plus the resolver
     * edge's {@code --dns} list, primary network the default bridge — then
     * {@code docker network connect qits-private <id>}, then {@code docker start <id>}, so the
     * runner's process never runs before it can reach the private edge. By the id the create
     * printed, as the toolkit does: a runner's name carries its version's dots, which the
     * driver's connect refuses. A join or a start that fails removes what was created, so no
     * restart policy brings an unjoined runner up behind the boot's back.
     */
    private void createJoinStart(PhaseContext ctx, RunnerKind kind, Cmd create, String network) {
        ProcessResult created = boot.docker.run(create, ctx::log);
        Boot.must(created, "the " + kind.noun() + " container could not be created");
        String id = created.captured().stream().map(String::strip)
                .filter(line -> !line.isBlank() && !line.startsWith("$ "))
                .reduce((first, second) -> second).orElse("");
        if (!CONTAINER_ID.matcher(id).matches()) {
            throw new IllegalStateException("docker create of the " + kind.noun()
                    + " printed no container id (" + (id.isBlank() ? "nothing" : id) + ")");
        }
        ProcessResult joined = boot.docker.networkConnect(network, id, ctx::log);
        if (!joined.ok()) {
            boot.docker.removeContainer(id, ctx::log);
            Boot.must(joined, "joining the " + kind.noun() + " container to " + network
                    + " failed — it was removed unstarted");
        }
        ProcessResult started = boot.docker.start(id, ctx::log);
        if (!started.ok()) {
            boot.docker.removeContainer(id, ctx::log);
            Boot.must(started, "the " + kind.noun() + " container did not start — it was removed");
        }
    }

    // --- the platform host's target ---------------------------------------------------------------

    /** The target runner's own label — {@code RunnerIdentity.processLabel()} for its root. */
    static final String TARGET_PROCESS_LABEL = "qits.system.runner.process";

    static final String TARGET_VERSION_LABEL = "qits.system.runner.version";

    /** {@code SystemRunnerProtocol.STATE_DIR}: where the install line mounts its state volume. */
    static final String TARGET_STATE_DIR = "/var/lib/qits-system-runner";

    /** The one value of the container that is a secret, handed over by NAME. */
    static final String TARGET_TOKEN_ENV = "QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN";

    /**
     * What the target is declared with, and why. A workspace and a desk are kept free on this
     * host whatever else it runs; CI gets its share from {@link TargetSlots} ({@code min_ci}, the
     * host's concurrent builds), because since qits-1547 every CI run of this platform — the first
     * release replay of this boot included — is a CI lease on this target.
     */
    static final int TARGET_MIN_WORKSPACE = 1;

    static final int TARGET_MIN_DESK = 1;

    static final String TARGET_DESCRIPTION = "this platform's own host, declared by qits-bootstrap";

    /**
     * <b>THE PLATFORM HOST'S THREE SHARED VOLUMES</b>, named on the runner's line so the target's
     * agent slots mount what every other container on this host already does: the one credential
     * volume the admin workspaces and qits-workspaces' transcript archive read
     * ({@code qits_shared_dot_claude}), and the two package caches. Every other target gets volumes
     * of its own; these three are this host's alone. The runner never creates an external volume
     * and fails a lease whose volume is missing, so the phase makes sure all three exist first —
     * {@code docker volume create} of a name that exists is a no-op.
     */
    static final List<String[]> TARGET_SHARED_VOLUMES = List.of(
            new String[] {"QITS_SYSTEM_RUNNER_CREDENTIAL_VOLUME", "qits_shared_dot_claude"},
            new String[] {"QITS_SYSTEM_RUNNER_M2_VOLUME", "qits_shared_m2"},
            new String[] {"QITS_SYSTEM_RUNNER_PNPM_VOLUME", "qits_shared_pnpm"});

    /**
     * <b>WHOSE TARGETS ARE THESE? — the one question that decides whether this program starts a
     * container that holds the host's docker socket.</b> It is the rule this host's CI runner was
     * given (the retired {@code runnerDecision}), applied to the target that replaced it and to the
     * id {@code LOCALHOST_TARGET_ID} records.
     * <p>
     * A bootstrap is rerun over live platforms, and a live platform's targets are somebody's: a
     * person installed them from the Targets page, they sit on other machines, and a second
     * {@code localhost} started beside them would take work nobody sized this host for. So this
     * acts in two cases and no others:
     * <ul>
     *   <li><b>qits-system lists no target.</b> That is a cold platform, and a platform with no
     *       target executes nothing — so the boot declares its own.
     *   <li><b>The {@code localhost} target carries the id THIS installation recorded</b>
     *       ({@code LOCALHOST_TARGET_ID} in {@code .qits-bootstrap.env}). It is the target an earlier
     *       run of this program declared here, and a rerun keeps it running.
     * </ul>
     * <b>One more target is read as ours: a {@code localhost} that is the ONLY target, has never
     * registered and has never been seen.</b> That is the crash window — a boot that died between
     * qits-system answering the create and the id reaching the state file. Nothing runs as that
     * target and nothing ever has, so adopting it takes nobody's; refusing it would leave a cold
     * platform with a name it can neither use nor re-declare.
     * <p>
     * Everything else stands aside, with one sentence: another target beside an unrecorded
     * {@code localhost}, a {@code localhost} with a different id, a listing with targets and no
     * {@code localhost} at all. The live estate is the last one.
     * <p>
     * <b>The CI claim the workspace step added is gone with the CI runner</b> (qits-1547): there is
     * no second runner left whose ownership could vouch for this host.
     */
    static RunnerDecision targetDecision(List<JsonNode> targets, Optional<String> recordedId) {
        if (targets.isEmpty()) {
            return new RunnerDecision(RunnerClaim.DECLARE, null, null);
        }
        JsonNode localhost = null;
        for (JsonNode target : targets) {
            if (LOCALHOST_RUNNER.equals(Json.text(target, "name"))) {
                localhost = target;
            }
        }
        String recorded = recordedId.map(id -> "recorded " + id)
                .orElse("recorded no target of its own");
        if (localhost == null) {
            return new RunnerDecision(RunnerClaim.NOT_OURS, null, "qits-system lists "
                    + targets.size() + (targets.size() == 1 ? " target" : " targets")
                    + " and no " + LOCALHOST_RUNNER + ", and this installation " + recorded
                    + " — they are somebody's, so no target is started beside them");
        }
        String id = Json.text(localhost, "id");
        if (recordedId.isPresent() && recordedId.get().equals(id)) {
            return new RunnerDecision(RunnerClaim.OURS, localhost, null);
        }
        if (targets.size() == 1 && neverUsed(localhost)) {
            return new RunnerDecision(RunnerClaim.OURS, localhost, null);
        }
        return new RunnerDecision(RunnerClaim.NOT_OURS, null, "qits-system's target "
                + LOCALHOST_RUNNER + " is " + id + " and this installation " + recorded
                + " — it is somebody else's, so it is neither started nor re-registered here");
    }

    /** {@code qits-system-runner-<id8>-<version>}: the install line's, as a rollover names it. */
    static String targetContainerName(String targetId, String version) {
        return "qits-system-runner-" + id8(targetId) + "-" + version;
    }

    /** The volume the runner's client lives on. It outlives every container of the runner. */
    static String targetStateVolume(String targetId) {
        return "qits-system-runner-state-" + id8(targetId);
    }

    /**
     * Where the runner dials qits-system when no answer has just said so — composed as qits-system
     * composes it ({@code TargetAddresses.serviceBase}): {@code https://system.qits.<domain>}, the
     * only address a runner has. qits-system is private, so that name resolves to its VIP on
     * {@code qits-private} — through qits-dns's VIP the runner is started with.
     */
    static String targetUrl(String domain) {
        return "https://system." + PlatformModel.PROJECT + "." + domain;
    }

    /**
     * {@code registry.qits.<domain>/qits/qits-system-runner:<pin>} — the reference qits-system
     * hands every runner it tells to upgrade, so the container this boot starts is already named
     * the way its successor will be. Pulled by the HOST's daemon by that name; the registry is
     * private, so the daemon reaches it through this host's {@code qits0} node tunnel, which
     * {@code host-join} joins before {@code target-runner} pulls anything.
     */
    static String targetRunnerImage(String domain, String version) {
        return publicRegistryHost(domain) + "/" + SeedPhases.SYSTEM_RUNNER_IMAGE + ":" + version;
    }

    /** {@code registry.qits.<domain>}: the registry every runner pulls from. */
    static String publicRegistryHost(String domain) {
        return EdgeAddresses.host(Boot.REGISTRY_LABEL, domain);
    }

    /** {@code mirror.qits.<domain>}: the pull-through caches, a private name. */
    static String publicMirrorHost(String domain) {
        return EdgeAddresses.host("mirror", domain);
    }

    /**
     * <b>THE CONTAINER CONTRACT — the install line's, as qits-system renders it</b> (the
     * qits-runner-toolkit template {@code runner-install.sh.tmpl}, filled for
     * {@code SystemRunnerProtocol}'s identity and the Targets page's three pass-through variables).
     * docker's restart policy is the supervisor, the socket is how the runner starts its leases and
     * its own successor, the volume holds its client, the two labels are what a rollover finds its
     * predecessor by. The three values go in the template's order and the token after them, by
     * NAME; then the page's tuning in the page's order — the three shared volumes of this host.
     * <p>
     * <b>A {@code docker create}, with qits-dns's {@code --dns} list</b> (qits-2811) —
     * qits-2775's successor shape, which {@link #createJoinStart} joins to {@code qits-private} and
     * then starts. No {@code --network}: the primary network stays docker's default bridge, as the
     * install line's. qits-system, the idp and the registry are all {@code exposure: private}, so
     * {@code https://system.qits.<d>} answers only through qits-dns, whose VIP on
     * {@code qits-private} is the runner's first resolver and answers each name with the service's
     * VIP. The upstreams after it answer every other name.
     * <p>
     * The registration token is an environment NAME here and a value only in the process's own
     * environment, masked: never on the command line, never in a log. A registered runner is
     * started without the name at all.
     *
     * @param token the registration token, or null for a runner that needs none
     * @param url   where the runner dials qits-system — see {@link #targetUrl}
     * @param dns   qits-dns's VIP, then the upstreams — {@link PrivateEdgeResolvers.Resolvers#dns()}
     */
    Cmd targetRunCommand(String targetId, String version, String image, int slots, String token,
                         String url, List<String> dns) {
        HostRunSpec.Builder spec = HostRunSpec.created(image)
                .name(targetContainerName(targetId, version))
                .restart("unless-stopped")
                .label(TARGET_PROCESS_LABEL, targetId)
                .label(TARGET_VERSION_LABEL, version)
                .volume("/var/run/docker.sock:/var/run/docker.sock")
                .volume(targetStateVolume(targetId) + ":" + TARGET_STATE_DIR)
                .env("QITS_SYSTEM_RUNNER_ID", targetId)
                .env("QITS_SYSTEM_RUNNER_SLOTS", String.valueOf(slots))
                .env("QITS_SYSTEM_RUNNER_URL", url);
        if (token != null) {
            spec.envName(TARGET_TOKEN_ENV);
        }
        for (String[] shared : TARGET_SHARED_VOLUMES) {
            spec.env(shared[0], shared[1]);
        }
        dns.forEach(spec::dns);
        Cmd run = Cmd.of(Docker.argv(spec.build()));
        if (token != null) {
            run.env(TARGET_TOKEN_ENV, token).mask(token);
        }
        return run;
    }

    /** The target's runner, through the shared rerun arms. */
    RunnerKind targetKind() {
        return new RunnerKind("target", TARGET_PROCESS_LABEL, TARGET_STATE_DIR,
                PipelinePhases::targetStateVolume, PipelinePhases::targetContainerName,
                PipelinePhases::targetUrl,
                boot.system::rotateRegistrationToken,
                PipelinePhases::targetIssued,
                id -> "delete the target in qits-system (DELETE /system/api/targets/" + id
                        + ", or the System UI's Targets page)",
                this::targetRunCommand);
    }

    /**
     * The token from the answer's own {@code registrationToken} field — never parsed out of the
     * line, never logged, never put in an exception — and the address the line names.
     */
    private static Issued targetIssued(JsonNode answer, String what) {
        String token = SystemApi.registrationToken(answer)
                .orElseThrow(() -> new IllegalStateException(what + " of target "
                        + LOCALHOST_RUNNER + " answered no registration token"));
        return new Issued(token,
                SystemApi.runnerUrl(Json.text(answer, "installLine")).orElse(null));
    }

    /**
     * <b>THIS HOST'S TARGET, its runner started as a plain container — after the platform is up
     * and before the first run this boot asks for.</b> It replaced both of this host's runners:
     * the workspaces runner (qits-1535) and the CI runner (qits-1547). Every run of this platform
     * is a CI lease on a target, the first release replay of this boot included, so a cold
     * platform with no target executes nothing.
     * <p>
     * <b>Why a cold start does this at all.</b> Every target elsewhere is a machine a person
     * installs with the install line from the Targets page; on a platform that is being made there
     * is no person, so this program starts the first — the normal runner image with the install
     * line's own container contract, registering at the address qits-system's own answer names
     * with a registration token like any other. It stays as the platform's own target: nothing
     * here or after it takes it down again.
     * <p>
     * <b>Not a deployment, and never one.</b> The runner rolls ITSELF over when qits-system tells
     * it a newer version, by starting a successor container and leaving; a deployer replacing the
     * same container would be two actors racing to remove it. So it is in no stack file, no settings
     * row and no deployments.yml, and the train's cutovers pass it by: the target and
     * its client are rows of qits-system's database, which every successor of qits-system reads,
     * and the runner simply redials.
     * <p>
     * <b>After the seed deploys</b>, which is where qits-system comes up — with its database, its
     * outbox and its idp client, all three provisioned by this boot because no deployer exists yet
     * to do it — and after {@code names-ready}, because the runner dials
     * {@code https://system.qits.<domain>} and the idp through the platform's own PRIVATE edge,
     * which it reaches through qits-dns (qits-2811): the runner is created with that
     * resolver edge's VIP and upstreams as its {@code --dns}, joined to {@code qits-private} and
     * only then started ({@link #createJoinStart}). <b>No resolver edge, no runner</b>: the lookup
     * is awaited (bounded by {@code QITS_EDGE_READY_TIMEOUT}) before anything is declared, and a
     * miss fails the phase naming what is missing — never a bridge-only runner that could not
     * reach qits-system.
     * <p>
     * <b>{@link #targetDecision} is asked first</b>, and a listing that is not ours ends the phase
     * there.
     * <p>
     * <b>The image is the seed's own build</b> ({@code system-runner-image}), tagged under the
     * public registry name the runner's successors are pulled by; a warm rerun that holds no such
     * build asks the store and pulls it with this run's own client, in a {@code config.json} of a
     * 0700 directory of the phase's own — the host's docker config is nobody's to write.
     * <p>
     * <b>The machine gate has to be on</b>: the runner's socket reads its subject off a validated
     * bearer, so with {@code QITS_MACHINE_AUTH=0} a runner registers and can never connect.
     * <p>
     * <b>Two phases with {@code host-join} between them</b> (qits-2830): this one decides and
     * declares, {@link #localhostRunner} pulls and starts. The join needs the target's id, and a
     * warm rerun's runner pull is a host pull of the private registry, which only the joined host
     * can make — so the id is settled here, the host joins, and only then is anything pulled. A
     * runner image neither on the host nor in the store still stops the boot HERE, before anything
     * is declared.
     */
    public Phase localhostTarget() {
        return new Phase("target-localhost",
                "declare this host's target in qits-system", ctx -> {
            boot.state.targetId = null;
            boot.state.targetContainer = null;
            pendingTarget = null;
            BootstrapState recorded = new BootstrapState(
                    boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
            recorded.read();
            Http.Response listing = boot.system.targets();
            if (!listing.ok()) {
                throw new IllegalStateException("qits-system did not list its targets: "
                        + listing.describe() + " — no target is started without knowing whose "
                        + "are already there");
            }
            RunnerDecision decision = targetDecision(SystemApi.targetsIn(listing),
                    recorded.localhostTargetId());
            if (decision.claim() == RunnerClaim.NOT_OURS) {
                ctx.skip(decision.reason());
            }
            if (!boot.config.machineAuth()) {
                throw new IllegalStateException("QITS_MACHINE_AUTH=0: a target runner connects "
                        + "with a bearer qits-system validates, and with the machine gate off it "
                        + "validates none — the runner would register and never connect. Rerun "
                        + "with the gate on");
            }
            String domain = boot.config.requiredDomain();
            String version = SeedPhases.systemRunnerVersion(boot);
            String image = targetRunnerImage(domain, version);
            if (!boot.docker.imageExists(image)
                    && boot.docker.imageExists(SeedPhases.systemRunnerImage(version))) {
                Boot.must(boot.docker.tag(SeedPhases.systemRunnerImage(version), image, ctx::log),
                        "tagging the runner image under the registry host failed");
            }
            // Asked of the store now, pulled by target-runner: the pull is a host pull of the
            // private registry, so it waits for host-join (qits-2830).
            boolean pull = !boot.docker.imageExists(image);
            if (pull && !boot.artifacts.imagePublished(SeedPhases.SYSTEM_RUNNER_IMAGE, version)) {
                throw new IllegalStateException(SeedPhases.SYSTEM_RUNNER_IMAGE + ":"
                        + version + " is neither on this host nor in the registry, and only a "
                        + "build makes it: nothing is declared for a runner that cannot be "
                        + "started — rerun without QITS_SKIP_BUILD");
            }
            // Before anything is declared: nothing is declared for a runner that cannot reach
            // the private edge.
            PrivateEdgeResolvers.Resolvers resolvers = awaitResolverEdge(ctx,
                    boot.config.edgeReadyTimeout(), "This host's target runner and its leases");
            int minCi = boot.config.ciConcurrentBuildsEffective();
            int slots = TargetSlots.targetSlotsFor(TargetSlots.hostMemoryBytes(), minCi,
                    TARGET_MIN_WORKSPACE + TARGET_MIN_DESK);

            String id;
            Issued issued = new Issued(null, null);
            boolean registered = false;
            if (decision.claim() == RunnerClaim.DECLARE) {
                Http.Response created = boot.system.createTarget(LOCALHOST_RUNNER,
                        TARGET_DESCRIPTION, minCi, TARGET_MIN_WORKSPACE, TARGET_MIN_DESK);
                if (created.status() != 201) {
                    // Only a refusal is described: a 2xx body carries the token.
                    throw new IllegalStateException("declaring target " + LOCALHOST_RUNNER
                            + " answered " + (created.ok() ? String.valueOf(created.status())
                            : created.describe()));
                }
                JsonNode answer = Json.parse(created.body());
                id = requireTargetId(Json.text(SystemApi.targetOf(answer), "id"));
                // RECORDED BEFORE ANYTHING ELSE IS DONE WITH IT: from here on a rerun has to know
                // this target is ours, whatever happens to this process.
                recordTarget(recorded, id);
                issued = targetIssued(answer, "the create");
                ctx.log("  declared target " + LOCALHOST_RUNNER + " (" + id + "): reservations "
                        + "workspace " + TARGET_MIN_WORKSPACE + ", desk " + TARGET_MIN_DESK
                        + ", ci " + minCi + "; " + slots + " slots — recorded in "
                        + recorded.file());
            } else {
                id = requireTargetId(Json.text(decision.row(), "id"));
                registered = decision.row().path("registered").asBoolean(false);
                if (!recorded.localhostTargetId().map(id::equals).orElse(false)) {
                    recordTarget(recorded, id);
                    ctx.log("  target " + LOCALHOST_RUNNER + " (" + id + ") is the only target, "
                            + "never registered and never seen — an earlier run declared it and "
                            + "did not get to record it. Recorded now in " + recorded.file());
                } else {
                    ctx.log("  target " + LOCALHOST_RUNNER + " (" + id + ") is this "
                            + "installation's" + (registered ? ", and registered" : ""));
                }
            }

            boot.state.targetId = id;
            pendingTarget = new PendingTarget(id, registered, issued, version, image, pull, slots,
                    resolvers);
            ctx.note(id);
        });
    }

    /**
     * What {@code target-localhost} settled and {@code target-runner} starts. Held in memory only:
     * the registration token in it is a value answered once and never written down.
     */
    private record PendingTarget(String id, boolean registered, Issued issued, String version,
                                 String image, boolean pull, int slots,
                                 PrivateEdgeResolvers.Resolvers resolvers) {
    }

    /** Set by {@link #localhostTarget}, read by {@link #localhostRunner}; null when it stood aside. */
    private PendingTarget pendingTarget;

    /**
     * <b>THIS HOST, JOINED TO THE PRIVATE NETWORK AS ITS TARGET'S NODE</b> (qits-2830) — the step
     * the install line's {@code join_network} takes on every other node, which a target this
     * program declares never gets, because nobody runs its install line.
     * <p>
     * <b>Why the boot cannot go on without it.</b> From {@code seed-deploy-artifacts-goservice} on, every
     * private name — {@code registry.qits.<domain>} first — is answered by qits-dns inside the
     * tunnel, with the service's own VIP, reached only through it. The host's dockerd pulls every deployment, every
     * runner rollover and a warm rerun's runner by that name, so until the host has a {@code qits0}
     * tunnel each of those pulls times out. So: after {@code names-ready}, once
     * {@code target-localhost} has settled the target's id, and before {@code target-runner} and
     * the train pull anything.
     * <p>
     * <b>How</b>: {@link HostJoin} — a temporary forward to qits-network-access on
     * {@code qits-private}, the helper fetched through it with this run's own bearer
     * ({@code qits:system}, which the join and download doors admit without a registration check),
     * {@code qits-node-tunnel join} in the host's namespaces, the forward removed in a
     * {@code finally}. The bearer goes by environment NAME, masked. A refusal — 409 while no tunnel
     * holder has reported itself (qits-gateway, seed-deployed before it, reports its key on a cold
     * boot), no {@code /dev/net/tun}, no systemd — fails the phase with the helper's own words.
     * <p>
     * <b>The join does not wait for the tunnel, so this does</b>, bounded by
     * {@code QITS_EDGE_READY_TIMEOUT}: the unit active and a TCP connect from the host's namespace
     * to the tunnel's resolver, 100.96.0.1:53. Then the purpose is proved:
     * {@code https://registry.qits.<domain>/v2/}, resolved there, answers 401. Neither dials an
     * edge.
     * <p>
     * <b>A rerun on a joined host joins nothing</b>: with the unit active and
     * {@link HostJoin#TARGET_FILE} naming this target, there is no forward and no join — only the
     * wait and the proof.
     */
    public Phase hostJoin() {
        return new Phase("host-join",
                "join this host to the private network as its target's node", ctx -> {
            String id = boot.state.targetId;
            if (id == null) {
                ctx.skip("target-localhost declared no target of this installation's, so there is "
                        + "no node for this host to join as");
            }
            HostJoin.requireTargetId(id);
            if (boot.docker.run(Cmd.of(HostJoin.joinedCheck(id)), null).ok()) {
                ctx.log("  " + HostJoin.UNIT + " is active and joined as target " + id
                        + " — no join, only the wait");
            } else {
                joinHost(ctx, id);
            }
            awaitTunnel(ctx);
            // The registry is proved through the tunnel by registry-tunnel, after its seed deploy:
            // until then the seed registry still answers on this host's 443 (qits-3273).
            ctx.note("qits0 up");
        });
    }

    /**
     * <b>The host reaches the deployed registry through its tunnel</b> (qits-3273). Run after
     * {@code seed-deploy-artifacts-goservice}, which removed the seed registry and with it this host's 443:
     * from here on every pull the host's docker daemon makes goes through {@code qits0}, resolved
     * by qits-dns to the deployed registry, qits-artifacts-goservice. The probe trusts the public roots and the
     * platform CA, as the docker daemon does, because the registry may still serve the temporary
     * certificate.
     */
    public Phase registryTunnel() {
        return new Phase("registry-tunnel",
                "prove the registry answers this host through its qits0 tunnel", ctx -> {
            if (boot.state.targetId == null) {
                ctx.skip("this host joined no private network, so there is no tunnel to prove");
            }
            String registryHost = publicRegistryHost(boot.config.requiredDomain());
            try {
                Waiter.await(ctx, "https://" + registryHost + "/v2/ through " + HostJoin.TUNNEL_RESOLVER,
                        boot.config.edgeReadyTimeout(), boot.config.pollInterval(), () -> {
                    String status = registryThroughTunnel(registryHost);
                    return "401".equals(status) ? Waiter.Poll.done(status, status)
                            : Waiter.Poll.pending(status.isBlank() ? "no answer" : status);
                });
            } catch (TimeoutException gaveUp) {
                throw new IllegalStateException(gaveUp.getMessage() + "\nThe tunnel is up and "
                        + "the registry is not reached through it, so every pull of a private image "
                        + "would fail. qits-dns answers " + registryHost + " with "
                        + PlatformModel.application(PlatformModel.ARTIFACTS) + "'s address only "
                        + "while it is `ingress: direct`.");
            }
            ctx.log("  https://" + registryHost + "/v2/, resolved by " + HostJoin.TUNNEL_RESOLVER
                    + ", answers 401");
            ctx.note(registryHost + " answers through qits0");
        });
    }

    /** One probe: the status, or curl's {@code 000} for no answer. */
    private String registryThroughTunnel(String registryHost) {
        ProcessResult probe = boot.docker.run(Cmd.of(HostJoin.registryProbe(registryHost,
                PlatformTrust.anchors())).timeout(Duration.ofMinutes(1)), null);
        return probe.trimmed();
    }

    /** The forward, the helper, the join and the record — the forward removed whatever happens. */
    private void joinHost(PhaseContext ctx, String id) {
        String name = HostJoin.shortName(boot.docker.hostName());
        if (name.isBlank()) {
            throw new IllegalStateException("the docker daemon named no host, so this host has no "
                    + "name to join the private network under");
        }
        String token = boot.bootstrapToken();
        // A forward a dead run left standing would hold the port.
        boot.docker.removeContainer(HostJoin.FORWARD_CONTAINER, null);
        try {
            ctx.status("forwarding 127.0.0.1:" + HostJoin.FORWARD_PORT + " to qits-network-access");
            Boot.must(boot.docker.run(Cmd.of(HostJoin.forwardCreate(boot.config.envName())),
                    ctx::log), "creating the forward to qits-network-access failed");
            Boot.must(boot.docker.start(HostJoin.FORWARD_CONTAINER, ctx::log),
                    "starting the forward to qits-network-access failed");
            ctx.status("installing " + HostJoin.HELPER_PATH);
            Boot.must(boot.docker.run(withToken(HostJoin.fetchHelper(), token), ctx::log),
                    "fetching qits-node-tunnel from " + HostJoin.helperUrl() + " failed");
            ctx.status("joining as target " + id + " under the name " + name);
            Boot.must(boot.docker.run(withToken(HostJoin.join(id, name), token), ctx::log),
                    "qits-node-tunnel join did not join this host — a 409 is no tunnel holder "
                            + "(qits-gateway) reported to qits-network-access yet, and the helper "
                            + "names a missing /dev/net/tun or systemd itself");
            Boot.must(boot.docker.run(Cmd.of(HostJoin.recordTarget(id)), ctx::log),
                    "recording the joined target in " + HostJoin.TARGET_FILE + " failed");
            ctx.log("  joined the private network as target " + id + " (" + name + ")");
        } finally {
            boot.docker.removeContainer(HostJoin.FORWARD_CONTAINER, ctx::log);
        }
    }

    /** A host command carrying the bearer by NAME, its value in the client's environment, masked. */
    private static Cmd withToken(List<String> command, String token) {
        return Cmd.of(command).env(HostJoin.TOKEN_ENV, token).mask(token)
                .timeout(Duration.ofMinutes(5));
    }

    /** The unit active and the tunnel's resolver reachable from the host's namespace — bounded. */
    private void awaitTunnel(PhaseContext ctx) throws Exception {
        try {
            Waiter.await(ctx, "this host's qits0 tunnel to " + HostJoin.TUNNEL_RESOLVER,
                    boot.config.edgeReadyTimeout(), boot.config.pollInterval(), () -> {
                ProcessResult reach = boot.docker.run(Cmd.of(HostJoin.reachCheck())
                        .timeout(Duration.ofMinutes(1)), null);
                String said = reach.tailText(1).strip();
                return reach.ok() ? Waiter.Poll.done(said, said)
                        : Waiter.Poll.pending(said.isBlank() ? "exit " + reach.exitCode() : said);
            });
        } catch (TimeoutException gaveUp) {
            throw new IllegalStateException(gaveUp.getMessage() + "\nThe join answered, and "
                    + "the tunnel did not come up: `systemctl status " + HostJoin.UNIT
                    + "` and `journalctl -u " + HostJoin.UNIT + "` on this host say why.");
        }
    }

    /**
     * <b>THIS HOST'S TARGET RUNNER, pulled if it has to be and started</b> — the second half of
     * {@link #localhostTarget}, after {@code host-join}. A warm rerun that holds no runner image
     * pulls it by its registry name with the host's daemon, which reaches the private registry
     * only through the {@code qits0} tunnel {@code host-join} has just proved. The three shared
     * volumes exist before the runner that may only mount them starts. See {@link #startOrResume}
     * for every state a rerun finds the container in.
     */
    public Phase localhostRunner() {
        return new Phase("target-runner",
                "start this host's target runner as a container", ctx -> {
            boot.state.targetContainer = null;
            PendingTarget target = pendingTarget;
            if (target == null) {
                ctx.skip("target-localhost declared no target of this installation's, so there is "
                        + "no runner to start");
            }
            if (target.pull()) {
                pull(ctx, publicRegistryHost(boot.config.requiredDomain()), target.image());
            }
            for (String[] shared : TARGET_SHARED_VOLUMES) {
                Boot.must(boot.docker.ensureVolume(shared[1], null),
                        "creating the shared volume " + shared[1] + " failed");
            }
            String container = startOrResume(ctx, targetKind(), target.id(), target.registered(),
                    target.issued(), target.version(), target.image(), target.slots(),
                    target.resolvers());
            boot.state.targetContainer = container;
            ctx.note(container);
        });
    }

    private static String requireTargetId(String id) {
        if (id.isBlank()) {
            throw new IllegalStateException("qits-system named no id for target "
                    + LOCALHOST_RUNNER);
        }
        return id;
    }

    private static void recordTarget(BootstrapState state, String id) throws IOException {
        state.put(BootstrapState.LOCALHOST_TARGET_ID_KEY, id);
        state.write();
    }

    /**
     * One pull by the host's daemon with this run's own client as the pair docker's token dance
     * needs, in a {@code config.json} of a 0700 directory this call makes and removes —
     * {@link #push}'s rules, for a read. Masked, against the day docker quotes a config back.
     */
    private void pull(PhaseContext ctx, String registryHost, String reference) throws IOException {
        String clientId = boot.state.bootstrapClientId;
        String secret = boot.state.bootstrapSecret;
        boolean credential = clientId != null && secret != null && !secret.isBlank();
        // createTempDirectory is 0700: the file it holds is a credential.
        Path config = Files.createTempDirectory("qits-docker-pull-");
        try {
            if (credential) {
                Files.writeString(config.resolve("config.json"), SeedPhases.dockerConfigJson(
                        List.of(registryHost), clientId, secret), StandardCharsets.UTF_8);
            }
            ctx.status("pulling " + reference);
            Cmd pull = Cmd.of(DockerArgv.pull(Docker.BIN, config.toString(), reference))
                    .timeout(Duration.ofMinutes(30));
            if (credential) {
                pull.mask(secret).mask(SeedPhases.dockerAuth(clientId, secret));
            }
            Boot.must(boot.docker.run(pull, ctx::log), "the pull of " + reference + " failed — "
                    + "the host's daemon reaches the registry by its public name, "
                    + registryHost + ", which is private: the daemon reaches it only through "
                    + "this host's qits0 tunnel, which host-join joins and proves");
        } finally {
            Files.deleteIfExists(config.resolve("config.json"));
            Files.deleteIfExists(config);
        }
    }

    /**
     * <b>The target, CONNECTED and IN SERVICE — the one fact that says this platform can execute a
     * run.</b> A container that started is not that fact: qits-system is the party a CI lease
     * depends on, so this asks it, with the patience every other health wait here has. A new target
     * starts quarantined until its first health check passes, and the bootstrap does not wait on
     * that check — the first release replay is the proof it would have been; it lifts it through
     * the greenlight with this run's own bearer ({@code qits:system}, which the door admits since
     * qits-1333 — no forwarded identity pair), and a target already in service is not greenlit
     * again.
     * <p>
     * <b>Connected and greenlit is all it needs — never a sign-in.</b> A target's {@code login}
     * (and {@code slots}) checks are reported and never quarantine it, and CI leases are not
     * gated by sign-in at all; so a cold host nobody has signed in on yet passes here, runs every
     * release replay, and holds its WORKSPACE and DESK leases QUEUED until someone runs
     * {@code qits targets sign-in --target localhost} — or until the shared
     * {@code qits_shared_dot_claude} volume already carries a login.
     * <p>
     * <b>Skipped whenever {@code target-localhost} stood aside.</b>
     */
    public Phase localhostTargetConnected() {
        return new Phase("target-connected",
                "wait for this host's target to connect, and put it in service", ctx -> {
            String id = boot.state.targetId;
            if (id == null) {
                ctx.skip("target-localhost started no runner, so there is no target of this "
                        + "installation's to wait for");
            }
            JsonNode target;
            try {
                target = Waiter.await(ctx, "target " + LOCALHOST_RUNNER
                                + " connected to qits-system",
                        boot.config.healthTimeout(), Duration.ofSeconds(5),
                        () -> targetConnection(boot.system.targets(), id));
            } catch (TimeoutException gaveUp) {
                throw new IllegalStateException(gaveUp.getMessage() + "\n" + targetEvidence(id));
            }
            ctx.log("  target " + LOCALHOST_RUNNER + " (" + id + ") is connected");
            if (!target.path("quarantined").asBoolean(false)) {
                ctx.note("connected, in service");
                return;
            }
            ctx.log("  quarantined: " + Json.text(target, "quarantineReason")
                    + " — greenlighting it");
            Http.Response lifted = boot.system.greenlight(id);
            if (!lifted.ok()) {
                throw new IllegalStateException("greenlighting target " + LOCALHOST_RUNNER
                        + " answered " + lifted.describe() + "\n" + targetEvidence(id));
            }
            JsonNode after = SystemApi.targetNamed(boot.system.targets(), LOCALHOST_RUNNER)
                    .orElse(null);
            if (after == null || !after.has("quarantined")
                    || after.path("quarantined").asBoolean(true)) {
                throw new IllegalStateException("target " + LOCALHOST_RUNNER + " is still "
                        + "quarantined after the greenlight\n" + targetEvidence(id));
            }
            ctx.note("connected, greenlit");
        });
    }

    /** One poll of the listing: done once OUR target is connected, and not before. */
    static Waiter.Poll<JsonNode> targetConnection(Http.Response listing, String id) {
        if (!listing.ok()) {
            return Waiter.Poll.pending("targets: " + listing.describe());
        }
        Optional<JsonNode> target = SystemApi.targetNamed(listing, LOCALHOST_RUNNER);
        if (target.isEmpty()) {
            return Waiter.Poll.pending("qits-system lists no target " + LOCALHOST_RUNNER);
        }
        if (!id.equals(Json.text(target.get(), "id"))) {
            return Waiter.Poll.pending("qits-system's " + LOCALHOST_RUNNER + " is "
                    + Json.text(target.get(), "id") + ", not " + id);
        }
        if (target.get().path("connected").asBoolean(false)) {
            return Waiter.Poll.done(target.get(), "connected");
        }
        return Waiter.Poll.pending(target.get().path("registered").asBoolean(false)
                ? "registered, not connected"
                : "not registered yet");
    }

    /**
     * What a failed wait is told with: the target's own quarantine reason and the container's last
     * words. Both are reads that may not answer, and neither may turn one failure into two.
     */
    private String targetEvidence(String id) {
        StringBuilder evidence = new StringBuilder();
        SystemApi.targetNamed(boot.system.targets(), LOCALHOST_RUNNER).ifPresent(row -> {
            String reason = Json.text(row, "quarantineReason");
            evidence.append("qits-system: registered=")
                    .append(row.path("registered").asBoolean(false))
                    .append(", connected=").append(row.path("connected").asBoolean(false))
                    .append(reason.isBlank() ? "" : ", quarantined: " + reason).append('\n');
        });
        String container = boot.state.targetContainer;
        if (container != null) {
            ProcessResult logs = boot.docker.logsTail(container, 20);
            evidence.append("docker logs --tail 20 ").append(container).append(":\n")
                    .append(logs.tailText(20));
        }
        return evidence.toString();
    }

    // --- the public identity ------------------------------------------------------------------------

    /**
     * <b>THE PROJECT EVERY PLATFORM REPOSITORY BELONGS TO, before the first one is created.</b>
     * Nothing this run seeds has a public address until there is a project to hold it: the clone url
     * is {@code /git/<projectId>/<repoName>} and the id in it is this project's.
     * <p>
     * <b>The project is qits-projects' OWN to create, and this phase releases it rather than making
     * one.</b> Two seeds of one project are two projects with one name, so the service's startup
     * self-seed is the single writer — it mints the id, names the project after the wrapper and
     * creates the wrapper's own origin on the git host.
     * <p>
     * <b>The seed service starts with that self-seed HELD, and the reason is a race with no other
     * cure.</b> Creating the wrapper origin needs a bearer for the git host, and the idp is a seed
     * service starting in the same second. A self-seed that fired first would fail, roll its own
     * transaction back — project row included — and not try again until the container restarted. So
     * the stack file spells {@code QITS_STARTUP_SEED_ENABLED=false}, this phase turns it on once
     * {@code seed-health} has watched the idp answer, and the wait below is then a wait on work
     * that can succeed.
     * <p>
     * <b>Only the seed service is ever released.</b> On a platform whose qits-projects is deployed,
     * there is no seed service to update and the project already exists — the phase is then the wait
     * alone, which is what a rerun costs.
     * <p>
     * <b>It creates the project and NOT the catalogue.</b> The seed's other switch
     * ({@code QITS_STARTUP_SEED_RECONCILE_REPOSITORIES=false}, see the stack file) keeps the wrapper
     * reconcile out of the seed window: under the 2026-08-21 ruling no storage id is a name, so a
     * reconcile against a platform whose repositories do not exist yet would mirror all of them in
     * from the org. This run creates them, and the reconcile first runs on the DEPLOYED container,
     * where every entry matches a row by alias.
     */
    public Phase qitsProject() {
        return new Phase("qits-project", "the '" + PlatformModel.PROJECT
                + "' project qits-projects seeds itself", ctx -> {
            boot.awaitHealth(ctx, "qits-projects at " + boot.projects.base(),
                    boot.projects::health);
            releaseSelfSeed(ctx);
            QitsProject project = Waiter.await(ctx, "the '" + PlatformModel.PROJECT
                            + "' project in " + boot.projects.base(),
                    boot.config.healthTimeout(), boot.config.pollInterval(),
                    () -> qitsProject(boot.projects.projects())
                            .map(found -> Waiter.Poll.done(found, found.id()))
                            .orElseGet(() -> Waiter.Poll.pending(
                                    "the self-seed has not created it yet")));
            // THE SLUG BESIDE THE ID: the git host's registry resolves a name under the slug
            // (git-repos), while every clone url and event this run writes keeps the id.
            boot.state.projectId = project.id();
            boot.state.projectSlug = project.slug();
            ctx.log("  project " + PlatformModel.PROJECT + " is " + project.id()
                    + " (slug " + project.slug() + ")");
            ctx.note(project.id());
        });
    }

    /** The key the seed stack holds qits-projects' startup self-seed with. */
    static final String SELF_SEED_ENABLED = "QITS_STARTUP_SEED_ENABLED";

    /**
     * Turns the seed qits-projects' self-seed on, or says why there was nothing to turn on.
     * <p>
     * The seed SERVICE only: a deployed qits-projects was started by the deployer from settings
     * that spell no such key, so its self-seed has been on since it booted and the project is
     * already there. The stack-qualified name is asked first and the bare alias second because the
     * deployer names its own service after the bare alias once it has taken the application over.
     */
    private void releaseSelfSeed(PhaseContext ctx) {
        String alias = PlatformModel.wireAlias(PROJECTS, boot.config.envName());
        List<String> services = boot.docker.serviceNames();
        String service = Docker.stackService(Docker.STACK, alias);
        if (!services.contains(service)) {
            ctx.log("  no seed " + service + " — qits-projects is the deployer's, and its self-seed "
                    + "has been on since it booted");
            return;
        }
        ctx.log("  releasing the self-seed on " + service + ": the idp answers now, so the wrapper "
                + "origin it creates can be authorised");
        Boot.must(boot.docker.serviceEnvAdd(service, List.of(SELF_SEED_ENABLED + "=true"),
                        Duration.ofMinutes(10), ctx::log),
                "releasing the self-seed on " + service + " failed");
    }

    /**
     * The {@code qits} project's id in a listing answer, if that listing names one.
     * <p>
     * Matched on the SLUG as well as the name, because the two are different fields with the same
     * value here and only one of them is what other things are named after. Kept static and pure so
     * the shape of qits-projects' listing is provable without one.
     */
    static Optional<String> qitsProjectId(Http.Response listing) {
        return qitsProject(listing).map(QitsProject::id);
    }

    /** The {@code qits} project as {@code qits-project} keeps it: its id and its slug. */
    record QitsProject(String id, String slug) {
    }

    /**
     * The {@code qits} project in a listing answer — its id, and its slug, which is the name
     * itself when the entry carries none (a slug is what the git host's by-name route resolves
     * under, so an entry without one is read as the name it was matched by).
     */
    static Optional<QitsProject> qitsProject(Http.Response listing) {
        if (!listing.ok()) {
            return Optional.empty();
        }
        for (JsonNode entry : Json.parse(listing.body()).path("entries")) {
            JsonNode project = entry.path("project");
            if (PlatformModel.PROJECT.equals(Json.text(project, "name"))
                    || PlatformModel.PROJECT.equals(Json.text(project, "slug"))) {
                String id = Json.text(project, "id");
                if (id.isBlank()) {
                    return Optional.empty();
                }
                String slug = Json.text(project, "slug");
                return Optional.of(new QitsProject(id, slug.isBlank() ? PlatformModel.PROJECT : slug));
            }
        }
        return Optional.empty();
    }

    /**
     * Every project slug the platform holds, or none.
     * <p>
     * <b>A courtesy read, and it must never end the run.</b> It exists so the closing report can
     * count the projects against the certificate's name budget; a report is not worth failing a
     * boot for, so a listing that does not answer prints the shape without the count.
     */
    private List<String> projectSlugs() {
        try {
            return projectSlugs(boot.projects.projects());
        } catch (RuntimeException unavailable) {
            return List.of();
        }
    }

    /**
     * The slugs in a listing answer, in the order it gave them.
     * <p>
     * The SLUG and not the name: the slug is the public spelling of a project everywhere a name
     * reaches DNS, and {@code <app>.<slug>.<domain>} is one of those places. Kept static and pure
     * so the shape of qits-projects' listing is provable without one.
     */
    static List<String> projectSlugs(Http.Response listing) {
        if (!listing.ok()) {
            return List.of();
        }
        List<String> slugs = new ArrayList<>();
        for (JsonNode entry : Json.parse(listing.body()).path("entries")) {
            String slug = Json.text(entry.path("project"), "slug");
            if (slug != null && !slug.isBlank() && !slugs.contains(slug)) {
                slugs.add(slug);
            }
        }
        return List.copyOf(slugs);
    }

    // --- the closing report ------------------------------------------------------------------------

    public Phase summary() {
        return new Phase("summary", "the platform", ctx -> {
            List<String> report = boot.state.summary;
            report.add("");
            for (String line : boot.docker.ps("table {{.Names}}\t{{.Status}}")) {
                if (line.contains("qits") || line.startsWith("NAMES")) {
                    report.add(line);
                }
            }
            String env = boot.config.envName();
            report.add("");
            // THE BROWSER DOOR IS THIS PLATFORM'S OWN PROJECT DOOR — see
            // BootstrapConfig.publicOrigin.
            String door = boot.config.publicOrigin();
            // THE LOGIN IS A SERVICE HOST, like every other. A door serves no /idp path.
            String idp = boot.config.idpOrigin();
            String authority = boot.config.envAuthority();
            // EVERY PUBLIC NAME IS READ RIGHT TO LEFT, <app>[.<env>].<project>.<domain>, and the
            // PROJECT LABEL IS MANDATORY: there is no unqualified application tier and no
            // top-level <env>.<domain> tier. This platform is simply the project called `qits`, so
            // an app host is <app>. of ITS innermost door and nothing else — <app>.qits.<domain>,
            // since that project has environments disabled (PlatformModel.PROJECT_HAS_ENVIRONMENTS).
            String apex = boot.config.requiredDomain();
            String appHost = "https://<app>." + authority;
            // Both depths on the return list whatever this project's shape: it is an allow-list,
            // not a router.
            String returns = "*." + boot.config.projectAuthority() + " and *."
                    + PlatformModel.innermostDoor(true, env, boot.config.projectAuthority());
            report.add("edge:      " + door + "/  — the host's one HTTP port, in front of every "
                    + "environment. The");
            report.add("           DOOR ITSELF SERVES ONE ROUTE: GET / redirects to the projects "
                    + "host, and every");
            report.add("           other path on it is a 404 — each service answers on a name of "
                    + "its own below.");
            report.add("           The registry, the mirror and the git host publish no port of "
                    + "their own: each is");
            report.add("           reached at its public name below, over TLS. "
                    + "EVERY method on");
            report.add("           those three names needs a bearer, reads included. All three "
                    + "are private: their");
            report.add("           names resolve to their VIPs on qits-private, which this "
                    + "host reaches through");
            report.add("           its qits0 node tunnel — joined by the host-join phase as the "
                    + "localhost target's");
            report.add("           node. Containers resolve them through qits-dns.");
            report.add("apps:      EVERY SERVICE HAS A HOST OF ITS OWN: " + appHost + "/ serves");
            report.add("           that service's UI at / and its wire routes beside it — idp, "
                    + "ci, projects,");
            report.add("           workspaces, docs, artifacts, events, "
                    + "deployments, system, and the");
            report.add("           three above.");
            report.add("           EVERY NAME CARRIES ITS PROJECT: <app>." + apex + " and "
                    + "<app>." + env + "." + apex + " are retired");
            report.add("           and serve nothing, and so is the bare apex " + apex
                    + " — a name is read right to");
            report.add("           left, <app>[.<env>].<project>." + apex + ". Another "
                    + "project's hosts have the same");
            report.add("           shape with its own slug: <app>.<env>.<project>." + apex
                    + ", or <app>.<project>." + apex);
            report.add("           where that project supports no environments.");
            report.add("           ONE LOGIN COVERS THEM ALL: the session cookie is scoped to "
                    + boot.config.browserSsoCookieDomain() + " and the");
            report.add("           idp accepts a return to " + returns + " — exactly one extra "
                    + "label, same port.");
            report.add("sign in:   " + idp + "/idp/login — the login page, on the idp's own host.");
            report.add("           It is where a passkey ceremony happens and the only origin the "
                    + "idp accepts one");
            report.add("           from. Any service host sends an anonymous browser here and "
                    + "takes it back after.");
            String registry = publicRegistryHost(apex);
            String mirror = publicMirrorHost(apex);
            if (boot.state.progressMovedTo != null) {
                report.add("progress:  the bootstrap's progress page moved to "
                        + boot.state.progressMovedTo + " at edge-tls-handoff, when");
                report.add("           443 went to the edge, and was retired with the edge's seed "
                        + "deploy.");
            }
            report.add("registry:  " + registry
                    + " — the platform's OWN images and packages ("
                    + PlatformModel.wireAlias(PlatformModel.ARTIFACTS, env) + ")");
            report.add("mirror:    " + mirror
                    + " — everything third-party, cached (qits-platform-mirror).");
            report.add("login:     a PULL needs a credential now as much as a PUSH, and a person's "
                    + "is COMMISSIONED —");
            report.add("           the idp issues one per context, so no static pair is handed "
                    + "out. Ask for yours");
            report.add("           from a container, because the idp is private and answers at "
                    + "its alias on " + Boot.PRIVATE_NETWORK + ":");
            report.add("             docker run --rm --network " + Boot.PRIVATE_NETWORK
                    + " curlimages/curl -s -u <client>:<secret> \\");
            report.add("               -H 'Content-Type: application/json' \\");
            report.add("               -d '{\"contextKind\":\"workstation\",\"contextId\":\""
                    + "<hostname>\"}' \\");
            report.add("               " + boot.config.idpDialUrl() + "/api/clients");
            report.add("           <client>:<secret> is a service client out of "
                    + ".qits-bootstrap.env, and a commissioned");
            report.add("           credential inherits ITS access — so name "
                    + PlatformModel.wireAlias(PlatformModel.ARTIFACTS, env)
                    + ", the one that may write.");
            report.add("           The answer's clientId and secret are the credential:");
            // The public name, over the edge's real certificate: the one every puller of the
            // platform presents its credential for.
            report.add("             docker login "
                    + publicRegistryHost(boot.config.requiredDomain())
                    + " -u <clientId> -p <secret>");
            report.add("           Hand it back when the workstation is done with it: DELETE "
                    + "/idp/api/clients/<clientId>.");
            report.addAll(registerLines(idp + "/idp/register",
                    boot.state.registerToken, boot.state.registerTokenRecorded,
                    boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME).toString()));
            report.add("ipv6:      ONE HOST RULE, and without it every vhost client HANGS rather "
                    + "than fails. The");
            report.add("           launcher installs it on each run, so it is already in place "
                    + "unless the run said");
            report.add("           otherwise — it needs root, and a warning there means it is "
                    + "yours to run:");
            report.add("             sudo ip6tables -I INPUT -i lo -p tcp --dport "
                    + boot.config.port() + " -j REJECT \\");
            report.add("               --reject-with tcp-reset");
            report.add("           The resolver answers ::1 first for a *.localhost name and "
                    + "swarm's routing mesh is");
            report.add("           IPv4-only: the ingress listener ACCEPTS the v6 connection and "
                    + "never serves it, so");
            report.add("           curl, docker, git, maven and npm all sit there. The reset "
                    + "makes each one fall back");
            report.add("           to IPv4 at once. A host-mode publish never had this — "
                    + "docker-proxy bound both");
            report.add("           families — so it arrives with ingress. The rule does NOT "
                    + "survive a reboot, which");
            report.add("           is why the launcher installs it every time rather than once.");
            report.add("memory:    the host-oom phase configures systemd-oomd and swap on this host, "
                    + "so memory");
            report.add("           pressure kills ONE workload instead of hanging the machine — the "
                    + "kernel's own");
            report.add("           killer never fires in time, and oomd ignores oom_score_adj. A "
                    + "warning there");
            report.add("           means it is yours to run:");
            report.add("             sudo apt-get install -y systemd-oomd");
            report.add("             printf '[Slice]\\nManagedOOMMemoryPressure=kill\\n"
                    + "ManagedOOMMemoryPressureLimit=" + HostOomd.PRESSURE_LIMIT + "\\n' \\");
            report.add("               | sudo tee /etc/systemd/system/system.slice.d/"
                    + HostOomd.DROP_IN);
            report.add("             printf '[Slice]\\nManagedOOMSwap=kill\\n' \\");
            report.add("               | sudo tee /etc/systemd/system/-.slice.d/" + HostOomd.DROP_IN);
            report.add("             # and [Service] ManagedOOMPreference=omit under "
                    + "/etc/systemd/system/<unit>.d/ for");
            report.add("             #   " + String.join(" ", HostOomd.OMIT_UNITS)
                    + " — containerd holds every");
            report.add("             #   container's shim, so oomd killing it stops every "
                    + "container at once");
            report.add("             sudo systemctl daemon-reload && sudo systemctl restart "
                    + "systemd-oomd");
            report.add("             # swap: oomd asks for it — without it a host livelocks faster "
                    + "than oomd reacts");
            report.add("           `oomctl` lists the two rules when it is in place.");
            report.add("network:   the host-bbr phase makes BBR this host's TCP congestion control, "
                    + "because cubic");
            report.add("           collapses on a route that drops 1-2% and BBR does not. A new "
                    + "container is born");
            report.add("           with the host's value; a running one keeps its own until it "
                    + "is recreated. A");
            report.add("           warning there means it is yours to run:");
            report.add("             echo tcp_bbr | sudo tee " + HostBbr.MODULES_FILE);
            report.add("             echo net.ipv4.tcp_congestion_control=bbr | sudo tee "
                    + HostBbr.SYSCTL_FILE);
            report.add("             sudo sysctl -w net.ipv4.tcp_congestion_control=bbr");
            report.add("           and remove any other net.ipv4.tcp_congestion_control line the "
                    + "phase named.");
            report.add("workloads: " + PlatformModel.wireAlias("containers", env)
                    + " on qits-net — the orchestrator that holds the");
            report.add("           docker socket. No host port and no public route: every caller "
                    + "is a machine");
            report.add("           on this network, and every route of it is behind the machine "
                    + "gate.");
            // THE TARGET THIS RUN STARTED OR FOUND, by container — the one name a person needs to
            // read its log. It is not a deployment, so nothing else here names it.
            if (boot.state.targetContainer != null) {
                report.add("target:    " + boot.state.targetContainer + " (" + LOCALHOST_RUNNER
                        + ") — a plain container on this host, not a");
                report.add("           deployment: it rolls itself over when qits-system pins a "
                        + "newer version.");
                report.add("           Read it with: docker logs -f "
                        + boot.state.targetContainer);
            }
            // THE PUBLIC FORM AND NOTHING ELSE. /git/<repoId> is the storage scheme — qits-projects'
            // internal address for the bare — and the deployed git host serves it to that service's
            // client alone. Printing it here would be printing an address a person is refused.
            //
            // THE SLUG IS THE PUBLIC SPELLING OF THE FIRST SEGMENT. qits-projects matches the
            // project segment by id OR slug and the git host passes it through verbatim, so
            // /git/qits/<repo>.git is the address a person is given — a name they can read and
            // type, rather than the uuid a machine holds. The machine form is printed beside it,
            // below, because that is what every service on qits-net dials.
            String project = boot.state.projectId == null || boot.state.projectId.isBlank()
                    ? "<projectId>" : boot.state.projectId;
            String githost = "https://" + EdgeAddresses.host("githost", apex);
            report.add("git host:  " + githost + "/git/"
                    + PlatformModel.PROJECT + "/<repo>.git — qits-githost, through the edge.");
            report.add("           The first segment is the PROJECT (" + PlatformModel.PROJECT
                    + " holds every repository this run seeded)");
            report.add("           and the second is the repository's name. That pair is the only "
                    + "clone url there is:");
            report.add("           /git/<repoId> is the storage scheme, and the git host serves it "
                    + "to qits-projects alone.");
            report.add("           EVERY method needs a bearer here, reads included — as on the "
                    + "two registry names");
            report.add("           since the flip. Mint one and clone with it:");
            report.add("             curl -u <client>:<secret> " + githost
                    + "/token        (the access_token is in the answer)");
            report.add("             git -c http.extraHeader=\"Authorization: Bearer <token>\" "
                    + "clone \\");
            report.add("               " + githost + "/git/"
                    + PlatformModel.PROJECT + "/qits-qits.git");
            report.add("           The clients and where their secrets are recorded are on the "
                    + "machines: line below.");
            report.add("           The first segment is the SLUG above or the project's id, and "
                    + "both always resolve.");
            report.add("           On qits-net it is " + boot.config.gitHostUrl() + "/" + project
                    + "/<repo>, which is what every service dials.");
            report.add("mode:      restore — every checkout was stood at its newest release tag, "
                    + "and that is what the seed");
            report.add("           images and the deployments were both built from. Local mains "
                    + "were pushed and deploy");
            report.add("           nothing.");
            if (boot.config.shipMains()) {
                report.add("           --ship-mains WAS SET AND IGNORED: a deployment is "
                        + "qits/<app>:<version> and an unreleased");
                report.add("           main has no version, so shipping one is not something this "
                        + "platform can be asked for.");
            }
            report.add("dev loop:  there is no push that deploys. Cut a release request in "
                    + "qits-projects and the platform");
            report.add("           deploys it: the tag fires the release build, the build "
                    + "announces the version, and the");
            report.add("           deployer pulls qits/<app>:<version>. A rerun of this boot "
                    + "restores the last release.");
            report.add("deploy:    a RELEASE deploys — qits-projects tags, qits-ci publishes "
                    + "qits/<app>:<version> and");
            report.add("           announces it, qits-deployments enters a deployment request "
                    + "and pulls that image.");
            report.add("           Pushing a branch deploys nothing, and environment/<name> is "
                    + "retired: there is no");
            report.add("           deploy ref on this platform. Every application takes that "
                    + "same road into the one");
            report.add("           environment: there is no second kind of service and no "
                    + "second plane to deploy onto.");
            report.add("swarm:     " + boot.state.swarm + ". qits-net is an attachable overlay: "
                    + "swarm services and");
            report.add("           plain containers share it and resolve each other by name.");
            report.add("topology:  qits-deployments owns the environments, the services,");
            report.add("           the links AND the deployments — one component, at "
                    + boot.config.platformDeploymentsUrl());
            report.add("names:     every service answers to " + env
                    + "-qits-<app>, and deployed containers are");
            report.add("           qits-pd-" + env + "-qits-<app>-<id8>. One shape: the bare "
                    + "qits-<app> a platform");
            report.add("           service used to answer to is not a name on this platform "
                    + "any more.");
            report.add("main:      finalized by the release AFTER its deployment lands — "
                    + "qits-projects merges the release");
            report.add("           tag back. A direct push needs -o qits.token="
                    + boot.config.pushToken());
            if (boot.config.machineAuth()) {
                report.add("machines:  ENFORCED on ci, deployments, artifacts — the idp "
                        + "derives its own issuer from the domain");
                report.add("           the seed services' clients were created at the idp and "
                        + "their secrets recorded");
                report.add("           in qits-deployments' resource registry. Only "
                        + PlatformModel.bootstrapClientId(env) + "'s is in");
                report.add("           " + boot.state.wrapperDir.resolve(".qits-bootstrap.env"));
            } else {
                report.add("machines:  gate OFF (QITS_MACHINE_AUTH=0) — ci, deployments "
                        + "and artifacts trust the network");
            }
            report.add("state:     seed compose + .qits-bootstrap.env in " + boot.state.wrapperDir);
            // qits-dns keeps the zone; the report reads it back and looks two names up, and every
            // answer — a failed one included — is a line rather than a failed boot.
            report.addAll(domainLines(apex, env, Acme.mode(boot.config),
                    Acme.email(boot.config, apex), boot.state.certificate,
                    // The name budget grows per PROJECT, so the list comes from the platform. A
                    // read that does not answer prints the shape without the count — the same
                    // courtesy every optional read in this program keeps.
                    projectSlugs(),
                    ExtraSans.of(boot.config, apex), dnsReport(apex)));
            report.add("images:    phase 1 built qits/workspace-base, qits/workspace, "
                    + "qits/projects-daemon and");
            report.add("           qits/project-agent at the versions qits-workspaces, qits-projects "
                    + "and qits-system pin,");
            report.add("           and images-publish pushed them; the release replays rebuild "
                    + "them. Nothing is supplied by hand.");
            report.addAll(deferredLines());
            report.forEach(ctx::log);
        });
    }

    /**
     * The {@code dns:} lines' IO: the zone read twice — public, then private — with this run's
     * token, and {@code node.<domain>} and {@code idp.qits.<domain>} looked up by the JVM. Done
     * here, at the very end, because a lookup now caches nothing a later phase depends on.
     */
    private List<String> dnsReport(String domain) {
        String token = boot.config.dnsHetznerToken().map(String::strip).orElse("");
        HetznerZone.Listing publics = null;
        HetznerZone.Listing privates = null;
        if (!token.isEmpty()) {
            HetznerZone zone = new HetznerZone(boot.http, token, domain);
            publics = zone.labelled(HetznerZone.PUBLIC);
            privates = zone.labelled(HetznerZone.PRIVATE);
        }
        return dnsLines(domain, PublicIp.of(boot.config), publics, privates, List.of(
                lookup("node." + domain), lookup(EdgeAddresses.host(Boot.IDP_LABEL, domain))));
    }

    /**
     * <b>What phase 1 did NOT build, and why</b> — {@link PlatformModel#DEFERRED_TO_PHASE_4} and
     * {@link PlatformModel#NOT_BUILT}, one line each under its own heading, so the boot states its
     * own gap rather than leaving it to be found (qits-889). The two are not the same gap: the
     * first six are satellites phase 4 (the release replays and the train) still wants built, the
     * last three are retired or unused model entries nothing ahead of phase 1 wants at all.
     */
    static List<String> deferredLines() {
        List<String> lines = new ArrayList<>();
        lines.add("deferred:  phase 1 builds everything the platform runs but these, deferred to "
                + "phase 4:");
        PlatformModel.DEFERRED_TO_PHASE_4.forEach((name, reason) ->
                lines.add("             " + PlatformModel.repo(name) + " — " + reason));
        lines.add("not built: retired or unused, and built nowhere in this boot:");
        PlatformModel.NOT_BUILT.forEach((name, reason) ->
                lines.add("             " + PlatformModel.repo(name) + " — " + reason));
        return lines;
    }

    /**
     * <b>The seed-only volumes this run created, removed with the legacy builders and for the same
     * reason.</b> {@code qits-maven-seed} is the temporary Maven repository the first-boot
     * dependency cycle is broken with, and the next bootstrap builds another one.
     * {@code qits-maven-cache} is the third-party download cache every seed build shares.
     * <p>
     * <b>The cache is the contested one, and both sides are real.</b>
     * {@code UnwrapPhases.KEEP} holds it through a data reset on purpose: re-fetching the
     * dependency world is what got this host throttled by Maven Central and killed a boot on a 502.
     * That argument is about a machine that reruns the boot, which is the dev loop — and the dev
     * loop is exactly what {@code QITS_KEEP_BUILDER=1} is for. A server boots once and then wants
     * the disk back, so the default takes it.
     */
    static final List<String> SEED_ONLY_VOLUMES = List.of("qits-maven-seed", "qits-maven-cache");

    /**
     * <b>Teardown of the bootstrap's BUILD PLANE, and {@link Docker#BUILDKITD} is deliberately not
     * part of it.</b>
     * <p>
     * That container is the platform's, not this run's. The bootstrap only made it first — it has
     * to build the seed images before any platform exists — and from its first deployment on
     * qits-containers owns the same name, image and state volume, re-ensuring it onto qits-net so
     * every CI build dials {@code tcp://qits-buildkitd:1234}. Removing it here would throw away the
     * warm cache the next build wants and leave qits-containers to make it again cold. So this
     * phase leaves the container and {@link Docker#BUILDKIT_STATE_VOLUME} standing.
     * <p>
     * <b>What it does still reclaim is the buildx era.</b> The bootstrap used to create a
     * {@code qits-bootstrap-builder-v<n>} buildx builder and bump its name whenever a driver-opt
     * changed, and each bump stranded its predecessor's container and its multi-gigabyte state
     * volume — 13.7 GB measured on wohlben.eu. Nothing creates one any more, so every builder under
     * that prefix on this host is a leftover and all of them go. {@code buildx rm} is what removes
     * the volume: it is the only command that knows the name buildx gave it
     * ({@code buildx_buildkit_<builder>0_state}), and guessing at volume names is how someone's
     * data goes.
     * <p>
     * The seed-only volumes go with them. <b>THE COST IS A COLDER RE-BOOTSTRAP</b>: the seed's
     * Maven containers re-fetch from Maven Central. {@code QITS_KEEP_BUILDER=1} is the dev loop's
     * answer, and this phase is skipped whole.
     * <p>
     * <b>It removes no images, and that absence is deliberate.</b> The bootstrap does rebuild
     * images under fixed tags — {@code qits/graalvmce-musl-builder:jdk-25} and the
     * {@code qits/build-images/*:latest} step images — so each rebuild leaves its predecessor
     * dangling. But a dangling image carries no record of the tag it used to hold, so nothing here
     * can tell one of ours from one of somebody else's on a shared host, and a blanket prune is a
     * sweep that guesses. Attributed image deletion is qits-containers' gc endpoint, driven by
     * qits-platform-orchestrator with the platform's pin set in hand; it is that component's job
     * and not this one's.
     */
    public Phase teardownBootstrapBuilder() {
        return new Phase("teardown-bootstrap-builder",
                "reclaim the legacy buildx builders and the seed caches", ctx -> {
            if (boot.config.keepBuilder()) {
                ctx.skip("QITS_KEEP_BUILDER=1 — the seed caches stay");
            }
            List<String> reclaimed = new ArrayList<>();
            ctx.log("  " + Docker.BUILDKITD + " stays: the platform owns it from here, and its "
                    + "cache volume with it");
            // An empty "current": there is no builder of ours in use any more, so everything under
            // the prefix is a leftover.
            for (String stale : Docker.staleBuilders(boot.docker.builderRows(), "")) {
                ctx.log("  removing the legacy buildx builder " + stale + " and its state volume");
                ProcessResult removed = boot.docker.removeBuilder(stale, ctx::log);
                if (removed.ok()) {
                    reclaimed.add(stale);
                } else if (Docker.alreadyGone(removed)) {
                    ctx.log("  " + stale + " was gone by the time this asked");
                } else {
                    ctx.warn("could not remove the builder " + stale + ": "
                            + removed.tailText(3) + ". Its state volume stays on this host — "
                            + "`docker buildx rm " + stale + "` by hand is the whole fix");
                }
            }
            // DANGLING IS THE WHOLE PERMISSION. A volume some container still holds is one this
            // run does not understand, whoever named it — the seed's own containers are gone by
            // now, so anything of ours that is still attached is attached to something else.
            List<String> dangling = boot.docker.danglingVolumes();
            for (String volume : SEED_ONLY_VOLUMES) {
                if (!dangling.contains(volume)) {
                    ctx.log("  " + volume + " is in use or already gone — left alone");
                    continue;
                }
                ProcessResult gone = boot.docker.removeVolume(volume, ctx::log);
                if (gone.ok()) {
                    reclaimed.add(volume);
                } else {
                    ctx.warn("could not remove " + volume + ": " + gone.tailText(3));
                }
            }
            ctx.note(reclaimed.isEmpty() ? "nothing to reclaim"
                    : "removed " + String.join(", ", reclaimed));
        });
    }
}

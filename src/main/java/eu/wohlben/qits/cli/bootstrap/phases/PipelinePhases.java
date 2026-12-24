package eu.wohlben.qits.cli.bootstrap.phases;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.cli.bootstrap.api.BootstrapPublishCredential;
import eu.wohlben.qits.cli.bootstrap.api.EdgeAddresses;
import eu.wohlben.qits.cli.bootstrap.api.HetznerZone;
import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.api.HttpProbe;
import eu.wohlben.qits.cli.bootstrap.api.PlatformTrust;
import eu.wohlben.qits.cli.bootstrap.api.Json;
import eu.wohlben.qits.cli.bootstrap.api.ReleaseApi;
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
import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.Pin;
import eu.wohlben.qits.cli.bootstrap.platform.BootOrder;
import eu.wohlben.qits.cli.bootstrap.platform.CutoverRules;
import eu.wohlben.qits.cli.bootstrap.platform.Estate;
import eu.wohlben.qits.cli.bootstrap.platform.GoSeed;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
     * <p>
     * <b>A rerun over a deployed idp starts nothing</b> (qits-4839): the seed one would hold the
     * same alias and write the same database beside it.
     */
    public Phase seedIdp() {
        return new Phase("seed-idp", "bring the idp up alone", ctx -> {
            boot.docker.ensureNetwork(Boot.NETWORK, ctx::log);
            String alias = PlatformModel.wireAlias("idp", boot.config.envName());
            if (seedPlan(boot.docker.runningNames(), boot.docker.serviceNames(),
                    boot.config.envName()).managed().contains(alias)) {
                ctx.log("  " + alias + " is deployer-managed — no seed idp beside it");
                boot.awaitHealth(ctx, "the idp", boot.idp::health);
                ctx.note(alias + " is the deployer's");
                return;
            }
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
            // The same hand-off for postgres: seed-postgres started it by hand, and the stack has
            // to own the server it is about to declare or two of them write one cluster. The
            // recreate keeps the data — the volume is the cluster — and it is env-safe, because
            // POSTGRES_PASSWORD applies at initdb only and this cluster is already initialised.
            //
            // Asking for the ALIAS is what makes this leave a deployed postgres alone: the deployer
            // names its own containers qits-pd-…, and a stack names its own <stack>_<service>.<n>.…
            // — so a container answering to the bare alias was started by hand and by this run.
            String postgres = PlatformModel.wireAlias(PlatformModel.PRIVATE_POSTGRES,
                    boot.config.envName());
            if (boot.docker.allNames().contains(postgres)) {
                ctx.log("  handing the seed " + postgres
                        + " over to the stack, from the same volume");
                boot.docker.removeContainer(postgres, ctx::log);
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
            // THE DEPLOYER UPDATES ITSELF IN PLACE, so its release runs under the seed's own service
            // name and no bare alias tells it apart (qits-4839). The label it writes on every
            // service it deploys does; the stack file would roll the seed image back over it.
            List<String> released = boot.docker.serviceNames("label=" + DEPLOYMENT_LABEL);
            List<String> deploy = new ArrayList<>(plan.deploy());
            if (deploy.removeIf(alias ->
                    released.contains(Docker.stackService(Docker.STACK, alias)))) {
                ctx.log("  a release runs under its seed service's name — the stack leaves it alone");
            }
            if (deploy.isEmpty()) {
                ctx.log("  the whole seed is deployer-managed — nothing to deploy");
                ctx.note("nothing to start");
                return;
            }
            Boot.must(boot.docker.stackDeploy(stackFile(ctx, deploy), Docker.STACK,
                    Duration.ofMinutes(30), ctx::log), "docker stack deploy failed");
            ctx.note(String.join(" ", deploy));
        });
    }

    /** On every service the deployer created or updated, and on no service of the seed stack. */
    static final String DEPLOYMENT_LABEL = "qits.platform.deployments.deployment";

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
            // BEFORE git-repos, which is two phases away and PUTs a repository per platform
            // repository against it. Its readiness includes the database it refuses to boot
            // without, which is exactly what those calls need.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.GITHOST, env)
                            + " (the git host, on qits-net)",
                    boot.githost::health);
            // THE PROJECTS, waited for beside the git host. Its readiness is its two databases,
            // which is what qits-project needs to find or create the qits project — the project
            // every (storage id, name) pair is then registered under at the git host's registry.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.PROJECTS, env)
                            + " (the projects, on qits-net)",
                    boot.projects::health);
            // No qits-ci: it is retired (qits-3382) and no part of the seed (qits-4058).
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.DEPLOYMENTS, env) + " (on qits-net)",
                    boot.pd::health);
            // THE BUS, and it is waited for here rather than trusted to arrive: every green build
            // of this run travels outbox -> this service -> the deployer's subscriber, and
            // the first push is two phases away. Its fixed alias is available before the edge has
            // projected any deployment endpoint.
            //
            // No auth-plane probe below for it: it enforces no machine gate, so there is no tenant
            // to warm.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.EVENTS, env) + " (the bus, on qits-net)",
                    () -> boot.http.get(boot.config.eventsUrl() + "/q/health/ready", Map.of()));
            // THE TARGETS' OWNER, in the seed since qits-1547: the localhost target registers with
            // it before the first release request, and its readiness includes the two databases it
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
            // header answers 400, `{}` with one answers 401. qits-ci had the same probe until it
            // left the seed (qits-4058).
            // THE DOOR THIS RUN ACTUALLY USES, and that is why it is the probe: /events/
            // build-succeeded is gone from the deployer and answers 404, which reads as "not warm"
            // and would spin here for the phase's whole timeout.
            boot.awaitHealth(ctx, PlatformModel.wireAlias(PlatformModel.DEPLOYMENTS, env)
                            + " auth plane (junk bearer -> 401)",
                    () -> warmWhenGuardRefused(boot.http.postJson(
                            boot.config.platformDeploymentsUrl() + "/api/events/software-released",
                            "{}", PROBE_BEARER)));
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
     * the idp. A lost token is replaced by hand, with the closing report's command.
     * <p>
     * <b>Here because this is the first point the idp answers</b>, and a row it writes outlives
     * every redeploy after it — the store is postgres, not the container. It is dialled with the
     * BOOTSTRAP's static client: minting is a static client's right and a commissioned credential
     * may not make a person, and the bootstrap's is the one static pair this program holds. It was
     * the edge's until the seed clients moved to the idp — the edge's secret is the deployer
     * registry's now, and borrowing it here would mean reading a row back to make one call.
     * <p>
     * <b>A refusal warns and the boot goes on.</b> Nothing this platform runs waits on a person
     * registering, and the closing report says how to mint one by hand ({@link #mintLines}).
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
                        + ". Nobody can register the first account until one is minted; the "
                        + "closing report has the command.");
                return;
            }
            String token = Json.text(Json.parse(response.body()), "token");
            if (token.isBlank()) {
                ctx.warn("no register token: " + url + " answered " + response.status()
                        + " with no 'token' field. The closing report has the command to mint one.");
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
     * <b>The first login, step by step, in the closing report</b> (qits-4837).
     * <p>
     * <b>Why it goes through this host.</b> The idp is private, a private name answers only inside
     * the platform's network, and joining that network takes a token only an admin can mint. This
     * host has joined ({@code host-join}), and its resolver sends the platform's names into the
     * tunnel. So SSH's SOCKS proxy reaches every private host by its own name, over its own
     * certificate, which is what a passkey is bound to. Nothing is opened to anyone. One forwarded
     * port would not do: the login page and its passkey need the idp's own name.
     * <p>
     * <b>Why step 4 is a command and not a page</b> (qits-4841): the page that mints an onboarding
     * token is qits-landing-app's, and this boot does not deploy that app. The redeeming needs no
     * app: qits-onboarding serves it on the public host.
     * <p>
     * <b>The token is printed on the run that minted it and on no other.</b> A credential reprinted
     * by every boot is on every screen and in every run log. After that the state file holds it, and
     * a run with none says how to mint one, because its phase only warned.
     *
     * @param door the project's door, where the landing app would be
     * @param onboarding the public page that redeems an onboarding token
     * @param deviceToken the commands of {@link #deviceTokenLines}
     * @param mint the commands of {@link #mintLines}
     */
    static List<String> registerLines(String registerUrl, String door, String onboarding,
            String publicIp, String minted, boolean recorded, String stateFile,
            List<String> deviceToken, List<String> mint) {
        boolean fresh = minted != null && !minted.isBlank();
        List<String> lines = new ArrayList<>(List.of(
                "register:  THE FIRST LOGIN. The login page is private, so go through this server "
                        + "with SSH:",
                "           1. On your own computer, run this and leave it open:",
                "                ssh -N -D 1080 <user>@" + publicIp,
                "           2. Open a browser that sends everything through it, name lookups too:",
                "                google-chrome --user-data-dir=\"$HOME/qits-first-login\" \\",
                "                  --proxy-server=socks5://127.0.0.1:1080",
                "              In Firefox: Settings, Network Settings, Manual proxy, SOCKS Host "
                        + "127.0.0.1,",
                "              Port 1080, SOCKS v5, and tick \"Proxy DNS when using SOCKS v5\".",
                "           3. There, open " + registerUrl + " and register.",
                "              On a certificate warning, stop: the Let's Encrypt certificate is not "
                        + "there yet.",
                "              Registering then opens " + door + "/, where no app answers yet. "
                        + "That is expected."));
        if (fresh) {
            lines.addAll(List.of(
                    "              The ONE-TIME token makes one user, an admin:",
                    "                " + minted,
                    "              It is printed only here and kept in " + stateFile + "."));
        } else if (recorded) {
            lines.addAll(List.of(
                    "              The ONE-TIME token is IDP_REGISTER_TOKEN in " + stateFile + ".",
                    "              It is spent once an account exists."));
        } else {
            lines.add("              This run minted NO token. Mint one with the command below.");
        }
        lines.add("           4. On this server, mint a token for your computer or phone. First find "
                + "your user's id:");
        lines.addAll(deviceToken);
        lines.addAll(List.of(
                "           5. The answer's \"token\" works once, within 24 hours. Redeeming it joins "
                        + "the private network:",
                "              - On Linux with Docker, run this there and paste the token when it asks:",
                "                  curl -fsSL " + onboarding + " | sh",
                "                It installs the qits CLI and prints the sign-in command. A browser "
                        + "needs the proxy",
                "                configuration http://127.0.0.1:47813/proxy.pac.",
                "              - On any other computer or phone, install the WireGuard app, open the "
                        + "answer's",
                "                \"pageUrl\" there and import the config the page makes.",
                "              After that you need neither SSH nor its proxy. Once signed in, "
                        + "`qits onboarding tokens",
                "              mint` makes the next token.",
                "           Another register token, when this one is lost. Run on this server; each "
                        + "one makes an admin:"));
        lines.addAll(mint);
        return List.copyOf(lines);
    }

    /**
     * A credential for this workstation, to pull from the registry and read the git host with. It is
     * commissioned as the bootstrap's own client, the one client whose secret the state file holds:
     * those of the seed services are in qits-deployments' registry alone.
     */
    static List<String> registryLoginLines(String idpUrl, String registry, String envName,
            String stateFile) {
        List<String> lines = new ArrayList<>(List.of(
                "login:     a PULL needs a credential as much as a PUSH does, and the idp issues one "
                        + "per workstation.",
                "           Ask for yours on this server, as " + PlatformModel.bootstrapClientId(envName)
                        + ", the one client whose secret is in",
                "           " + stateFile + ":"));
        lines.addAll(clientCurl(envName, stateFile, "-H 'Content-Type: application/json' \\",
                "-d '{\"contextKind\":\"workstation\",\"contextId\":\"<hostname>\"}' \\",
                idpUrl + "/api/clients"));
        lines.addAll(List.of(
                "           The answer's clientId and secret are the credential. It pulls; only a "
                        + "release publishes.",
                "           docker asks for the secret:",
                "             docker login " + registry + " -u <clientId>",
                "           Hand it back when the workstation is done with it: DELETE "
                        + "/idp/api/clients/<clientId>."));
        return List.copyOf(lines);
    }

    /** The mint {@link #registerToken} makes, for a person on this host. */
    static List<String> mintLines(String idpUrl, String envName, String stateFile) {
        return clientCurl(envName, stateFile, "-X POST " + idpUrl + "/api/register-tokens");
    }

    /**
     * The mint of a DEVICE onboarding token at qits-onboarding. A service client has to name the
     * user the token is for by the idp's id, which no page shows, so the first command lists the
     * users.
     */
    static List<String> deviceTokenLines(String idpUrl, String onboardingUrl, String envName,
            String stateFile) {
        List<String> lines = new ArrayList<>(clientCurl(envName, stateFile,
                idpUrl + "/api/user-subjects"));
        lines.add("              Then, with that \"subject\" in place of <subject>:");
        lines.addAll(clientCurl(envName, stateFile, "-H 'Content-Type: application/json' \\",
                "-d '{\"kind\":\"DEVICE\",\"label\":\"first\",\"ownerUserId\":\"<subject>\"}' \\",
                onboardingUrl + "/api/tokens"));
        return lines;
    }

    /**
     * One curl on the private network as the bootstrap's own client, whose secret goes from the
     * state file to curl's standard input, so no command line shows it.
     */
    private static List<String> clientCurl(String envName, String stateFile, String... arguments) {
        String client = PlatformModel.bootstrapClientId(envName);
        List<String> lines = new ArrayList<>(List.of(
                "             sed -n 's/^IDP_SECRET_" + PlatformModel.clientKey(client)
                        + "=\\(.*\\)$/user = \"" + client + ":\\1\"/p' \\",
                "               " + stateFile + " \\",
                "               | docker run -i --rm --network " + Boot.PRIVATE_NETWORK
                        + " curlimages/curl -sS -K - \\"));
        for (String argument : arguments) {
            lines.add("                 " + argument);
        }
        return lines;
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
     * construction: qits-certificates derives {@code *.<project>.<domain>} and
     * {@code *.<env>.<project>.<domain>} from qits-projects' ProjectCreated events. <b>A project
     * created after this boot needs nothing done to it.</b> The projects are counted against the
     * certificate's name budget rather than listed, because every one is covered.
     */
    private static List<String> projectLines(List<String> projectSlugs, List<String> extraSans) {
        List<String> lines = new ArrayList<>();
        lines.add("projects:  qits-certificates derives *.<project>.<domain> and "
                + "*.<env>.<project>.<domain> as certificate");
        lines.add("           names from qits-projects' own ProjectCreated events, so every "
                + "project's hosts are");
        lines.add("           covered by construction. A PROJECT CREATED LATER IS COVERED TOO: its "
                + "creation event");
        lines.add("           triggers the next order — no rerun of this boot, no restart.");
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
            // E is this platform's environment count, which is one. The P*E term is an upper bound:
            // a project that supports no environments pays none of it, and which projects do is a
            // live read this report does not make.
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

    /**
     * The step images, release-tools and the target's runner image, in the order they are asked
     * for and pushed.
     */
    static List<StoreImage> storeImages(String runnerVersion) {
        return storeImages(runnerVersion, List.of());
    }

    /**
     * The same, then the workspace-side images phase 1 built (qits-889) — the bases, the
     * workspace images, the projects daemons and the agents, at their pinned versions.
     */
    static List<StoreImage> storeImages(String runnerVersion, List<StoreImage> workspace) {
        List<StoreImage> images = new ArrayList<>();
        for (String name : SeedPhases.STEP_IMAGES) {
            images.add(new StoreImage("qits/build-images/" + name, "latest"));
        }
        // Every qits-release step runs in it (qits-4061).
        images.add(new StoreImage(SeedPhases.RELEASE_TOOLS_IMAGE, "latest"));
        images.add(new StoreImage(SeedPhases.SYSTEM_RUNNER_IMAGE, runnerVersion));
        images.addAll(workspace);
        return images;
    }

    /**
     * <b>THE STEP IMAGES AND THE RUNNER IMAGE, PUSHED INTO THE STORE — because a run is refused
     * until the store answers for them.</b>
     * <p>
     * A bootstrap builds {@code qits/build-images/*:latest} on the host daemon and tags them under
     * the registry host, which used to be enough: a step's {@code docker run} found the image
     * locally and pulled nothing. qits-release pins the image of each step by its digest in the
     * store, so a store that has never seen the tag is a step that never starts. So the images go
     * into the store here, before the first request is opened. The ones a qits-release step really
     * runs in are {@code qits/build-images/release-tools:latest} and, below it,
     * {@code ci-slot:latest} (qits-4061); the others ride along for the recipes that name them.
     * <p>
     * <b>The target's runner image rides with them for a different reason</b>: nothing pins it,
     * but a runner told to upgrade pulls {@code <registry>/<runner image>:<version>}, and
     * the version this boot built is the one a store of a fresh platform would otherwise not hold.
     * <p>
     * <b>So do the workspace-side images phase 1 built (qits-889, qits-4214)</b>, and they are
     * addressed the runner's way — {@code qits/<image>:<release version>}: {@code qits/workspace}
     * at the versions qits-workspaces, qits-projects and qits-system pin, which a target on another
     * host pulls; and what they are built on, {@code qits/workspace-base},
     * {@code qits/build-images/node-browser-base} and the CLI's
     * {@code qits/qits-platform-access-mcp-service}, which phase 4's release builds of those images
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
            SeedPhases seed = new SeedPhases(boot);
            List<StoreImage> images = storeImages(SeedPhases.systemRunnerVersion(boot),
                    seed.workspaceStoreImages());
            // The platform works without it, so a warning: the release that pulls it fails.
            seed.unprovidedImages().forEach(image -> ctx.warn(image + " is an image this boot does "
                    + "not put into the store"));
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
     * it.</b> The train's release request of each of these repositories publishes and deploys a
     * NEW version (qits-4061). See {@link #release}.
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

    /**
     * THE LAST PUBLISH OF THE BOOT: the qits binaries into the store's daemon area. Like
     * store-seed and the image pushes above it, it meets the stack's store, gated where the machine
     * gate is on. It presents the publishing credential store-seed commissioned — the same
     * commission, minted afresh — and the phase below hands that credential back. It published the
     * qits-ci-daemon binary too until qits-ci left the seed (qits-4058).
     */
    public Phase daemonPublish() {
        return new Phase("daemon-publish", "publish the qits binaries to the registry", ctx -> {
            int cli = publishCliBinaries(ctx);
            if (cli == 0) {
                ctx.skip("every qits binary is already published");
            }
            ctx.note(cli + " qits binaries");
        });
    }

    /**
     * THE qits BINARIES phase 1 built for the workspace bases (qits-889), at
     * {@code artifacts/daemons/qits-platform-access-cli/<version>}. A workstation installs from
     * there, and the release build of a base with the old pom pin downloads its own. HEAD before
     * PUT; a version the store holds is left alone.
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
     * ({@code POST /githost/api/projects/<project slug>/repositories/adopt}), before the next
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
     * Asking the git host's registry first — by the project's slug and the repository's name —
     * costs nothing when the answer is yes, and the row it answers names the storage id this run
     * then uses. Only the git host's own "no such repository" counts as no
     * ({@link #registeredStorageId}): anything else stops the phase, and a rerun goes on from
     * there. A repository that is neither registered nor creatable fails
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
            if (boot.state.projectId == null || boot.state.projectId.isBlank()) {
                throw new IllegalStateException("the " + PlatformModel.PROJECT + " project has no "
                        + "id on this run — qits-project is the phase that reads it, and nothing "
                        + "can be deployed without one");
            }
            String projectSlug = boot.projectSlug();
            BootstrapState recorded = new BootstrapState(
                    boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
            recorded.read();
            int created = 0;
            int adopted = 0;
            for (String name : boot.estate().repos()) {
                String repo = PlatformModel.repo(name);
                String known = boot.state.repositoryIds.get(repo);
                String resolved = registeredStorageId(
                        boot.githost.repositoryByName(projectSlug, repo), projectSlug, repo)
                        .orElse(null);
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
                            + "its storage client now, and the git host's registry holds no "
                            + "repository named " + repo + " under project " + projectSlug
                            + ". Add it through the platform, or unwrap and bootstrap again.");
                }
                if (response.status() != 200 && response.status() != 201) {
                    throw new IllegalStateException("create of " + repo + " answered "
                            + response.describe());
                }
                created += response.status() == 201 ? 1 : 0;
                register(ctx, projectSlug, repo, id);
                ctx.log("  " + repo + " -> /git/" + id
                        + (response.status() == 201 ? "  (created)" : "") + ", registered");
            }
            boot.state.repositoriesRegistered = true;
            ctx.log("  every push from here on is " + boot.config.gitHostUrl() + "/" + projectSlug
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
     * train is that the name RESOLVES to the bare it just made, so that is what is asked. A name that
     * resolves to another bare is a failure too: the recorded id would be one nothing uses. The adopt route is idempotent on the storage id, so a rerun costs one request.
     * <p>
     * <b>This run states no archetype (owner ruling 2026-11-03).</b> A repository's kind is never
     * derived from its name's role suffix or its directory again, and this was the last place that
     * derivation ran. The registry stores null for an adopted row with no archetype stated, and
     * it is filled in later, during the wrapper reconcile, from the repository's own
     * {@code .config/qits/repository.yml} — the repository's own word on what it is, not this run's
     * guess from where the wrapper happens to put it.
     */
    private void register(PhaseContext ctx, String projectSlug, String repo, String id) {
        ctx.status("registering " + repo + " (/git/" + id + ") at the git host");
        Http.Response answer = boot.githost.adoptRepository(projectSlug, id, repo);
        if (answer.ok()) {
            return;
        }
        String refused = "registering " + repo + " (/git/" + id + ") at the git host under project "
                + projectSlug + " answered " + answer.describe() + ". ";
        String held;
        try {
            held = registeredStorageId(boot.githost.repositoryByName(projectSlug, repo),
                    projectSlug, repo).orElse(null);
        } catch (IllegalStateException unreadable) {
            throw new IllegalStateException(refused + unreadable.getMessage(), unreadable);
        }
        if (held == null) {
            throw new IllegalStateException(refused + "Without it /git/" + projectSlug + "/" + repo
                    + " resolves nowhere, and every push this run has left to make is to that "
                    + "address.");
        }
        if (!held.equals(id)) {
            throw new IllegalStateException(refused + "The name belongs to /git/" + held
                    + " there. Run the bootstrap again: it takes that repository over.");
        }
    }

    /**
     * <b>The storage id of the repository {@code projectSlug} and {@code repo} name at the git
     * host, or empty when it holds none.</b> Read from its by-name answer, before this run decides
     * to create a repository and after a refused registration.
     * <p>
     * <b>Only a 404 with the git host's {@code no-such-repository} is a no.</b> A git host that does
     * not answer, a 404 of anything else and a row that does not name itself and this project stop
     * the run: read as a no, each would make the repository a second time.
     * <p>
     * <b>The row's {@code id} is read although its name stands beside it</b>: the deployer's manual
     * door ({@code softwareReleased}) requires it, and qits-release looks a deployment up by it, so
     * a name in its place would hide the deployment. The row's name is not compared with
     * {@code repo}: a repository may answer to more names than the one it is shown by.
     *
     * @throws IllegalStateException when the answer settles nothing
     */
    static Optional<String> registeredStorageId(Http.Response answer, String projectSlug,
            String repo) {
        JsonNode body = Json.parse(answer.body());
        if (answer.status() == 404 && "no-such-repository".equals(Json.text(body, "error"))) {
            return Optional.empty();
        }
        String asked = "whether the project " + projectSlug + " has a repository " + repo;
        if (!answer.ok()) {
            throw new IllegalStateException("The git host did not say " + asked + ": "
                    + answer.describe() + ". Run the bootstrap again once it answers.");
        }
        JsonNode row = body.path("repository");
        String id = Json.text(row, "id");
        if (id.isBlank() || Json.text(row, "name").isBlank()
                || !projectSlug.equals(Json.text(row, "projectSlug"))) {
            throw new IllegalStateException("The git host was asked " + asked + ", and its answer "
                    + "does not name one of that project: " + answer.describe());
        }
        return Optional.of(id);
    }

    // --- the train: one qits-release request per repository (qits-4061) --------------------------

    /** The file the bootstrap commit adds at a repository's root. */
    static final String BOOTSTRAP_FILE = "BOOTSTRAP.md";

    /** The states a request does not leave without a person (or a later push). */
    static final Set<String> STOP_STATES = Set.of("REJECTED", "CONFLICTED", "SOURCE_MISSING",
            "WITHDRAWN", "OBSOLETE", "FAILED");

    /** The ecosystems whose releases qits-maintenance tracks for a consumer's bump. */
    static final Set<Ecosystem> BUMPED = Set.of(Ecosystem.MAVEN, Ecosystem.NPM, Ecosystem.DOCKER,
            Ecosystem.GO);

    /** How long an open waits for the git host to give a repository its short slug. */
    static final Duration SHORT_SLUG_WAIT = Duration.ofMinutes(10);

    /** Each coordinate a request of this train released, at the version it released. */
    private final Map<Coordinate, String> released = new LinkedHashMap<>();

    /** The branch a train request releases, named after main's commit so a rerun finds it. */
    static String bootstrapBranch(String mainSha) {
        return "bootstrap/" + mainSha;
    }

    /** What {@link #BOOTSTRAP_FILE} says. */
    static String bootstrapNote(String mainSha) {
        return "The bootstrap released this repository's main (" + mainSha
                + ") through qits-release.\n";
    }

    /** The message of the bootstrap commit. */
    static String bootstrapMessage(String mainSha) {
        return "The bootstrap releases main at " + mainSha + "\n";
    }

    /**
     * <b>ONE REPOSITORY RELEASED THROUGH qits-release</b> (qits-4061), the way every other
     * release on the platform is made: a release request for a branch, built, tagged, deployed when
     * the repository deploys, and merged to main.
     * <ol>
     *   <li>main is pushed;
     *   <li>a branch {@code bootstrap/<main sha>} is pushed. It holds one commit on main that adds
     *       {@link #BOOTSTRAP_FILE} and nothing else, so the request has a change to release. The
     *       commit is the same on every run ({@link eu.wohlben.qits.cli.bootstrap.platform.Git#commitAddingFile});
     *   <li>for a consumer, the phase waits until qits-maintenance knows what its producers
     *       released earlier in this train ({@link #awaitMaintenance});
     *   <li>the request is opened for that branch, and the phase waits for {@code FINALIZED}.
     * </ol>
     * A request that needs a person stops the boot with the request's own words and with the commands
     * to look into it ({@link #requestHelp}). A rerun finds its request again: a {@code FINALIZED}
     * one is passed by, one that is released and not finished is taken up, and an open one is
     * joined. One that had already failed is rerun once ({@link #rerunFailed}).
     */
    public Phase release(String name) {
        return releaseRequest("release-", name, null);
    }

    /**
     * {@link #release} for a deployable: the same request, which also deploys it.
     *
     * @param application what its {@code deployments.yml} declares — {@link Estate#application}
     */
    public Phase deploy(String name, String application) {
        return releaseRequest("deploy-", name, application);
    }

    /** @param application what the release deploys, or null for a repository that deploys nothing */
    private Phase releaseRequest(String idPrefix, String name, String application) {
        String repo = PlatformModel.repo(name);
        boolean deploys = application != null;
        return new Phase(idPrefix + name, repo + ": release request through qits-release"
                + (deploys ? ", deployed when FINALIZED" : ""), ctx -> {
            Path src = boot.state.repoDir(name);
            String repoId = boot.storageId(name);
            String mainSha = boot.git.commitOf(src, "main");
            if (mainSha.isBlank()) {
                throw new IllegalStateException(repo + " has no main branch to release");
            }
            String branch = bootstrapBranch(mainSha);
            // A rerun: the request of this branch may be released already. Asked before any push,
            // because qits-release merged it into main and this checkout's main is now behind.
            Optional<JsonNode> released = releasedRequest(repoId, branch);
            if (released.isPresent() && "FINALIZED".equals(Json.text(released.get(), "state"))) {
                String version = Json.text(released.get(), "version");
                recordRelease(name, version);
                ctx.skip(repo + " " + version + " is released from " + branch + " ("
                        + Json.text(released.get(), "qualifiedId") + ")");
            }
            JsonNode request;
            boolean found;
            if (released.isPresent()) {
                // Tagged already, and not opened again: qits-release puts nothing new into a tagged
                // request, so it would open a second one and give this one up.
                request = released.get();
                found = true;
            } else {
                pushMain(ctx, name, src);
                String commit = boot.git.commitAddingFile(src, mainSha, BOOTSTRAP_FILE,
                        bootstrapNote(mainSha), bootstrapMessage(mainSha));
                boot.push(ctx, repo + " " + branch, src, boot.gitUrl(name),
                        List.of("qits.token=" + boot.config.pushToken()),
                        commit + ":refs/heads/" + branch);
                ctx.log("  " + branch + " pushed: " + SeedPhases.shortSha(commit) + " adds "
                        + BOOTSTRAP_FILE);
                awaitMaintenance(ctx, name);
                JsonNode opened = openRequest(ctx, repo, repoId, branch);
                request = opened.path("request");
                found = "PRESENT".equals(Json.text(opened.path("placement"), "outcome"));
            }
            String requestId = Json.text(request, "id");
            ctx.log("  " + Json.text(request, "qualifiedId") + " carries " + branch);
            // Read before the wait: only a failure an earlier run left behind is rerun. One that
            // happens from here on stops the run.
            String rerunOf = found ? rerunFailed(ctx, name, repoId, request, application) : null;
            DeployLogStream pdLog = deploys
                    ? new DeployLogStream(boot.docker, ctx, application,
                            PlatformModel.wireAlias(PlatformModel.DEPLOYMENTS, boot.config.envName()),
                            PlatformModel.pdNamePrefix(PlatformModel.DEPLOYMENTS, boot.config.envName()))
                    : null;
            String version;
            RequestProgress progress = new RequestProgress(boot.config.releaseTimeout());
            try {
                version = Waiter.await(ctx, Json.text(request, "qualifiedId") + " of " + repo
                                + " to be FINALIZED", RELEASE_END,
                        boot.config.pollInterval(), () -> {
                    if (pdLog != null) {
                        pdLog.follow();
                    }
                    Http.Response answer = boot.release.request(repoId, requestId);
                    long now = System.currentTimeMillis();
                    if (!answer.ok()) {
                        String seen = "qits-release answered " + answer.describe();
                        progress.check(seen, now);
                        return Waiter.Poll.pending(seen);
                    }
                    // The answer is {"request": {...}, "checkout": {...}}.
                    JsonNode read = Json.parse(answer.body()).path("request");
                    RequestVerdict verdict = requestVerdict(read);
                    // The rerun is accepted at once and the old failure stands until qits-release
                    // begins it.
                    boolean old = failure(read).equals(rerunOf);
                    if (verdict.stop() != null && !old) {
                        throw new IllegalStateException(repo + ": " + verdict.stop()
                                + requestHelp(read, repoId));
                    }
                    if (verdict.version() != null) {
                        return Waiter.Poll.done(verdict.version(), "FINALIZED");
                    }
                    String waiting = old ? Json.text(read, "qualifiedId") + " "
                            + Json.text(read, "state") + " — its rerun has not begun yet"
                            : verdict.waiting();
                    progress.read(read, now);
                    progress.check(waiting, now);
                    return Waiter.Poll.pending(waiting);
                });
            } catch (TimeoutException e) {
                throw new IllegalStateException(repo + "'s release request was not FINALIZED. "
                        + e.getMessage() + ". Rerun to wait again: the request is found by its "
                        + "branch." + requestHelp(request, repoId), e);
            }
            recordRelease(name, version);
            if (pdLog != null) {
                // The release's own image runs now, so there is no seed left to hand over again.
                BootstrapState recorded = new BootstrapState(
                        boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
                recorded.read();
                if (recorded.seedDeployed(application).isPresent()) {
                    recorded.putSeedDeployed(application, "");
                    recorded.write();
                }
            }
            ctx.log("  " + repo + " " + version + " FINALIZED");
            ctx.note(version);
        });
    }

    /** The end of the wait for one release request, however much it still moves. */
    static final Duration RELEASE_END = Duration.ofHours(12);

    /** The longest qits-release lets one step run: 7200 s and a minute's grace, and some room. */
    static final Duration STEP_LIMIT = Duration.ofMinutes(125);

    /**
     * <b>Whether a release request still moves</b> (qits-4838). On a cold platform one request may
     * build several images, each with a limit of its own at qits-release, so the time of the whole
     * says nothing. What counts is the time since something last changed: its state, its release
     * stage, or the step it is at. A step that runs is left to qits-release, which ends it.
     * <p>
     * A release that qits-release tries again by itself goes round between its states, twice a
     * minute and without an end. So all of that is one standing still (qits-4849).
     */
    static final class RequestProgress {
        private final Duration timeout;
        private boolean repeating;
        private String seen;
        private long since;
        private Duration limit;

        /** @param timeout how long a request may stand still while no step of it runs */
        RequestProgress(Duration timeout) {
            this.timeout = timeout;
            this.limit = timeout;
        }

        void read(JsonNode request, long now) {
            JsonNode release = request.path("release");
            JsonNode placement = request.path("placement");
            // Not the queue's reason or the detail: their words change while nothing moves.
            String at = String.join("|", Json.text(request, "state"), Json.text(release, "stage"),
                    Json.text(release, "publishState"), Json.text(release, "deployState"),
                    Json.text(request.path("buildVerdict"), "state"),
                    placement.path("stepRunId").asText(), Json.text(placement, "phase"),
                    Json.text(placement, "step"), Json.text(placement, "since"));
            // READY is where the next try begins.
            repeating = repeatsItself(request)
                    || repeating && "READY".equals(Json.text(request, "state"));
            if (repeating) {
                at = "repeating";
            }
            boolean running = !Json.text(placement, "step").isBlank()
                    && Json.text(placement, "wait").isBlank();
            limit = running && STEP_LIMIT.compareTo(timeout) > 0 ? STEP_LIMIT : timeout;
            if (!at.equals(seen)) {
                seen = at;
                since = now;
            }
        }

        /** @throws TimeoutException when nothing changed for longer than the limit */
        void check(String waiting, long now) throws TimeoutException {
            if (since == 0) {
                since = now;
            }
            if (now - since > limit.toMillis()) {
                throw new TimeoutException("Nothing changed for " + limit.toSeconds() + "s"
                        + (limit == timeout ? " (QITS_RELEASE_TIMEOUT)" : ", longer than "
                                + "qits-release lets a step run") + " — last seen: " + waiting);
            }
        }
    }

    /** Whether {@code live} is a release version newer than {@code seed}. */
    static boolean newerRelease(String live, String seed) {
        return live != null && BootOrder.RELEASE_VERSION.matcher(live).matches()
                && compareRelease(live, seed) > 0;
    }

    /** The request that released {@code branch}, if there is one: {@link #releasedIn}. */
    private Optional<JsonNode> releasedRequest(String repoId, String branch) {
        Http.Response answer = boot.release.requests(repoId);
        if (!answer.ok()) {
            throw new IllegalStateException("qits-release did not list the requests of " + repoId
                    + ": " + answer.describe());
        }
        return releasedIn(Json.parse(answer.body()).path("requests"), branch);
    }

    /**
     * The request among these that released {@code branch}: the FINALIZED one, or else one that has
     * its version and is not finished, which is RELEASED, or FAILED at its publish or its deploy.
     */
    static Optional<JsonNode> releasedIn(JsonNode requests, String branch) {
        JsonNode unfinished = null;
        for (JsonNode request : requests) {
            if (!carries(request, branch)) {
                continue;
            }
            String state = Json.text(request, "state");
            if ("FINALIZED".equals(state)) {
                return Optional.of(request);
            }
            if (unfinished == null && !Json.text(request, "version").isBlank()
                    && ("RELEASED".equals(state) || "FAILED".equals(state))) {
                unfinished = request;
            }
        }
        return Optional.ofNullable(unfinished);
    }

    /** Whether one of the request's sources is {@code branch}. */
    static boolean carries(JsonNode request, String branch) {
        for (JsonNode source : request.path("sources")) {
            if (branch.equals(Json.text(source, "name"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Opens the request, or finds the open one that already carries the branch (placement
     * {@code PRESENT}), and returns the whole answer: the request and its placement. A
     * 409 {@code NO_SHORT_SLUG} is a git host that has not named the repository yet: asked again, for
     * {@link #SHORT_SLUG_WAIT}.
     */
    private JsonNode openRequest(PhaseContext ctx, String repo, String repoId, String branch)
            throws Exception {
        try {
            return Waiter.await(ctx, "qits-release to open a request for " + repo,
                    SHORT_SLUG_WAIT, boot.config.pollInterval(), () -> {
                Http.Response answer = boot.release.open(repoId, branch);
                if (answer.status() == 409
                        && "NO_SHORT_SLUG".equals(Json.text(Json.parse(answer.body()), "code"))) {
                    return Waiter.Poll.pending(repo + " has no short slug yet");
                }
                if (!answer.ok()) {
                    throw new IllegalStateException("qits-release refused a request for " + repo
                            + " " + branch + ": " + answer.describe());
                }
                JsonNode body = Json.parse(answer.body());
                ctx.log("  " + Json.text(body.path("placement"), "outcome") + ": "
                        + Json.text(body.path("placement"), "detail"));
                return Waiter.Poll.done(body, "opened");
            });
        } catch (TimeoutException e) {
            throw new IllegalStateException(repo + " got no short slug from the git host in "
                    + SHORT_SLUG_WAIT.toMinutes() + " minutes, so qits-release cannot name its "
                    + "request. " + e.getMessage(), e);
        }
    }

    /**
     * What one read of a request says.
     *
     * @param version the released version once FINALIZED, else null
     * @param stop    the request's own words when it waits for a person, else null
     * @param waiting what it is doing, while it moves on by itself
     */
    record RequestVerdict(String version, String stop, String waiting) {
    }

    /**
     * <b>Done, stop or wait — the whole reading of one request</b>, pure so each case is provable.
     * FINALIZED is done: tagged, deployed when the repository deploys, and merged. A request in a
     * {@link #STOP_STATES stop state}, one whose deploy failed or is held, and one that waits for
     * an approval stop the boot with the request's own words.
     */
    static RequestVerdict requestVerdict(JsonNode request) {
        String state = Json.text(request, "state");
        String id = Json.text(request, "qualifiedId");
        if ("FINALIZED".equals(state)) {
            return new RequestVerdict(Json.text(request, "version"), null, null);
        }
        if (STOP_STATES.contains(state)) {
            if (repeatsItself(request)) {
                return new RequestVerdict(null, null, id + " is FAILED" + words(request)
                        + " — qits-release tries the release again by itself");
            }
            return new RequestVerdict(null, id + " is " + state + words(request) + "."
                    + ("FAILED".equals(state) ? " It is not retried by itself." : ""), null);
        }
        if ("RELEASED".equals(state) && request.path("retryable").asBoolean()) {
            return new RequestVerdict(null, id + " is RELEASED but its deploy failed"
                    + words(request) + ". It is not retried by itself.", null);
        }
        if (request.path("deployHold").asBoolean()) {
            return new RequestVerdict(null, id + "'s deploy is held by "
                    + Json.text(request, "deployHoldBy") + ": "
                    + Json.text(request, "deployHoldReason"), null);
        }
        String approval = Json.text(request, "approvalState");
        if (request.path("approvalRequired").asBoolean() && !"APPROVED".equals(approval)) {
            return new RequestVerdict(null, id + " waits for approval ("
                    + (approval.isBlank() ? "no decision" : approval) + "): "
                    + requirements(request) + ". A person approves it, then rerun", null);
        }
        String reason = Json.text(request.path("queue"), "reason");
        return new RequestVerdict(null, null, id + " " + state
                + (reason.isBlank() ? "" : " — " + reason));
    }

    /**
     * Whether qits-release repeats this failed release by itself: it does so until the release has
     * its version. {@code retryable} beside a version is a failed deploy, which nothing repeats.
     */
    static boolean repeatsItself(JsonNode request) {
        return "FAILED".equals(Json.text(request, "state"))
                && request.path("retryable").asBoolean()
                && Json.text(request, "version").isBlank();
    }

    /**
     * <b>The phase whose rerun takes a failed request further</b> (qits-4849), by qits-release's
     * names, or null when no rerun does. A REJECTED request is built again by QA, unless a person
     * declined it. A FAILED one goes on with PUBLISH, which also makes the version when there is
     * none yet, and one that is published with DEPLOY.
     */
    static ReleaseApi.Rerun rerunPhase(JsonNode request) {
        String state = Json.text(request, "state");
        if ("REJECTED".equals(state)) {
            return "DECLINED".equals(Json.text(request, "approvalState")) ? null
                    : ReleaseApi.Rerun.QA;
        }
        boolean failed = "FAILED".equals(state);
        if (!failed && !"RELEASED".equals(state) || repeatsItself(request)) {
            return null;
        }
        if (request.path("retryable").asBoolean()
                || "FAILED".equals(Json.text(request.path("release"), "deployState"))) {
            return request.path("deployHold").asBoolean() ? null
                    : ReleaseApi.Rerun.DEPLOY;
        }
        return failed ? ReleaseApi.Rerun.PUBLISH : null;
    }

    /** Which failure of a request this is: another one has another time or another step. */
    static String failure(JsonNode request) {
        JsonNode build = request.path("buildVerdict");
        return String.join("|", Json.text(request, "state"), Json.text(request, "updatedAt"),
                Json.text(build, "updatedAt"), build.path("stepRunId").asText());
    }

    /** How long a rerun that qits-release cannot take right now is asked for again. */
    static final Duration RERUN_WAIT = Duration.ofMinutes(2);

    /**
     * <b>The one rerun of a request that an earlier run left failed</b> (qits-4849). Opening it again
     * starts nothing: it answers "present" and the old state. A 409 did nothing and is asked again
     * for {@link #RERUN_WAIT}, because a release pass may hold the request for a moment.
     * <p>
     * A DEPLOY rerun only makes qits-release wait for a new verdict. The deployment itself is asked
     * for at the deployer's manual door, as a seed's is, and BEFORE the rerun: a run that stops
     * between the two then leaves a failed request that the next one takes up again.
     *
     * @return {@link #failure} of what was rerun, or null when there was nothing to rerun
     */
    private String rerunFailed(PhaseContext ctx, String name, String repoId, JsonNode request,
                               String application) throws Exception {
        ReleaseApi.Rerun phase = rerunPhase(request);
        if (phase == null) {
            return null;
        }
        String repo = PlatformModel.repo(name);
        String id = Json.text(request, "qualifiedId");
        String failed = failure(request);
        ctx.log("  " + id + " was " + Json.text(request, "state") + " before this run"
                + words(request) + " — its " + phase + " phase is rerun, once");
        if (phase == ReleaseApi.Rerun.DEPLOY && application != null) {
            String version = Json.text(request, "version");
            Http.Response handed = boot.pd.softwareReleased(repoId, boot.state.projectId, repo,
                    application, version);
            if (!handed.ok()) {
                throw new IllegalStateException("the deployer refused " + application + " "
                        + version + " at its manual door: " + handed.describe());
            }
        }
        String requestId = Json.text(request, "id");
        try {
            Waiter.await(ctx, "qits-release to rerun " + phase + " of " + id, RERUN_WAIT,
                    boot.config.pollInterval(), () -> {
                Http.Response answer = boot.release.rerun(repoId, requestId, phase);
                if (answer.ok()) {
                    return Waiter.Poll.done(Boolean.TRUE, "accepted");
                }
                if (answer.status() != 409) {
                    throw new IllegalStateException(repo + ": qits-release refused the " + phase
                            + " rerun of " + id + ": " + answer.describe()
                            + requestHelp(request, repoId));
                }
                Http.Response now = boot.release.request(repoId, requestId);
                if (now.ok() && !failure(Json.parse(now.body()).path("request")).equals(failed)) {
                    return Waiter.Poll.done(Boolean.TRUE, "it moved on by itself");
                }
                return Waiter.Poll.pending(answer.describe());
            });
        } catch (TimeoutException e) {
            throw new IllegalStateException(repo + ": qits-release did not take the " + phase
                    + " rerun of " + id + ". " + e.getMessage() + requestHelp(request, repoId), e);
        }
        return failed;
    }

    /** {@link #requestHelp(JsonNode, String, String, String)} for this installation. */
    private String requestHelp(JsonNode request, String repoId) {
        return requestHelp(request, boot.config.releaseUrl() + "/release/api/repositories/" + repoId
                + "/release-requests/" + Json.text(request, "id"), boot.config.envName(),
                boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME).toString());
    }

    /**
     * <b>What a person on this server can do about a request that stopped the boot</b> (qits-4849):
     * no web app is there yet, and no {@code qits} CLI is signed in. Each command presents the
     * bootstrap's own client ({@link #clientCurl}). It holds no role that approves or lifts a hold,
     * so for those this names who does.
     *
     * @param url the request at qits-release
     */
    static String requestHelp(JsonNode request, String url, String envName, String stateFile) {
        String id = Json.text(request, "qualifiedId");
        List<String> lines = new ArrayList<>(List.of("",
                "To look into it on this server, without the web app and the qits CLI:"));
        lines.add("  the request:");
        lines.addAll(clientCurl(envName, stateFile, url));
        String step = request.path("buildVerdict").path("stepRunId").asText("");
        if (step.isBlank() || "null".equals(step)) {
            step = "<id>";
            lines.add("  its steps, each with its id, its state and its detail:");
            lines.addAll(clientCurl(envName, stateFile, url + "/steps"));
        }
        lines.add("  the log of " + ("<id>".equals(step) ? "one of them" : "the failed step")
                + " (while \"truncated\" is true, more follows at ?after=<next>):");
        lines.addAll(clientCurl(envName, stateFile, url + "/steps/" + step + "/log \\",
                "| sed 's/\\\\n/\\n/g'"));
        ReleaseApi.Rerun phase = rerunPhase(request);
        String state = Json.text(request, "state");
        String approval = Json.text(request, "approvalState");
        if (phase != null) {
            lines.add("Correct the cause, then start the bootstrap again: it reruns the " + phase
                    + " phase of " + id + " once and waits for it.");
            if (phase != ReleaseApi.Rerun.DEPLOY) {
                lines.add("  To rerun it yourself first:");
                lines.addAll(clientCurl(envName, stateFile, "-X POST " + url + "/pipeline/" + phase
                        + "/rerun"));
            }
        } else if ("CONFLICTED".equals(state) || "SOURCE_MISSING".equals(state)
                || "DECLINED".equals(approval)) {
            lines.add("  To give the request up, so that the next start of the bootstrap opens a new "
                    + "one:");
            lines.addAll(clientCurl(envName, stateFile, "-X POST " + url + "/withdraw"));
        } else if (request.path("deployHold").asBoolean()) {
            lines.add("Only a person or an agent lifts the hold. Then start the bootstrap again.");
        } else if (request.path("approvalRequired").asBoolean() && !"APPROVED".equals(approval)) {
            lines.add("Only a signed-in person or an agent approves it. For the first login see "
                    + "README, \"The first login\"; its token is IDP_REGISTER_TOKEN in " + stateFile
                    + ".");
            lines.add("Then: qits release-request approve --project=" + PlatformModel.PROJECT
                    + " --request=" + id + ", and start the bootstrap again.");
        } else if (STOP_STATES.contains(state)) {
            lines.add("Start the bootstrap again: it opens a new request.");
        }
        return String.join("\n", lines);
    }

    /** The request's detail, as {@code ": <detail>"}, or nothing. */
    private static String words(JsonNode request) {
        String detail = Json.text(request, "detail");
        return detail.isBlank() ? "" : ": " + detail;
    }

    /** Each approval requirement not yet satisfied: its id, its reason and its detail. */
    static String requirements(JsonNode request) {
        List<String> open = new ArrayList<>();
        for (JsonNode requirement : request.path("approvalRequirements")) {
            if (requirement.path("satisfied").asBoolean()) {
                continue;
            }
            List<String> detail = new ArrayList<>();
            requirement.path("detail").forEach(line -> detail.add(line.asText()));
            open.add(Json.text(requirement, "id") + " (" + Json.text(requirement, "reason")
                    + (detail.isEmpty() ? "" : "; " + String.join("; ", detail)) + ")");
        }
        return open.isEmpty() ? "no requirement named" : String.join(", ", open);
    }

    /**
     * Records what a released repository publishes at {@code version}, for the consumers after it.
     * A {@code publish: if-changed} artifact is left out: a release that did not change it does not
     * publish it.
     */
    void recordRelease(String name, String version) {
        if (version == null || version.isBlank()) {
            return;
        }
        for (Coordinate coordinate : askable(boot.estate().publishes(name),
                boot.estate().publishedIfChanged(name))) {
            if (BUMPED.contains(coordinate.ecosystem())) {
                released.put(coordinate, version);
            }
        }
    }

    /** The packages a release version must hold: its declared ones less the conditional ones. */
    static Set<Coordinate> askable(Set<Coordinate> published, Set<Coordinate> ifChanged) {
        Set<Coordinate> askable = new LinkedHashSet<>(published);
        askable.removeAll(ifChanged);
        return askable;
    }

    /**
     * <b>What a consumer owes</b>: each of its pins at a release version whose producer released in
     * this train, with the version it released. A pin that is not at a release version (a snapshot,
     * an npm semver) is not bumped to one, so it owes nothing here.
     */
    static Map<Coordinate, String> owed(List<Pin> pins, Map<Coordinate, String> released) {
        Map<Coordinate, String> owed = new LinkedHashMap<>();
        for (Pin pin : pins) {
            String version = released.get(pin.coordinate());
            if (version != null && pin.version() != null
                    && BootOrder.RELEASE_VERSION.matcher(pin.version()).matches()) {
                owed.put(pin.coordinate(), version);
            }
        }
        return owed;
    }

    /**
     * <b>Waits until qits-maintenance knows every version the consumer owes</b> — before its
     * request opens, so the request's pre-run bump moves the pins to them (qits-4064).
     * <p>
     * The signal is {@code GET /maintenance/api/repositories/<name>}: each pin there carries
     * {@code latest}, the newest release qits-maintenance knows of what it names. Maintenance
     * moves {@code latest} only once the producer's release request is FINALIZED and its
     * {@code SoftwareRelease} has come in, and the bump it owes is computed from that same value.
     * So when every owed pin's {@code latest} has reached the version released here, the owed bump
     * is known. A 404 is a repository maintenance has not scanned yet; the main push above asks
     * for that scan.
     */
    private void awaitMaintenance(PhaseContext ctx, String name) throws Exception {
        Map<Coordinate, String> owed = owed(boot.estate().consumes(name), released);
        if (owed.isEmpty()) {
            return;
        }
        String repo = PlatformModel.repo(name);
        ctx.log("  " + repo + " owes " + describe(owed) + " — waiting for qits-maintenance");
        try {
            Waiter.await(ctx, "qits-maintenance to know what " + repo + " owes",
                    boot.config.maintenanceTimeout(), boot.config.pollInterval(), () -> {
                Http.Response answer = boot.maintenance.repository(repo);
                if (answer.status() == 404) {
                    return Waiter.Poll.pending(repo + " is not scanned yet");
                }
                if (!answer.ok()) {
                    return Waiter.Poll.pending("qits-maintenance answered " + answer.describe());
                }
                List<String> missing = maintenanceMissing(Json.parse(answer.body()), owed);
                return missing.isEmpty() ? Waiter.Poll.done(Boolean.TRUE, "known")
                        : Waiter.Poll.pending("not known yet: " + String.join(", ", missing));
            });
        } catch (TimeoutException e) {
            throw new IllegalStateException("qits-maintenance did not learn what " + repo
                    + " owes in " + boot.config.maintenanceTimeout().toSeconds()
                    + "s (QITS_MAINTENANCE_TIMEOUT), so its request would not carry the bump. "
                    + e.getMessage(), e);
        }
    }

    /** Each owed pin whose {@code latest} in the maintenance answer is below the released version. */
    static List<String> maintenanceMissing(JsonNode repository, Map<Coordinate, String> owed) {
        List<String> missing = new ArrayList<>();
        owed.forEach((coordinate, version) -> {
            String latest = latestOf(repository, coordinate);
            if (latest == null || compareRelease(latest, version) < 0) {
                missing.add(coordinate.name() + " " + version
                        + (latest == null ? "" : " (latest " + latest + ")"));
            }
        });
        return missing;
    }

    /**
     * The {@code latest} maintenance lists for one coordinate, as a calver, or null. A Go pin is
     * named by its module path there ({@code qits.<domain>/<repository>}) and versioned
     * {@code v0.YYYYMMDD.HHMMSS}; both are mapped to the names this program reads.
     */
    static String latestOf(JsonNode repository, Coordinate coordinate) {
        String ecosystem = coordinate.ecosystem().name().toLowerCase(java.util.Locale.ROOT);
        for (JsonNode pin : repository.path("pins")) {
            if (!ecosystem.equalsIgnoreCase(Json.text(pin, "ecosystem"))) {
                continue;
            }
            String name = Json.text(pin, "name");
            boolean go = coordinate.ecosystem() == Ecosystem.GO;
            if (go && name.contains("/")) {
                name = GoSeed.declaredName(name);
            }
            String latest = Json.text(pin, "latest");
            if (name.equals(coordinate.name()) && !latest.isBlank()) {
                return go ? GoSeed.releaseOrSelf(latest) : latest;
            }
        }
        return null;
    }

    /** Two release versions compared part by part as numbers; any other text as text. */
    static int compareRelease(String a, String b) {
        String[] left = a.split("\\.");
        String[] right = b.split("\\.");
        try {
            for (int i = 0; i < Math.max(left.length, right.length); i++) {
                long l = i < left.length ? Long.parseLong(left[i]) : 0;
                long r = i < right.length ? Long.parseLong(right[i]) : 0;
                if (l != r) {
                    return Long.compare(l, r);
                }
            }
            return 0;
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    }

    private static String describe(Map<Coordinate, String> owed) {
        return owed.entrySet().stream().map(e -> e.getKey().name() + " " + e.getValue())
                .collect(Collectors.joining(", "));
    }

    /**
     * main, pushed as itself. A git host whose main is AHEAD of this checkout refuses the push as
     * a non-fast-forward: a request of an earlier run merged its release into it. That main is
     * left as it is.
     */
    private void pushMain(PhaseContext ctx, String name, Path src) throws Exception {
        String repo = PlatformModel.repo(name);
        ctx.status("pushing " + repo + " to main");
        ProcessResult first = boot.git.push(src, boot.gitUrl(name),
                List.of("qits.token=" + boot.config.pushToken()), "main:refs/heads/main",
                boot.config.pushToken(), boot.githostToken(), ctx::log);
        if (behind(first)) {
            ctx.log("  " + repo + "'s main on the git host is ahead of this checkout — a release "
                    + "merged into it; left as it is");
            return;
        }
        if (!first.ok()) {
            boot.push(ctx, repo + " to main", src, boot.gitUrl(name),
                    List.of("qits.token=" + boot.config.pushToken()), "main:refs/heads/main");
        }
    }

    /** Whether a push was refused because the remote branch has commits this one lacks. */
    static boolean behind(ProcessResult push) {
        if (push.ok()) {
            return false;
        }
        return push.tail().stream().anyMatch(line -> line.contains("[rejected]")
                && (line.contains("fetch first") || line.contains("non-fast-forward")));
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
            // Made on the first run and kept: see BootstrapState.RELEASE_SEALING_KEY.
            BootstrapState recorded = new BootstrapState(
                    boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
            recorded.read();
            boolean sealingKeyKept = recorded.value(BootstrapState.RELEASE_SEALING_KEY).isPresent();
            String sealingKey = recorded.releaseSealingKey(new java.security.SecureRandom());
            ctx.log("  release sealing key: " + (sealingKeyKept ? "kept" : "made, and recorded in "
                    + BootstrapState.FILE_NAME));
            List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                    new DeploymentSettings.Inputs(env, domain, boot.config.port(),
                            mode != Acme.Mode.OFF, mode.word(), Acme.email(boot.config, domain),
                            boot.config.dnsHetznerToken().map(String::strip).orElse(""),
                            PublicIp.of(boot.config), ExtraSans.of(boot.config, domain),
                            boot.state.pgSuperuserPassword, boot.config.pushToken(), sealingKey,
                            boot.sourceNames()));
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
            holdBack(ctx, env, BUMPS);
            holdBack(ctx, env, CLEANUP);
            ctx.note(settings.size() + " settings");
        });
    }

    /** qits-maintenance's setting for the hours in which it opens no bump request by itself. */
    static final String BUMP_QUIET_HOURS = "QITS_MAINTENANCE_BUMP_DISPATCH_QUIET_HOURS";

    /** The whole day, in the two halves the setting can say. */
    static final String BUMPS_HELD = "00:00-12:00,12:00-00:00";

    /** No quiet hours: the deployer takes no empty value, and qits-maintenance trims this one. */
    static final String BUMPS_OPEN = " ";

    /**
     * <b>No clean-up of qits-orchestrator while the train runs</b> (qits-4849), neither the nightly
     * one nor the one after a deployment: this one switch is asked by both. The clean-up keeps what
     * qits-deployments, qits-maintenance, qits-projects and qits-workspaces name as in use, and
     * deletes nothing where one of them does not answer. But a version that the bootstrap put into
     * the store, and that a repository still to be released will build from, is named by
     * qits-maintenance alone, from the manifests it has scanned by then. That this covers every one
     * of them is not proven, and the store itself only keeps a version for its first six hours, and
     * the newest two of each package.
     */
    static final String CLEANUP_ENABLED = "QITS_ORCHESTRATOR_GC_ENABLED";

    /** Off, in the spelling Go reads and no person writes, so a person's own "false" is not ours. */
    static final String CLEANUP_HELD = "F";

    static final String CLEANUP_OPEN = "T";

    /**
     * Something a service does by itself and must not do while the train runs.
     *
     * @param model  the application, by its model name
     * @param held   the setting's value while the train runs
     * @param open   its value once the train is through, until the row goes
     * @param stands what the service does not do while it is held, after its name
     */
    private record HeldBack(String model, String key, String held, String open, String stands) {

        /** Whether the row is this program's: a held one, or one a stopped run left open. */
        boolean wrote(String value) {
            return value.equals(held) || value.strip().equals(open.strip());
        }
    }

    private static final HeldBack BUMPS = new HeldBack(PlatformModel.MAINTENANCE, BUMP_QUIET_HOURS,
            BUMPS_HELD, BUMPS_OPEN, "opens no bump request by itself");

    private static final HeldBack CLEANUP = new HeldBack(PlatformModel.ORCHESTRATOR,
            CLEANUP_ENABLED, CLEANUP_HELD, CLEANUP_OPEN, "starts no clean-up");

    /**
     * <b>No bump request of its own while the train runs</b> (qits-4838): one takes the release
     * memory a request of the train needs, and holds later ones back. Quiet hours and no other
     * switch, because qits-maintenance still joins an owed bump to an open request in them, and the
     * train's consumers need that. {@link #CLEANUP_ENABLED} says why the clean-up is held too.
     * <p>
     * A setting reaches a service with its next deployment, so this is written before the service is
     * deployed at all. One that is deployed keeps what it has: on a rerun of a whole platform there
     * is no train to protect, and on a rerun of a stopped one the row is there already.
     * {@link #startAgain} ends it.
     */
    private void holdBack(PhaseContext ctx, String env, HeldBack what) {
        String application = PlatformModel.application(what.model());
        if (new PrivateEdgeResolvers(boot.docker).vip(application).address() != null
                || boot.pd.setting(application, env, what.key()).isPresent()) {
            return;
        }
        putHeldBack(application, env, what, what.held());
        ctx.log("  " + application + " " + what.stands() + " until the train is through");
    }

    private void putHeldBack(String application, String env, HeldBack what, String value) {
        Http.Response answer = boot.pd.putSetting(application, env, what.key(), value, false);
        if (!answer.ok()) {
            throw new IllegalStateException("the deployer refused the setting " + application + " "
                    + what.key() + " in " + env + ": HTTP " + answer.status());
        }
    }

    /** <b>The bumps the train held back begin</b> (qits-4838): {@link #startAgain}. */
    public Phase bumpsOn() {
        return new Phase("bumps-on", "let qits-maintenance open bump requests again",
                ctx -> startAgain(ctx, BUMPS, "bump requests start by themselves from now on"));
    }

    /** <b>The clean-up the train held back begins</b> (qits-4849): {@link #startAgain}. */
    public Phase cleanupOn() {
        return new Phase("cleanup-on", "let qits-orchestrator clean up again",
                ctx -> startAgain(ctx, CLEANUP, "the clean-up runs by itself from now on"));
    }

    /**
     * The setting {@link #holdBack} wrote is opened, and the service is deployed again at the version
     * it runs, which is what brings the setting into effect. The row goes last. So a run that stops
     * anywhere in here leaves it, and the next one does the whole of it again. A person's own value
     * is left alone.
     * <p>
     * <b>A failure here only warns</b>: the platform is up, and the summary after this phase holds
     * the way to the first login.
     */
    private void startAgain(PhaseContext ctx, HeldBack what, String note) {
        String env = boot.config.envName();
        String application = PlatformModel.application(what.model());
        String value = boot.pd.setting(application, env, what.key()).orElse(null);
        if (value == null || !what.wrote(value)) {
            ctx.skip(value == null ? "nothing holds it back"
                    : what.key() + " is this installation's own: " + value);
        }
        JsonNode live;
        try {
            live = boot.pd.activeDeployment(boot.config.envName(), application).orElse(null);
        } catch (IllegalStateException unread) {
            ctx.warn(unread.getMessage() + ", so " + application + " still " + what.stands()
                    + ". Rerun to try again");
            return;
        }
        if (live == null) {
            ctx.warn(application + " is not live, so it still " + what.stands() + ". Rerun once it is");
            return;
        }
        String version = Json.text(live, "version");
        putHeldBack(application, env, what, what.open());
        Http.Response answer = boot.pd.softwareReleased(boot.storageId(what.model()),
                boot.state.projectId, PlatformModel.repo(what.model()), application, version);
        if (!answer.ok()) {
            ctx.warn("the deployer refused " + application + " " + version + " at its manual door: "
                    + answer.describe() + ". It still " + what.stands() + ". Rerun to try again");
            return;
        }
        if (!awaitDeployment(ctx, application, version, Json.text(live, "id"))) {
            ctx.warn(application + " " + version + " was not deployed again, so it still "
                    + what.stands() + ". Rerun to try again");
            return;
        }
        Http.Response gone = boot.pd.deleteSetting(application, env, what.key());
        if (!gone.ok() && gone.status() != 404) {
            ctx.warn("the deployer kept the setting " + application + " " + what.key() + ": HTTP "
                    + gone.status() + ". It is open, so nothing is held back");
        }
        ctx.note(note);
    }

    /** Orders asked for by one {@code certificate-ready}, each by a restart. Let's Encrypt allows
     *  five failed validations of a name in an hour, and the service starts one or two itself. */
    static final int CERTIFICATE_ORDERS = 2;

    /** The service orders 30 s after its start; longer than this without one, it has none to make. */
    static final Duration CERTIFICATE_IDLE = Duration.ofMinutes(3);

    /** How long qits-certificates' order lease holds: an older order with no end was killed. */
    static final Duration CERTIFICATE_LEASE = Duration.ofMinutes(30);

    /** Far enough back for the last order between the lines of a service that waited for one. */
    private static final int CERTIFICATE_LOG_LINES = 2000;

    /**
     * <b>THE LET'S ENCRYPT CERTIFICATE IS HELD BEFORE THE DEPLOYER STARTS ANYTHING</b> (qits-4836).
     * <p>
     * qits-certificates serves a temporary certificate of the platform CA until its order is
     * through, and {@code registry-ready} accepts that one. Nothing after this phase does: the
     * deployer reads the certificate over TLS and trusts public roots only, and so do the services
     * it deploys, the runner and the node mirror. And the order has to be through before
     * {@code seed-deploy-certificates-goservice}: the deployed service sends its Hetzner calls
     * through qits-egress, which the train deploys much later. It finds this certificate on its
     * volume and orders nothing.
     * <p>
     * <b>A certificate from an earlier run passes at once.</b> The service orders by itself 30 s
     * after its start and then every 12 h, and has no door to order again. So after a failed order
     * this restarts it, {@link #CERTIFICATE_ORDERS} times at most and never while an order runs.
     * A failure another order cannot mend fails the phase at once. One from before this phase gets
     * its new order all the same: the reason may be mended, and a rerun is how one says so.
     */
    public Phase certificateReady() {
        return new Phase("certificate-ready",
                "wait until qits-certificates holds the Let's Encrypt certificate", ctx -> {
            String domain = boot.config.requiredDomain();
            String refusal = Acme.edgeRunnerRefusal(Acme.mode(boot.config));
            if (refusal != null) {
                throw new IllegalStateException(refusal);
            }
            // The names every order starts from. Not QITS_ACME_EXTRA_SANS: a deployed service hears
            // of a new one at its next deployment, and no seed deploy needs it.
            List<String> names = List.of(domain, "*." + domain,
                    "*." + PlatformModel.PROJECT + "." + domain);
            Instant begun = Instant.now();
            Instant[] since = {Instant.EPOCH};
            int[] asked = {0};
            try {
                JsonNode held = Waiter.await(ctx, "the Let's Encrypt certificate for " + domain,
                        boot.config.edgeReadyTimeout(), boot.config.pollInterval(), () -> {
                    Http.Response answer = boot.certificates.publicCertificateStatus();
                    if (!answer.ok()) {
                        return Waiter.Poll.pending("qits-certificates: " + answer.describe());
                    }
                    JsonNode status = Json.parse(answer.body());
                    String lacking = certificateLacks(status, names, Instant.now());
                    if (lacking == null) {
                        return Waiter.Poll.done(status, "held");
                    }
                    String service = certificatesService();
                    CertificateOrders.Event last = CertificateOrders.last(
                            boot.docker.serviceLogsTail(service, CERTIFICATE_LOG_LINES), since[0])
                            .orElse(null);
                    boolean failed = last != null && last.kind() == CertificateOrders.Kind.FAILED;
                    if (failed && (asked[0] == CERTIFICATE_ORDERS
                            || last.isFinal() && last.at().isAfter(begun))) {
                        throw new IllegalStateException(certificateOrderFailed(last.text(), domain));
                    }
                    // Nothing in the log counts from when this began to look, or last asked.
                    Instant from = last != null ? last.at() : asked[0] == 0 ? begun : since[0];
                    boolean over = failed || from.plus(last == null ? CERTIFICATE_IDLE
                            : CERTIFICATE_LEASE).isBefore(Instant.now());
                    String seen = lacking + "; " + (last == null ? "no order yet" : last.text());
                    if (over && asked[0] < CERTIFICATE_ORDERS) {
                        ctx.log("  " + seen + " — restarting " + service + " for a new order ("
                                + ++asked[0] + " of " + CERTIFICATE_ORDERS + ")");
                        since[0] = Instant.now();
                        Boot.must(boot.docker.serviceRestart(service, Duration.ofMinutes(2),
                                ctx::log), "restarting " + service + " failed");
                    }
                    return Waiter.Poll.pending(seen);
                });
                ctx.log("  held: " + Json.text(held, "serial") + " for " + String.join(", ", names)
                        + ", until " + Json.text(held, "notAfter"));
                ctx.note("held until " + Json.text(held, "notAfter"));
            } catch (TimeoutException gaveUp) {
                throw new IllegalStateException(gaveUp.getMessage() + "\nNothing is deployed "
                        + "before it is held. `docker service logs " + certificatesService()
                        + "` says what became of the order; rerun once it can pass.");
            }
        });
    }

    /** What the certificate served lacks for the deploys to start, or null. */
    static String certificateLacks(JsonNode status, List<String> names, Instant now) {
        if (status.path("temporary").asBoolean() || Json.text(status, "serial").isBlank()) {
            return "no Let's Encrypt certificate is held yet";
        }
        if (status.path("staging").asBoolean()) {
            return "only a staging certificate is held";
        }
        List<String> covered = new ArrayList<>();
        status.path("names").forEach(name -> covered.add(name.asText()));
        List<String> missing = names.stream().filter(name -> !covered.contains(name)).toList();
        if (!missing.isEmpty()) {
            return "the certificate held does not name " + String.join(", ", missing);
        }
        // A day: the run is over by then, and the service renews 30 days ahead.
        String until = Json.text(status, "notAfter");
        return Instant.parse(until).isAfter(now.plus(Duration.ofDays(1))) ? null
                : "the certificate held ends at " + until;
    }

    /** What the service said, and what a person can do about it. */
    static String certificateOrderFailed(String said, String domain) {
        String advice = said.contains("rateLimited")
                ? "Let's Encrypt refuses more orders for " + domain + " until the time it names: "
                        + "rerun after that, not before."
                : said.contains("hetzner dns") ? "The challenge records are written with "
                        + "QITS_DNS_HETZNER_TOKEN: it has to be a token of the project that holds "
                        + "the zone " + domain + ", with write access. Correct it, then rerun."
                : "The challenges are DNS records in " + domain + ", so its nameservers have to be "
                        + "the zone's at Hetzner. Rerun once they answer.";
        return "qits-certificates' order for the Let's Encrypt certificate failed: " + said + "\n"
                + advice;
    }

    /** The seed's service until its seed deploy, the deployer's from then on. */
    private String certificatesService() {
        String alias = PlatformModel.wireAlias(PlatformModel.CERTIFICATES, boot.config.envName());
        return boot.docker.serviceNames().contains(alias) ? alias
                : Docker.stackService(Docker.STACK, alias);
    }

    private void reconcileEnvironmentOnce(PhaseContext ctx) throws Exception {
            String name = boot.config.envName();
            if (boot.pd.hasEnvironment(name)) {
                // Re-asserts the platform flag, which is what carries a platform bootstrapped
                // before the flag existed onto it. Designating is a move on the deployer's side, so
                // asserting it on the row that already holds it changes nothing.
                patch(name, Json.object("platform", Json.verbatim("true")));
                ctx.log("  reconciled the existing '" + name + "' environment");
            } else {
                refuseIfAnotherEnvironmentIsThePlatformOne(name);
                refuseIfAProjectAlreadyHasThisName(ctx, name);
                Http.Response created = boot.pd.createEnvironment(name, Boot.NETWORK);
                if (created.status() == 409) {
                    // Created between the listing above and this POST. Take the row and
                    // reconcile it.
                    if (!boot.pd.hasEnvironment(name)) {
                        throw new IllegalStateException("environment create answered 409 but '"
                                + name + "' is not listed");
                    }
                    patch(name, Json.object("platform", Json.verbatim("true")));
                } else if (created.status() != 201) {
                    throw new IllegalStateException("environment create answered "
                            + created.describe());
                }
            }
            ctx.log("  environment " + name + " — network "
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

    private void patch(String environment, String json) {
        Http.Response response = boot.pd.patchEnvironment(environment, json);
        if (!response.ok()) {
            throw new IllegalStateException("environment " + environment + " reconcile failed: "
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
     * bus subscriber does.
     * <p>
     * <b>RECORDED BEFORE IT IS HANDED OVER</b>, in {@code .qits-bootstrap.env}, so a rerun knows the
     * live image is a seed build. The train's release request deploys a newer version and clears
     * the record ({@link #release}). An application already live at this version, or at a newer
     * one, is left alone and not recorded.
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
            // BEFORE ANYTHING IS HANDED OVER: a row the deployer writes for this hand-over must not
            // be taken for the baseline, or every later poll would call it stale.
            Optional<JsonNode> before = boot.pd.newestDeployment(boot.config.envName(),
                    application);
            String baselineRowId = before.map(r -> Json.text(r, "id")).orElse(null);
            String version = restoreRelease(ctx, name);
            if (version.isBlank()) {
                return;
            }
            // A rerun after the train: the release request deployed a newer version, and the seed
            // must not replace it with an older one.
            // Its ACTIVE row, not its newest one, which may be a later attempt that failed.
            String live = boot.pd.activeDeployment(boot.config.envName(), application)
                    .map(r -> Json.text(r, "version")).orElse("");
            if (newerRelease(live, version)) {
                ctx.note("already live at " + live + ", newer than the seed's " + version);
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
            // Not awaitDeployment, which only warns: every phase after this one needs the service,
            // and would stop for a reason of its own that says nothing of this.
            String missed = missedDeployment(ctx, application, version, baselineRowId);
            if (missed != null) {
                throw new IllegalStateException("the seed deployment of " + missed + ". Start the "
                        + "bootstrap again to resume: it passes by what is done and hands this image "
                        + "over again. The deployer's own account: docker service logs --tail 100 "
                        + Docker.stackService(Docker.STACK,
                                PlatformModel.wireAlias(PlatformModel.DEPLOYMENTS,
                                        boot.config.envName())));
            }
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
        PrivateEdgeResolvers.Vip vip = new PrivateEdgeResolvers(boot.docker).vip(application);
        if (vip.address() == null) {
            throw new IllegalStateException(application + " has no VIP on "
                    + Boot.PRIVATE_NETWORK + " (" + vip.why() + "), so "
                    + SeedRecords.relativeName(name) + "." + boot.config.requiredDomain()
                    + " cannot be written. Rerun once it is deployed.");
        }
        Boolean replaced = writeRecord(ctx, name, vip.address());
        if (replaced != null) {
            awaitServed(ctx, Map.of(SeedRecords.relativeName(name), vip.address()), replaced);
        }
    }

    /**
     * <b>Every private name of {@link SeedRecords} exists before the first service asks for one</b>
     * (qits-4838). The deployed services ask by name from their start on, the idp first and for
     * names of services deployed after it. A resolver keeps "no such name" for up to an hour, but
     * an address for a minute. So each name gets the address of the seed service that answers now,
     * and the seed deploy of that application corrects it. One with no service yet is left out: on
     * a first run that is qits-release, whose seed deploy writes it.
     */
    public Phase seedNames() {
        return new Phase("seed-names", "write the private names the first deployments ask for",
                ctx -> {
            PrivateEdgeResolvers services = new PrivateEdgeResolvers(boot.docker);
            Map<String, String> served = new LinkedHashMap<>();
            boolean replaced = false;
            for (String name : SeedRecords.names()) {
                PrivateEdgeResolvers.Vip vip = services.vip(PlatformModel.application(name));
                if (vip.address() == null) {
                    vip = services.serviceVip("qits_"
                            + PlatformModel.wireAlias(name, boot.config.envName()));
                }
                if (vip.address() == null) {
                    ctx.log("  " + SeedRecords.relativeName(name) + " waits for its deployment: "
                            + vip.why());
                    continue;
                }
                Boolean written = writeRecord(ctx, name, vip.address());
                if (written != null) {
                    served.put(SeedRecords.relativeName(name), vip.address());
                    replaced |= written;
                }
            }
            awaitServed(ctx, served, replaced);
            ctx.note(served.size() + " names");
        });
    }

    /** How long a written record may take to reach the zone's servers. */
    static final Duration RECORD_SERVED_WAIT = Duration.ofMinutes(5);

    /**
     * <b>Waits until every server of the zone answers the names with their addresses</b>
     * (qits-4838), and after a change for as long again as a resolver keeps the old address. The
     * next seed deploy needs it: the deployer reads the certificate from
     * {@code certificates.qits.<domain>} once per deployment, and its service has just moved.
     * A timeout is a warning, because the zone does hold the record.
     *
     * @param names    the addresses by name, relative to the zone
     * @param replaced whether a resolver may still hold an older address
     */
    private void awaitServed(PhaseContext ctx, Map<String, String> names, boolean replaced)
            throws Exception {
        if (names.isEmpty()) {
            return;
        }
        String domain = boot.config.requiredDomain();
        Map<String, String> open = new LinkedHashMap<>(names);
        long[] served = {0};
        try {
            Waiter.await(ctx, "the zone's name servers to answer " + String.join(", ",
                    names.keySet()), RECORD_SERVED_WAIT, boot.config.pollInterval(), () -> {
                while (!open.isEmpty()) {
                    Map.Entry<String, String> next = open.entrySet().iterator().next();
                    Map<String, List<String>> answers;
                    try {
                        answers = boot.zoneServers.addresses(domain, next.getKey() + "." + domain);
                    } catch (IOException e) {
                        return Waiter.Poll.pending("no answer: " + e);
                    }
                    if (answers.isEmpty() || answers.values().stream().anyMatch(
                            values -> !values.equals(List.of(next.getValue())))) {
                        return Waiter.Poll.pending(next.getKey() + " is " + answers + ", not "
                                + next.getValue());
                    }
                    open.remove(next.getKey());
                }
                long now = System.currentTimeMillis();
                served[0] = served[0] == 0 ? now : served[0];
                return !replaced || now - served[0] >= boot.recordTtl.toMillis()
                        ? Waiter.Poll.done(true, "served")
                        : Waiter.Poll.pending("served; the old address leaves the resolvers "
                                + boot.recordTtl.toSeconds() + "s after that");
            });
        } catch (TimeoutException e) {
            ctx.warn(e.getMessage() + ". Going on: the zone holds the records, but a deployment "
                    + "that asks for one before it is served may fail");
        }
    }

    /**
     * Makes the zone hold {@code address} for one of {@link SeedRecords}' names.
     *
     * @return whether another value stood there before, or null when a person's record does
     */
    private Boolean writeRecord(PhaseContext ctx, String name, String address) {
        String domain = boot.config.requiredDomain();
        String relative = SeedRecords.relativeName(name);
        String token = boot.config.dnsHetznerToken().map(String::strip).orElse("");
        if (token.isEmpty()) {
            throw new IllegalStateException("QITS_DNS_HETZNER_TOKEN is unset, so this run cannot "
                    + "write " + relative + "." + domain + " into the zone. Set it and rerun.");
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
        List<SeedRecords.Step> steps = SeedRecords.plan(owned, relative, address);
        if (steps.isEmpty()) {
            ctx.log("  " + relative + " A " + address + " is in the zone already");
            return false;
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
                        + "before it resolve that record, not " + address + ".");
                return null;
            }
            if (!answer.ok()) {
                throw new IllegalStateException(what + " answered " + answer.describe()
                        + " — rerun to write it");
            }
            ctx.log("  " + what + " (qits-exposure=private, TTL " + HetznerZone.TTL + ")");
        }
        return steps.stream().anyMatch(step -> step.action() == SeedRecords.Action.SET_RECORDS
                || step.action() == SeedRecords.Action.DELETE);
    }

    /**
     * <b>The two SCM facts a release is made of, on the git host: main, then the newest release
     * tag — both quietly.</b> Answers that version, or blank when the repository has none, which
     * has been WARNED here and leaves the caller nothing to deploy.
     * <p>
     * The seed deploy of step two starts this way, for the reasons in the comments below.
     */
    private String restoreRelease(PhaseContext ctx, String name) throws Exception {
        String repo = PlatformModel.repo(name);
        String application = PlatformModel.application(name);
        Path src = boot.state.repoDir(name);
        // THE BRANCH, NOT HEAD. A restoring boot leaves the checkout detached at the release
        // tag, so HEAD:refs/heads/main would push the RELEASE onto main — a rewind of the trunk
        // on the git host, refused as a non-fast-forward and wrong even where it was accepted.
        // The trunk is the local main branch and goes up as itself.
        pushMain(ctx, name, src);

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
     * "Is it live at this version?" has ONE answer now: the deployment row under this tier.
     * <p>
     * It had two while there were two planes. A platform service was read from its CONTAINER
     * instead — the deployer named it qits-pd-&lt;app&gt;-&lt;id8&gt; with the tier segment dropped
     * rather than filled, and that was the stronger evidence precisely because the row was keyed by
     * an absent environment. There is no absent environment left, so every application has a row
     * under a real tier and the container arm was reading the same fact the long way round.
     */
    private boolean alreadyLive(PhaseContext ctx, String name, String application, String version) {
        Optional<JsonNode> row = boot.pd.activeDeployment(boot.config.envName(), application);
        if (row.isPresent() && version.equals(Json.text(row.get(), "version"))) {
            // The row alone is not proof: an unwrap keeps the deployer's volume, so rows survive
            // containers. Trusting a row whose container is gone skipped the dev plane on a warm
            // boot. The container named on the row must actually be running and not unhealthy.
            // The swarm driver names the SERVICE there, whose tasks are <service>.<slot>.<id>.
            String containerName = Json.text(row.get(), "containerName");
            boolean running = !containerName.isBlank()
                    && boot.docker.ps("{{.Names}}|{{.Status}}").stream()
                            .map(line -> line.split("\\|"))
                            .anyMatch(parts -> parts.length >= 2
                                    && (parts[0].equals(containerName)
                                            || parts[0].startsWith(containerName + "."))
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
     * ACTIVE, and every other one, {@code DEPLOY <status>: <detail>}, is a deployment that did not
     * land. What follows from that is the caller's: a seed deployment stops the boot, and the last
     * redeployments after the train only warn.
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
     * {@link #missedDeployment} where a deployment that does not land is a warning on an otherwise
     * finished boot.
     *
     * @return whether the deployment landed ACTIVE; every other ending has been warned here
     */
    boolean awaitDeployment(PhaseContext ctx, String application, String version,
                            String baselineRowId) {
        String missed = missedDeployment(ctx, application, version, baselineRowId);
        if (missed != null) {
            ctx.warn(missed);
        }
        return missed == null;
    }

    /**
     * The wait for the deployer's row of this version: ACTIVE, or another terminal word.
     * {@code baselineRowId} is the newest row before the hand-over, which belongs to an earlier
     * deployment and never ends the wait.
     *
     * @return null once the deployment is ACTIVE, or how it ended otherwise
     */
    private String missedDeployment(PhaseContext ctx, String application, String version,
                                    String baselineRowId) {
        DeployLogStream pdLog = new DeployLogStream(boot.docker, ctx, application,
                PlatformModel.wireAlias(PlatformModel.DEPLOYMENTS, boot.config.envName()),
                PlatformModel.pdNamePrefix(PlatformModel.DEPLOYMENTS, boot.config.envName()));
        String target = "a deployment row for " + application + " at " + version + " in "
                + boot.config.platformDeploymentsUrl() + "/api/deployments";
        try {
            String outcome = Waiter.await(ctx, target, boot.config.deployTimeout(),
                    boot.config.pollInterval(), () -> {
                        // The deployer's account of this application, before the verdict is read, so
                        // "what is it doing" is answered in the same breath as "is it done".
                        pdLog.follow();
                        String deploymentState = "no row yet";
                        Optional<JsonNode> row;
                        try {
                            row = boot.pd.newestDeployment(boot.config.envName(), application);
                        } catch (IllegalStateException unread) {
                            return Waiter.Poll.pending(unread.getMessage());
                        }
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
                                // A stale row is told apart by its ID, not its status, so no
                                // terminal word of an earlier run ends this wait.
                                deploymentState = "stale " + deploymentState
                                        + " row from an earlier run";
                            }
                        }
                        return Waiter.Poll.pending("deployment " + deploymentState);
                    });
            if (outcome.startsWith("ACTIVE")) {
                ctx.log("  " + application + " " + outcome);
                ctx.note(outcome);
                return null;
            }
            return application + " " + version + " ended: " + outcome;
        } catch (TimeoutException e) {
            return application + " " + version + " did not end in "
                    + boot.config.deployTimeout().toSeconds() + "s (QITS_DEPLOY_TIMEOUT). "
                    + e.getMessage();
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
     * <b>One repository the boot hosts and does not deploy, pushed to the git host</b> — main, by
     * the same protected-main bootstrap door every push takes. A deployable pushes in its own
     * {@link #release} phase; everything else the derivation hosts ({@link BootOrder#pushes}) comes
     * through here, before the first release request: a deployable's gitlinks to its frontend have
     * to be advertised before its request clones it. A push starts no build.
     */
    public Phase push(String name) {
        String repo = PlatformModel.repo(name);
        return new Phase("push-" + name, "push " + repo + " to the git host", ctx -> {
            Path src = boot.state.repoDir(name);
            ctx.status("pushing " + repo);
            // A request of this train merges into main, so on a rerun the git host's main may be
            // ahead of this checkout; pushMain leaves it so.
            pushMain(ctx, name, src);
            // The BRANCH's sha: this checkout may stand at a release tag, and what went up is main.
            String sha = boot.git.shortRef(src, "main");
            ctx.log("  " + repo + " main at " + sha);
            ctx.note("main at " + sha);
        });
    }

    /**
     * <b>THE TRAIN, PLANNED FROM WHAT THE CHECKOUTS DECLARE</b> (qits-3, qits-4061): one
     * {@link #push} per repository the boot hosts and does not deploy, then one {@link #release}
     * per publisher another repository pins at a release, in dependency order, then one per
     * deployable in deploy order — {@link BootOrder}, over {@link CutoverRules} — inserted right
     * after this phase. A cycle in the declarations fails it, naming every member, before any
     * train phase runs.
     * <p>
     * Every {@link #release} is one qits-release request. Old pinned versions are not released
     * again: a consumer's request takes the versions this train released, through the bump
     * qits-maintenance adds to it.
     * <p>
     * A rerun plans again from scratch, so its phases are the same ids every time:
     * {@code push-<name>} and {@code release-<name>}.
     */
    public Phase planTrain() {
        return new Phase("plan-train", "plan the release train from the checkouts", ctx -> {
            BootOrder order = boot.estate().order();
            List<Phase> train = new ArrayList<>();
            order.pushes().forEach(name -> train.add(push(name)));
            order.replays().forEach(name -> train.add(release(name)));
            order.deploys().forEach(name -> train.add(deploy(name,
                    boot.estate().application(name))));
            ctx.log("  pushes:   " + String.join(", ", order.pushes()));
            ctx.log("  releases: " + String.join(", ", order.replays()));
            ctx.log("  deploys:  " + String.join(", ", order.deploys()));
            ctx.then(train);
            ctx.note(order.pushes().size() + " pushes, "
                    + (order.replays().size() + order.deploys().size()) + " release requests");
        });
    }

    // --- what the platform's applications are called ----------------------------------------------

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
            new String[] {"idp", "/idp/token"}, new String[] {"registry", "/v2/"},
            new String[] {Boot.PROJECTS_LABEL, "/projects/q/health/ready"});

    /**
     * <b>What the target and its CI slots are about to dial, asked the way they will dial it.</b>
     * <p>
     * The public names {@code https://<host>.qits.<domain>} — the platform project's applications,
     * with no environment label — each at a path the dialler uses: qits-system's target install
     * script (the door the target's runner registers through), the idp's token endpoint, the
     * registry's {@code /v2/} the runner and every lease pull from. qits-ci's readiness was probed
     * too, for the ci-daemon inside a slot, until qits-ci left the seed (qits-4058); the probe of
     * its retired runner install script went earlier (qits-1547). And qits-projects' readiness, because
     * a pass here is also what the latch records ({@link eu.wohlben.qits.cli.bootstrap.api.EdgeAddresses}):
     * every name it records has to be one the edge was seen to serve. Over HTTPS with the JVM's own
     * trust store, so an answer at all is a certificate a machine trusts; a placeholder or a staging
     * certificate is a failed handshake, which is no answer.
     * <p>
     * <b>A PRIVATE application's name is asked through qits-dns</b> (qits-2811) — today
     * that is every one of the four. A container on this host resolves its name to the service's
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
     * does every lease it starts; a certificate it does not trust is a target
     * that never connects, and waiting that out in {@code target-connected} would say "not
     * connected" about a TLS problem. So this waits, bounded ({@code QITS_EDGE_READY_TIMEOUT}), and
     * names each host's last answer while it does. Since qits-3273 no edge serves these names:
     * each service serves its own ({@code ingress: direct}) with what qits-certificates holds, the
     * temporary platform-CA certificate first, which this run trusts after {@code docker-anchor}.
     * <p>
     * <b>Private hosts are proved through the resolver</b> (qits-2811). Every one of the four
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
     * <b>Once the deployed registry runs, neither record is this run's</b> (qits-4839): qits-dns
     * wrote the registry's private address over the CNAME, and this would wait for it for ever.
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
            if (registryDeployed()) {
                ctx.skip("the deployed registry runs, and qits-dns writes " + registry);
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
     * <p>
     * <b>So does every push of a rerun past that seed deploy</b> (qits-4839): this host's 443 no
     * longer holds the registry, so the phase proves it through the tunnel. That needs the host
     * joined, which {@code host-join} does only later, so a tunnel that is down is joined here.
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
            if (registryDeployed()) {
                BootstrapState recorded = new BootstrapState(
                        boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
                recorded.read();
                // No target of this installation's: nothing to join as, and the proof decides.
                if (recorded.localhostTargetId().isPresent()) {
                    ensureJoined(ctx, recorded.localhostTargetId().get());
                }
                awaitRegistryThroughTunnel(ctx, publicRegistryHost(domain));
            } else {
                awaitServed(ctx, EdgeAddresses.host(Boot.REGISTRY_LABEL, domain),
                        registryProbes(domain));
            }
            boot.addresses.ready(List.of(Boot.REGISTRY_LABEL));
            ctx.log("  every push of this run goes to " + boot.registryHost()
                    + "; the store is still read at its alias over " + Boot.PRIVATE_NETWORK);
            ctx.note(boot.registryHost() + " served");
        });
    }

    /**
     * Whether the deployer runs the registry: then the seed registry and its 443 are gone, and the
     * name leads into the private network. Asked of docker, because a rerun remembers nothing.
     */
    private boolean registryDeployed() {
        return SeedPhases.deployerManagedEdge(boot.docker.runningNames(),
                boot.docker.serviceNames(), boot.config.envName());
    }

    // --- the platform host's target: the decision and the rerun arms ------------------------------

    /**
     * What every bootstrap called this host's target until qits-4999. Nothing is declared under it
     * any more; it is read only to recognise a target an older run declared and did not record.
     */
    static final String FORMER_TARGET_NAME = "localhost";

    /** The setting that names this host's target in the place of its hostname. */
    static final String TARGET_NAME_SETTING = "QITS_TARGET_NAME";

    /** qits-system's rule for a new name: a DNS label that begins with a letter. */
    private static final java.util.regex.Pattern NEW_TARGET_NAME =
            java.util.regex.Pattern.compile("[a-z]([a-z0-9-]{0,61}[a-z0-9])?");

    /** What qits-system reads as an id, with its hyphens or without. */
    private static final java.util.regex.Pattern READS_AS_ID = java.util.regex.Pattern.compile(
            "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}|[0-9a-f]{32}");

    /** The names qits-system's API has paths of, and the one that names no host in the network. */
    private static final java.util.Set<String> NO_TARGET_NAMES =
            java.util.Set.of("capacity", "usage", "warm-images", FORMER_TARGET_NAME);

    /**
     * The name this host's target is to have (qits-4999): {@code QITS_TARGET_NAME}, or the host's
     * short name as the docker daemon reports it — up to the first dot, in lower case. It may be no
     * valid name: {@link #requireNewTargetName} says so when one is declared.
     */
    static String wantedTargetName(Boot boot) {
        return boot.config.targetName().map(String::strip)
                .orElseGet(() -> HostJoin.shortName(boot.docker.hostName()));
    }

    /**
     * <b>A name that is no DNS label is refused, never repaired</b>: the node carries the name in
     * the private network, and a name this program made up is one nobody looks for. Capitals and the
     * domain are gone already ({@link HostJoin#shortName}); an underscore or a leading digit is a
     * person's to decide about.
     */
    static String requireNewTargetName(String name) {
        if (NEW_TARGET_NAME.matcher(name).matches() && !READS_AS_ID.matcher(name).matches()
                && !NO_TARGET_NAMES.contains(name)) {
            return name;
        }
        throw new IllegalStateException((name.isBlank()
                ? "the docker daemon named no host, so this host's target has no name"
                : "'" + name + "' cannot be the name of this host's target")
                + ". The name is " + TARGET_NAME_SETTING + ", or else the hostname up to its first "
                + "dot in lower case. It is a lower-case letter, then lower-case letters, digits and "
                + "hyphens, at most 63 in all, with no hyphen at the end; not in the form of an id, "
                + "and not one of " + String.join(", ", new java.util.TreeSet<>(NO_TARGET_NAMES))
                + ". Set " + TARGET_NAME_SETTING + " in .env and rerun. Nothing was declared");
    }

    /** This host's target as a message names it. */
    private String targetLabel() {
        return boot.state.targetName == null ? boot.state.targetId : boot.state.targetName;
    }

    /** What the guard decided about the targets qits-system lists. */
    enum RunnerClaim {
        /** qits-system lists no target at all: this installation declares its own. */
        DECLARE,
        /** One of the targets is this installation's. */
        OURS,
        /** Anything else. Nothing is started. */
        NOT_OURS
    }

    /**
     * The decision, the row it is about, and the sentence a skip is made of.
     *
     * @param row    this installation's row when there is one, null otherwise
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
     * one shape — qits-system-runner-godaemon's lifecycle, a {@code <prefix>-<id8>-<version>} container on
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
     * @param name      the runner's name, for messages only
     * @param issued    what the create answered, or nothing when the row was found rather than made
     * @param resolvers qits-dns's, from {@code target-localhost}'s own lookup
     * @return the container the runner runs as
     */
    private String startOrResume(PhaseContext ctx, RunnerKind kind, String id, String name,
                                 boolean registered, Issued issued, String version, String image, int slots,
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
                        + " " + name + " answered " + rotated.describe());
            } else {
                Issued fresh = kind.issued().read(Json.parse(rotated.body()), "the rotation");
                token = fresh.token();
                url = fresh.url();
                ctx.log("  " + kind.noun() + " " + name + " (" + id + ") never "
                        + "registered — a fresh registration token was minted");
            }
        }
        String volume = kind.stateVolume().apply(id);
        if (registered) {
            token = null;
            if (!boot.docker.volumeExists(volume)) {
                throw new IllegalStateException(kind.noun() + " " + name + " (" + id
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
     * <b>The runner's start, in qits-2775's three steps</b> (qits-system-runner-godaemon
     * {@code internal/selfupdate}): {@code docker create} — the contract plus the resolver
     * edge's {@code --dns} list, primary network the default bridge — then
     * {@code docker network connect qits-private <id>}, then {@code docker start <id>}, so the
     * runner's process never runs before it can reach the private edge. By the id the create
     * printed, as the runner does: a runner's name carries its version's dots, which the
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

    /** {@code StateDir} of qits-system-golib's protocol: where the install line mounts its state volume. */
    static final String TARGET_STATE_DIR = "/var/lib/qits-system-runner";

    /** The one value of the container that is a secret, handed over by NAME. */
    static final String TARGET_TOKEN_ENV = "QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN";

    /**
     * What the target is declared with: a workspace and a desk are kept free on this host
     * whatever else it runs. Its total slots come from {@link TargetSlots}.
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
     * person installed them from the Targets page, they sit on other machines, and another one
     * started beside them would take work nobody sized this host for. So this acts in two cases and
     * no others:
     * <ul>
     *   <li><b>qits-system lists no target.</b> That is a cold platform, and a platform with no
     *       target executes nothing — so the boot declares its own.
     *   <li><b>A target carries the id THIS installation recorded</b>
     *       ({@code LOCALHOST_TARGET_ID} in {@code .qits-bootstrap.env}). It is the target an earlier
     *       run of this program declared here, and a rerun keeps it running. <b>Its name does not
     *       matter</b> (qits-4999): it is {@code localhost} on an older installation, the hostname
     *       on a newer one, and what a person renamed it to on any.
     * </ul>
     * <b>One more target is read as ours: one that is the ONLY target, has never registered, has
     * never been seen, and has a name a bootstrap gives here</b> — the one this run would declare,
     * or {@code localhost}, which every run declared until qits-4999. That is the
     * crash window — a boot that died between qits-system answering the create and the id reaching
     * the state file. Nothing runs as that
     * target and nothing ever has, so adopting it takes nobody's; refusing it would leave a cold
     * platform with a name it can neither use nor re-declare.
     * <p>
     * Everything else stands aside, with one sentence: an unrecorded target beside another, a used
     * one with a different id, a lone unused one of any other name — a person may have declared it a
     * minute ago. A name alone never makes a target ours: another machine's may have this
     * host's name.
     * <p>
     * <b>The CI claim the workspace step added is gone with the CI runner</b> (qits-1547): there is
     * no second runner left whose ownership could vouch for this host.
     *
     * @param wantedName the name this run would declare, valid or not ({@link #wantedTargetName}).
     *                   Asked only about a lone target nothing ever ran as: over anybody else's
     *                   targets this program runs no docker command, not even to read a name
     */
    static RunnerDecision targetDecision(List<JsonNode> targets, Optional<String> recordedId,
                                         java.util.function.Supplier<String> wantedName) {
        if (targets.isEmpty()) {
            return new RunnerDecision(RunnerClaim.DECLARE, null, null);
        }
        for (JsonNode target : targets) {
            if (recordedId.isPresent() && recordedId.get().equals(Json.text(target, "id"))) {
                return new RunnerDecision(RunnerClaim.OURS, target, null);
            }
        }
        if (targets.size() == 1 && neverUsed(targets.getFirst())) {
            String name = Json.text(targets.getFirst(), "name");
            if (name.equals(FORMER_TARGET_NAME) || name.equals(wantedName.get())) {
                return new RunnerDecision(RunnerClaim.OURS, targets.getFirst(), null);
            }
        }
        String recorded = recordedId.map(id -> "recorded " + id)
                .orElse("recorded no target of its own");
        String listed = targets.stream()
                .map(target -> Json.text(target, "name") + " " + Json.text(target, "id"))
                .collect(java.util.stream.Collectors.joining(", "));
        return new RunnerDecision(RunnerClaim.NOT_OURS, null, "qits-system lists "
                + targets.size() + (targets.size() == 1 ? " target" : " targets") + " (" + listed
                + "), and this installation " + recorded + " — they are somebody's, so none is "
                + "started, re-registered or declared here");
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
     * {@code registry.qits.<domain>/<runner image>:<pin>} — the reference qits-system
     * hands every runner it tells to upgrade, so the container this boot starts is already named
     * the way its successor will be. Pulled by the HOST's daemon by that name; the registry is
     * private, so the daemon reaches it through this host's {@code qits0} node tunnel, which
     * {@code host-join} joins before {@code target-runner} pulls anything.
     */
    static String targetRunnerImage(String domain, String version) {
        return publicRegistryHost(domain) + "/"
                + SeedPhases.image(SeedPhases.SYSTEM_RUNNER_IMAGE, version);
    }

    /** {@code registry.qits.<domain>}: the registry every runner pulls from. */
    static String publicRegistryHost(String domain) {
        return EdgeAddresses.host(Boot.REGISTRY_LABEL, domain);
    }

    /**
     * <b>THE CONTAINER CONTRACT — the install line's, as qits-system renders it</b> (the
     * template {@code internal/runner/runner-install.sh.tmpl} of qits-system-goservice, filled for
     * the system runner's identity and the Targets page's three pass-through variables).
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
                .orElseThrow(() -> new IllegalStateException(what
                        + " of this host's target answered no registration token"));
        return new Issued(token,
                SystemApi.runnerUrl(Json.text(answer, "installLine")).orElse(null));
    }

    /**
     * <b>THIS HOST'S TARGET, its runner started as a plain container — after the platform is up
     * and before the first run this boot asks for.</b> It replaced both of this host's runners:
     * the workspaces runner (qits-1535) and the CI runner (qits-1547). Every run of this platform
     * is a CI lease on a target, the first release request of this boot included, so a cold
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
            boot.state.targetName = null;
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
                    recorded.localhostTargetId(), () -> wantedTargetName(boot));
            if (decision.claim() == RunnerClaim.NOT_OURS) {
                ctx.skip(decision.reason());
            }
            if (!boot.config.machineAuth()) {
                throw new IllegalStateException("QITS_MACHINE_AUTH=0: a target runner connects "
                        + "with a bearer qits-system validates, and with the machine gate off it "
                        + "validates none — the runner would register and never connect. Rerun "
                        + "with the gate on");
            }
            // Only a new target is held to the rule: one that is ours keeps the name it has.
            String name = decision.claim() == RunnerClaim.DECLARE
                    ? requireNewTargetName(wantedTargetName(boot))
                    : Json.text(decision.row(), "name");
            String domain = boot.config.requiredDomain();
            String version = SeedPhases.systemRunnerVersion(boot);
            String local = SeedPhases.image(SeedPhases.SYSTEM_RUNNER_IMAGE, version);
            String image = targetRunnerImage(domain, version);
            if (!boot.docker.imageExists(image)
                    && boot.docker.imageExists(local)) {
                Boot.must(boot.docker.tag(local, image, ctx::log),
                        "tagging the runner image under the registry host failed");
            }
            // Asked of the store now, pulled by target-runner: the pull is a host pull of the
            // private registry, so it waits for host-join (qits-2830).
            boolean pull = !boot.docker.imageExists(image);
            if (pull && !boot.artifacts.imagePublished(SeedPhases.SYSTEM_RUNNER_IMAGE, version)) {
                throw new IllegalStateException(local
                        + " is neither on this host nor in the registry, and only a "
                        + "build makes it: nothing is declared for a runner that cannot be "
                        + "started — rerun without QITS_SKIP_BUILD");
            }
            // Before anything is declared: nothing is declared for a runner that cannot reach
            // the private edge.
            PrivateEdgeResolvers.Resolvers resolvers = awaitResolverEdge(ctx,
                    boot.config.edgeReadyTimeout(), "This host's target runner and its leases");
            long hostMemory = boot.hostMemory.getAsLong();
            int slots = TargetSlots.targetSlotsFor(hostMemory,
                    TARGET_MIN_WORKSPACE + TARGET_MIN_DESK);

            String id;
            Issued issued = new Issued(null, null);
            boolean registered = false;
            if (decision.claim() == RunnerClaim.DECLARE) {
                String tooSmall = TargetSlots.releaseRefusal(hostMemory);
                if (tooSmall != null) {
                    throw new IllegalStateException(tooSmall);
                }
                Http.Response created = boot.system.createTarget(name,
                        TARGET_DESCRIPTION, TARGET_MIN_WORKSPACE, TARGET_MIN_DESK);
                Optional<JsonNode> declared = declaredWithoutLine(created, name);
                if (declared.isPresent()) {
                    // Declared, and no token yet: target-runner asks for a new one, after
                    // names-ready, as it does for a target an earlier run declared.
                    id = requireTargetId(Json.text(declared.get(), "id"));
                    recordTarget(recorded, id);
                    ctx.log("  declared target " + name + " (" + id + "), and "
                            + "qits-onboarding did not answer qits-system yet — recorded in "
                            + recorded.file());
                } else if (created.status() != 201) {
                    // Only a refusal is described: a 2xx body carries the token.
                    throw new IllegalStateException("declaring target " + name
                            + " answered " + (created.ok() ? String.valueOf(created.status())
                            : created.describe()));
                } else {
                    JsonNode answer = Json.parse(created.body());
                    id = requireTargetId(Json.text(SystemApi.targetOf(answer), "id"));
                    // RECORDED BEFORE ANYTHING ELSE IS DONE WITH IT: from here on a rerun has to know
                    // this target is ours, whatever happens to this process.
                    recordTarget(recorded, id);
                    issued = targetIssued(answer, "the create");
                    ctx.log("  declared target " + name + " (" + id + "): reservations "
                            + "workspace " + TARGET_MIN_WORKSPACE + ", desk " + TARGET_MIN_DESK
                            + "; " + slots + " slots — recorded in "
                            + recorded.file());
                }
            } else {
                id = requireTargetId(Json.text(decision.row(), "id"));
                registered = decision.row().path("registered").asBoolean(false);
                if (!recorded.localhostTargetId().map(id::equals).orElse(false)) {
                    recordTarget(recorded, id);
                    ctx.log("  target " + name + " (" + id + ") is the only target, "
                            + "never registered and never seen — an earlier run declared it and "
                            + "did not get to record it. Recorded now in " + recorded.file());
                } else {
                    ctx.log("  target " + name + " (" + id + ") is this "
                            + "installation's" + (registered ? ", and registered" : ""));
                }
            }
            // Before the runner starts, so its first ack carries the node's mirrors. A target that
            // registered or offers any keeps what it has: a person may have set it (qits-4827).
            if (!registered && (decision.claim() == RunnerClaim.DECLARE
                    || !decision.row().path("releaseMemory").isObject())) {
                offerReleaseMemory(ctx, id, name, hostMemory);
            }

            boot.state.targetId = id;
            boot.state.targetName = name;
            pendingTarget = new PendingTarget(id, name, registered, issued, version, image, pull, slots,
                    resolvers);
            ctx.note(name + " " + id);
        });
    }

    /**
     * Release memory on the target, which the create cannot set: without it qits-system passes the
     * target over for every release, and the train's first request waits for ever.
     */
    private void offerReleaseMemory(PhaseContext ctx, String id, String name,
                                    long hostMemory) {
        int megabytes = TargetSlots.releaseMemoryFor(hostMemory);
        Http.Response offered = boot.system.offerReleaseMemory(id, megabytes);
        if (!offered.ok()) {
            throw new IllegalStateException("offering " + megabytes + " MB of release memory on "
                    + "target " + name + " answered " + offered.describe()
                    + " — without it no release of this platform finds a node");
        }
        ctx.log("  release memory " + megabytes + " MB (" + TargetSlots.describe(hostMemory)
                + "), and with it the node's git and artifacts mirrors");
    }

    /** qits-system's 503 code for a target it declared and got no install line for. */
    private static final String ONBOARDING_UNAVAILABLE = "ONBOARDING_UNAVAILABLE";

    /**
     * The target a create declared though it answered 503 (qits-4784): qits-system stores it before
     * it asks qits-onboarding for the install line's token, so it is there to be adopted, and a
     * second create would be a 409. qits-onboarding was deployed moments ago, and its name may not
     * have reached qits-dns yet.
     */
    private Optional<JsonNode> declaredWithoutLine(Http.Response created, String name) {
        return created.status() == 503
                && ONBOARDING_UNAVAILABLE.equals(Json.text(Json.parse(created.body()), "code"))
                ? SystemApi.targetNamed(boot.system.targets(), name) : Optional.empty();
    }

    /**
     * What {@code target-localhost} settled and {@code target-runner} starts. Held in memory only:
     * the registration token in it is a value answered once and never written down.
     */
    private record PendingTarget(String id, String name, boolean registered, Issued issued,
                                 String version, String image, boolean pull, int slots,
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
            ensureJoined(ctx, id);
            // The registry is proved through the tunnel by registry-tunnel, after its seed deploy:
            // until then the seed registry still answers on this host's 443 (qits-3273).
            ctx.note("qits0 up");
        });
    }

    /** The join, unless this host holds this target's tunnel already, and the wait for it. */
    private void ensureJoined(PhaseContext ctx, String id) throws Exception {
        HostJoin.requireTargetId(id);
        if (boot.docker.run(Cmd.of(HostJoin.joinedCheck(id)), null).ok()) {
            ctx.log("  " + HostJoin.UNIT + " is active and joined as target " + id
                    + " — no join, only the wait");
        } else {
            joinHost(ctx, id);
        }
        awaitTunnel(ctx);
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
            awaitRegistryThroughTunnel(ctx, registryHost);
            ctx.note(registryHost + " answers through qits0");
        });
    }

    /** The registry's 401 through the tunnel, bounded by {@code QITS_EDGE_READY_TIMEOUT}. */
    private void awaitRegistryThroughTunnel(PhaseContext ctx, String registryHost)
            throws Exception {
        try {
            Waiter.await(ctx, "https://" + registryHost + "/v2/ through " + HostJoin.TUNNEL_RESOLVER,
                    boot.config.edgeReadyTimeout(), boot.config.pollInterval(), () -> {
                String status = registryThroughTunnel(registryHost);
                return "401".equals(status) ? Waiter.Poll.done(status, status)
                        : Waiter.Poll.pending(status.isBlank() ? "no answer" : status);
            });
        } catch (TimeoutException gaveUp) {
            throw new IllegalStateException(gaveUp.getMessage() + "\nThis host does not reach "
                    + "the registry through its qits0 tunnel, so every pull of a private image "
                    + "would fail. qits-dns answers " + registryHost + " with "
                    + PlatformModel.application(PlatformModel.ARTIFACTS) + "'s address only "
                    + "while it is `ingress: direct`.");
        }
        ctx.log("  https://" + registryHost + "/v2/, resolved by " + HostJoin.TUNNEL_RESOLVER
                + ", answers 401");
    }

    /** One probe: the status, or curl's {@code 000} for no answer. */
    private String registryThroughTunnel(String registryHost) {
        ProcessResult probe = boot.docker.run(Cmd.of(HostJoin.registryProbe(registryHost,
                PlatformTrust.anchors())).timeout(Duration.ofMinutes(1)), null);
        return probe.trimmed();
    }

    /** The forward, the helper, the join and the record — the forward removed whatever happens. */
    private void joinHost(PhaseContext ctx, String id) throws Exception {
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
            Boot.must(joinRun(ctx, id, name),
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

    /** The longest a join is repeated: the gateway reports itself a moment after its start. */
    static final Duration JOIN_WAIT = Duration.ofMinutes(10);

    /**
     * The join, repeated while qits-network-access answers 409 (qits-4849): qits-gateway has just
     * been deployed and has not reported its tunnel yet. Every other refusal is final at once, and
     * a 409 that lasts is returned as the refusal it is.
     */
    private ProcessResult joinRun(PhaseContext ctx, String id, String name) throws Exception {
        Duration wait = boot.config.edgeReadyTimeout().compareTo(JOIN_WAIT) < 0
                ? boot.config.edgeReadyTimeout() : JOIN_WAIT;
        ProcessResult[] last = new ProcessResult[1];
        try {
            return Waiter.await(ctx, "qits-network-access to take this host's join", wait,
                    boot.config.pollInterval(), () -> {
                last[0] = boot.docker.run(withToken(HostJoin.join(id, name),
                        boot.bootstrapToken()), ctx::log);
                return HostJoin.tooEarly(last[0]) ? Waiter.Poll.pending(last[0].tailText(1).strip())
                        : Waiter.Poll.done(last[0], "exit " + last[0].exitCode());
            });
        } catch (TimeoutException still) {
            return last[0];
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
            String container = startOrResume(ctx, targetKind(), target.id(), target.name(),
                    target.registered(), target.issued(), target.version(), target.image(),
                    target.slots(), target.resolvers());
            boot.state.targetContainer = container;
            ctx.note(container);
        });
    }

    private static String requireTargetId(String id) {
        if (id.isBlank()) {
            throw new IllegalStateException("qits-system named no id for this host's target");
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
     * depends on, so this asks it, bounded by {@code QITS_EDGE_READY_TIMEOUT} as its neighbours are:
     * the runner of a new host has just been pulled, and registers itself first. A new target starts
     * quarantined until its first health check passes, and the bootstrap does not wait on
     * that check — the first release request is the proof it would have been; it lifts it through
     * the greenlight with this run's own bearer ({@code qits:system}, which the door admits since
     * qits-1333 — no forwarded identity pair), and a target already in service is not greenlit
     * again.
     * <p>
     * <b>Connected and greenlit is all it needs — never a sign-in.</b> A target's {@code login}
     * (and {@code slots}) checks are reported and never quarantine it, and CI leases are not
     * gated by sign-in at all; so a cold host nobody has signed in on yet passes here, runs every
     * release request, and holds its WORKSPACE and DESK leases QUEUED until someone runs
     * {@code qits targets sign-in --target <its name>} — or until the shared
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
                target = Waiter.await(ctx, "target " + targetLabel()
                                + " connected to qits-system",
                        boot.config.edgeReadyTimeout(), boot.config.pollInterval(),
                        () -> targetConnection(boot.system.targets(), id));
            } catch (TimeoutException gaveUp) {
                throw new IllegalStateException(gaveUp.getMessage() + "\n" + targetEvidence(id));
            }
            ctx.log("  target " + targetLabel() + " (" + id + ") is connected");
            if (!target.path("quarantined").asBoolean(false)) {
                ctx.note("connected, in service");
                return;
            }
            ctx.log("  quarantined: " + Json.text(target, "quarantineReason")
                    + " — greenlighting it");
            Http.Response lifted = boot.system.greenlight(id);
            if (!lifted.ok()) {
                throw new IllegalStateException("greenlighting target " + targetLabel()
                        + " answered " + lifted.describe() + "\n" + targetEvidence(id));
            }
            JsonNode after = SystemApi.targetWithId(boot.system.targets(), id)
                    .orElse(null);
            if (after == null || !after.has("quarantined")
                    || after.path("quarantined").asBoolean(true)) {
                throw new IllegalStateException("target " + targetLabel() + " is still "
                        + "quarantined after the greenlight\n" + targetEvidence(id));
            }
            ctx.note("connected, greenlit");
        });
    }

    /**
     * <b>This host's node mirror, SERVING git and artifacts — before the train</b> (qits-4827). The
     * runner starts it once the target offers release memory, and until it has routed the node to it
     * no command of a release starts there, so the first request would wait without a word. The
     * runner's own {@code nodeMirror} check says how far it is: this asks for one health check per
     * poll and reads the last result, bounded by {@code QITS_EDGE_READY_TIMEOUT}, because the mirror
     * first clones every repository of the platform.
     * <p>
     * A target without release memory is one a person decided about. It is a skip when another target
     * offers some, and a stop when none does: the train would wait for ever.
     */
    public Phase localhostTargetMirrors() {
        return new Phase("target-mirrors",
                "wait for this host's node mirror to serve git and artifacts", ctx -> {
            String id = boot.state.targetId;
            if (id == null) {
                ctx.skip("target-localhost started no runner, so there is no node of this "
                        + "installation's to wait for");
            }
            List<JsonNode> targets = SystemApi.targetsIn(boot.system.targets());
            if (targets.stream().noneMatch(target -> id.equals(Json.text(target, "id"))
                    && offersReleaseMemory(target))) {
                if (targets.stream().anyMatch(PipelinePhases::offersReleaseMemory)) {
                    ctx.skip("target " + targetLabel() + " offers no release memory and another "
                            + "target does: releases run there");
                }
                throw new IllegalStateException("no target offers release memory, so the train's "
                        + "first release would wait for ever. This run changes no setting of a "
                        + "registered target: set it with `qits targets update --target "
                        + targetLabel() + " --release-memory "
                        + TargetSlots.releaseMemoryFor(boot.hostMemory.getAsLong())
                        + "` and rerun");
            }
            // Only a check this phase asked for counts: the last one may be from before a restart.
            java.util.Set<String> asked = new java.util.HashSet<>();
            try {
                ctx.note(Waiter.await(ctx, "the node mirror of target " + targetLabel(),
                        boot.config.edgeReadyTimeout(), boot.config.pollInterval(), () -> {
                    Http.Response check = boot.system.requestHealthCheck(id);
                    if (!check.ok()) {
                        return Waiter.Poll.pending("health check: " + check.describe());
                    }
                    asked.add(Json.text(Json.parse(check.body()), "requestId"));
                    return nodeMirror(boot.system.targetHealth(id), asked);
                }));
            } catch (TimeoutException gaveUp) {
                throw new IllegalStateException(gaveUp.getMessage() + "\nNo release step starts on "
                        + "this host before its mirror serves both. `docker logs` of the container "
                        + "qits-system-runner-mirror-<id> says why it is not ready: it needs its "
                        + "image from the store, and the idp, the git host, qits-events and "
                        + "qits-projects at their public names.\n" + targetEvidence(id));
            }
        });
    }

    private static boolean offersReleaseMemory(JsonNode target) {
        return target.path("releaseMemory").path("total").asInt(0) > 0;
    }

    /**
     * One poll of the target's last health check: done once the runner has routed git and artifacts
     * to its mirror, which it does only while the mirror is healthy and answers for both.
     */
    static Waiter.Poll<String> nodeMirror(Http.Response health, java.util.Set<String> asked) {
        if (!health.ok()) {
            return Waiter.Poll.pending("health: " + health.describe());
        }
        JsonNode last = Json.parse(health.body());
        if (!asked.contains(Json.text(last, "requestId"))) {
            return Waiter.Poll.pending("the runner has not answered this phase's health check yet");
        }
        for (JsonNode check : last.path("checks")) {
            if ("nodeMirror".equals(Json.text(check, "name"))) {
                String detail = Json.text(check, "detail");
                JsonNode data = check.path("data");
                return "mirror".equals(Json.text(data, "routing"))
                        && data.path("artifacts").path("routed").asBoolean(false)
                        ? Waiter.Poll.done(detail, detail) : Waiter.Poll.pending(detail);
            }
        }
        return Waiter.Poll.pending("the health check reports no node mirror");
    }

    /** One poll of the listing: done once OUR target is connected, and not before. */
    static Waiter.Poll<JsonNode> targetConnection(Http.Response listing, String id) {
        if (!listing.ok()) {
            return Waiter.Poll.pending("targets: " + listing.describe());
        }
        Optional<JsonNode> target = SystemApi.targetWithId(listing, id);
        if (target.isEmpty()) {
            return Waiter.Poll.pending("qits-system lists no target " + id);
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
        SystemApi.targetWithId(boot.system.targets(), id).ifPresent(row -> {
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
     * is {@code /git/<project slug>/<repoName>}, and the slug in it is this project's.
     * <p>
     * <b>This phase creates the project when qits-projects holds none of that name</b> (qits-3398).
     * The Java qits-projects created it itself at its first start; the Go service has no such
     * self-seed, so the bootstrap asks its API, with its own bearer ({@code qits:system}). The
     * service mints the id, creates the wrapper repository ({@code qits-qits}) at the git host in
     * the same call and announces {@code ProjectCreated}. A rerun, or a platform whose projects
     * already hold it, finds it in the listing and creates nothing.
     * <p>
     * <b>The service requires a dns record for every new project.</b> This one says that the
     * project's domain, {@code qits.<domain>}, is a CNAME of {@code node.<domain>}: every public
     * name of this platform resolves to the node ({@link PublicIp}).
     * <p>
     * <b>The wrapper is the git host's greenfield one</b>: its main holds the project template, not
     * the wrapper checkout this run reads. {@code git-repos} registers every other repository.
     */
    public Phase qitsProject() {
        return new Phase("qits-project", "the '" + PlatformModel.PROJECT
                + "' project in qits-projects", ctx -> {
            boot.awaitHealth(ctx, "qits-projects at " + boot.projects.base(),
                    boot.projects::health);
            // A listing that failed is no empty platform: creating on it could make a second
            // project of the name.
            Http.Response listing = boot.projects.projects();
            if (!listing.ok()) {
                throw new IllegalStateException("listing the projects at " + boot.projects.base()
                        + " answered " + listing.describe());
            }
            Optional<QitsProject> found = qitsProject(listing);
            QitsProject project;
            if (found.isPresent()) {
                project = found.get();
                ctx.log("  qits-projects already holds the '" + PlatformModel.PROJECT + "' project");
            } else {
                String domain = boot.config.requiredDomain();
                ctx.status("creating the '" + PlatformModel.PROJECT + "' project");
                Http.Response created = boot.projects.createProject(PlatformModel.PROJECT,
                        PlatformModel.PROJECT, PROJECT_DESCRIPTION,
                        projectDnsDomain(domain), PROJECT_DNS_TYPE, projectDnsValue(domain));
                project = createdProject(created).orElseThrow(() -> new IllegalStateException(
                        "creating the '" + PlatformModel.PROJECT + "' project in "
                                + boot.projects.base() + " answered " + created.describe()));
                ctx.log("  created the '" + PlatformModel.PROJECT + "' project and its wrapper");
            }
            // THE SLUG BESIDE THE ID: the git host is asked and pushed to under the slug, while the
            // deployer's manual door keeps the id.
            boot.state.projectId = project.id();
            boot.state.projectSlug = project.slug();
            ctx.log("  project " + PlatformModel.PROJECT + " is " + project.id()
                    + " (slug " + project.slug() + ")");
            ctx.note(project.id());
        });
    }

    /** The description the bootstrap gives the project it creates. */
    static final String PROJECT_DESCRIPTION =
            "The qits repositories themselves, created by the bootstrap.";

    /** The type of the project's dns record: an alias of the node's name. */
    static final String PROJECT_DNS_TYPE = "CNAME";

    /** The project's domain: {@code qits.<domain>}. */
    static String projectDnsDomain(String domain) {
        return PlatformModel.PROJECT + "." + domain;
    }

    /** What the project's domain is an alias of: {@code node.<domain>}, the node's own name. */
    static String projectDnsValue(String domain) {
        return "node." + domain;
    }

    /**
     * The project a create answer names, or none when the create failed. Kept static and pure so
     * the shape of qits-projects' answer is provable without one.
     */
    static Optional<QitsProject> createdProject(Http.Response answer) {
        if (!answer.ok()) {
            return Optional.empty();
        }
        JsonNode project = Json.parse(answer.body()).path("project");
        String id = Json.text(project, "id");
        if (id.isBlank()) {
            return Optional.empty();
        }
        String slug = Json.text(project, "slug");
        return Optional.of(new QitsProject(id, slug.isBlank() ? PlatformModel.PROJECT : slug));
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
            report.add("door:      " + door + "/ — the address of the platform's web app, "
                    + "qits-landing-app. This boot");
            report.add("           does not deploy that app, so nothing answers there yet. Each "
                    + "service answers on a");
            report.add("           name of its own below.");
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
                    + "projects,");
            report.add("           workspaces, artifacts, events, "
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
            if (boot.state.progressMovedTo != null) {
                report.add("progress:  the bootstrap's progress page moved to "
                        + boot.state.progressMovedTo + " at registry-tls-handoff,");
                report.add("           when 443 went to the platform's registry.");
            }
            report.add("registry:  " + registry
                    + " — the platform's OWN images and packages ("
                    + PlatformModel.wireAlias(PlatformModel.ARTIFACTS, env) + ")");
            String stateFile = boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME).toString();
            report.addAll(registryLoginLines(boot.config.idpDialUrl(), registry, env, stateFile));
            report.addAll(registerLines(idp + "/idp/register", door,
                    "https://" + EdgeAddresses.host("public", apex) + "/onboarding",
                    PublicIp.of(boot.config), boot.state.registerToken,
                    boot.state.registerTokenRecorded, stateFile,
                    deviceTokenLines(boot.config.idpDialUrl(), "http://"
                            + PlatformModel.wireAlias("onboarding", env) + ":8080/onboarding", env,
                            stateFile),
                    mintLines(boot.config.idpDialUrl(), env, stateFile)));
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
            // THE TARGET THIS RUN STARTED OR FOUND, by container — the one name a person needs to
            // read its log. It is not a deployment, so nothing else here names it.
            if (boot.state.targetContainer != null) {
                report.add("target:    " + boot.state.targetContainer + " (" + targetLabel()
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
            // type. The address on qits-net is printed beside it, below.
            String githost = "https://" + EdgeAddresses.host("githost", apex);
            report.add("git host:  " + githost + "/git/"
                    + PlatformModel.PROJECT + "/<repo>.git — qits-githost.");
            report.add("           The first segment is the PROJECT (" + PlatformModel.PROJECT
                    + " holds every repository this run seeded)");
            report.add("           and the second is the repository's name. That pair is the only "
                    + "clone url there is:");
            report.add("           /git/<repoId> is the storage scheme, and the git host serves it "
                    + "to its storage client alone.");
            report.add("           EVERY method needs a bearer here, reads included — as on the "
                    + "two registry names.");
            report.add("           Mint one with the credential of the login: lines, which curl asks "
                    + "for, and clone with it:");
            report.add("             curl -u <clientId> " + githost
                    + "/token        (the access_token is in the answer)");
            report.add("             git -c http.extraHeader=\"Authorization: Bearer <token>\" "
                    + "clone \\");
            report.add("               " + githost + "/git/"
                    + PlatformModel.PROJECT + "/qits-qits.git");
            report.add("           The first segment is the SLUG above or the project's id, and "
                    + "both always resolve.");
            report.add("           On qits-net it is " + boot.config.gitHostUrl() + "/"
                    + boot.projectSlug() + "/<repo>.");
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
                    + "qits-release and the platform");
            report.add("           deploys it: the tag fires the release build, the build "
                    + "announces the version, and the");
            report.add("           deployer pulls qits/<app>:<version>. A rerun of this boot "
                    + "restores the last release.");
            report.add("deploy:    a RELEASE deploys — qits-release tags, publishes "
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
            report.add("trial:     while this is a trial, do not merge anything to main of any "
                    + "repository. The next start of");
            report.add("           the bootstrap reads the mains again, and a changed main is "
                    + "another commit to release.");
            report.add("android:   a release of the Android app runs an emulator and needs /dev/kvm "
                    + "on this server, which a");
            report.add("           virtual machine has with nested virtualisation only. Nothing "
                    + "else needs it.");
            report.add("main:      finalized by the release AFTER its deployment lands — "
                    + "qits-release merges the release");
            report.add("           tag back. A direct push needs -o qits.token="
                    + boot.config.pushToken());
            if (boot.config.machineAuth()) {
                report.add("machines:  ENFORCED on release, deployments, artifacts — the idp "
                        + "derives its own issuer from the domain");
                report.add("           the seed services' clients were created at the idp and "
                        + "their secrets recorded");
                report.add("           in qits-deployments' resource registry. Only "
                        + PlatformModel.bootstrapClientId(env) + "'s is in");
                report.add("           " + boot.state.wrapperDir.resolve(".qits-bootstrap.env"));
            } else {
                report.add("machines:  gate OFF (QITS_MACHINE_AUTH=0) — release, deployments "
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
            report.add("images:    phase 1 built qits/workspace-base and qits/workspace");
            report.add("           at the versions qits-workspaces, qits-projects and the train pin,");
            report.add("           and images-publish pushed them; the train's release requests rebuild "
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
     * own gap rather than leaving it to be found (qits-889). The two are not the same gap: the train
     * deploys the first, and nothing in this boot builds the others.
     */
    static List<String> deferredLines() {
        List<String> lines = new ArrayList<>();
        lines.add("deferred:  phase 1 left these to the train, which deployed them:");
        PlatformModel.DEFERRED_TO_PHASE_4.forEach((name, reason) ->
                lines.add("             " + PlatformModel.repo(name) + " — " + reason));
        lines.add("not built: this boot built and deployed none of these:");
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
     * That container was the platform's, not this run's. The bootstrap only made it first — it has
     * to build the seed images before any platform exists — and the container orchestrator used to
     * own the same name, image and state volume from its first deployment on, re-ensuring it onto
     * qits-net for the CI builds that dialled {@code tcp://qits-buildkitd:1234}. It is retired
     * (epic qits-3745) and every release build now runs on a target's own buildkitd, so nothing
     * re-ensures it any more; this phase still leaves the container and
     * {@link Docker#BUILDKIT_STATE_VOLUME} standing, because a rerun's seed builds want its warm
     * cache. Whether a server should reclaim it after the boot is a separate decision.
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
     * images under fixed tags — the {@code qits/build-images/*:latest} step images — so each rebuild leaves its predecessor
     * dangling. But a dangling image carries no record of the tag it used to hold, so nothing here
     * can tell one of ours from one of somebody else's on a shared host, and a blanket prune is a
     * sweep that guesses. Attributed image deletion is each target's own host cleanup, run by its
     * runner on a schedule and driven by qits-orchestrator through qits-system with the platform's
     * pin set in hand (epic qits-3745); it is that component's job and not this one's.
     */
    public Phase teardownBootstrapBuilder() {
        return new Phase("teardown-bootstrap-builder",
                "reclaim the legacy buildx builders and the seed caches", ctx -> {
            if (boot.config.keepBuilder()) {
                ctx.skip("QITS_KEEP_BUILDER=1 — the seed caches stay");
            }
            List<String> reclaimed = new ArrayList<>();
            ctx.log("  " + Docker.BUILDKITD + " stays, and its cache volume with it: a rerun's "
                    + "seed builds want it warm");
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

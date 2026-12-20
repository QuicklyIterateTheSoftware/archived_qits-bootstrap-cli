package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.config.BootstrapConfig;
import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.engine.Phase;
import eu.wohlben.qits.cli.bootstrap.platform.CheckoutProjectSource;
import eu.wohlben.qits.cli.bootstrap.platform.CutoverRules;
import eu.wohlben.qits.cli.bootstrap.platform.EstateFixture;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The plan is built before anything runs, which is what makes "9 of 47" a fact — and the train is
 * planned by its own phase once the checkouts exist. {@link #plan} builds the plan and runs that
 * phase against the estate fixture, so every assertion here sees the whole run.
 */
class BootstrapPlanTest {

    @TempDir
    Path temp;

    /**
     * Every plan is a domain boot: a run without one is refused before the plan is built, so the
     * domain and its address are the fixture's, under whatever the test adds.
     */
    private List<Phase> plan(Map<String, String> env) {
        Map<String, String> withDomain = new java.util.HashMap<>(Map.of(
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7"));
        withDomain.putAll(env);
        return planExactly(withDomain);
    }

    private List<Phase> planExactly(Map<String, String> env) {
        return expandTrain(BootstrapPlan.build(boot(env, EstateFixture.checkouts())));
    }

    private Boot boot(Map<String, String> env, CheckoutProjectSource.Checkouts checkouts) {
        Boot boot = new Boot(TestConfig.from(env), new RunLog(temp.resolve("run.log")));
        boot.deriveEstateFrom(checkouts);
        return boot;
    }

    /** A context that records nothing and hands follow-ups to {@code then}. */
    private static eu.wohlben.qits.cli.bootstrap.engine.PhaseContext context(
            java.util.function.Consumer<List<Phase>> then) {
        return new eu.wohlben.qits.cli.bootstrap.engine.PhaseContext() {
            @Override public void log(String line) { }
            @Override public void status(String status) { }
            @Override public void note(String note) { }
            @Override public void warn(String message) { }
            @Override public void then(List<Phase> followUps) { then.accept(followUps); }
        };
    }

    /** {@code plan-train}, run the way the engine runs it: its follow-ups go in right after it. */
    static List<Phase> expandTrain(List<Phase> phases) {
        List<Phase> expanded = new java.util.ArrayList<>(phases);
        int at = ids(expanded).indexOf("plan-train");
        assertThat(at).as("the plan has a plan-train phase").isNotNegative();
        List<Phase> train = new java.util.ArrayList<>();
        try {
            expanded.get(at).action().run(context(train::addAll));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        expanded.addAll(at + 1, train);
        return List.copyOf(expanded);
    }

    private static List<String> ids(List<Phase> phases) {
        return phases.stream().map(Phase::id).toList();
    }

    @Test
    void aBootstrapFromNothingHasEveryPhaseAndEachOneOnlyOnce() {
        List<Phase> phases = plan(Map.of());

        assertThat(ids(phases)).doesNotHaveDuplicates();
        // The network is joined second, right after the daemon is proved reachable and before the
        // first address is dialled: every address this CLI uses is a wire alias on qits-net.
        // The wrapper comes before the sources because the sources are read out of it, and a cold
        // machine has none: that phase clones it from the org.
        // THE HOST RULE IS THIRD, before anything can dial a platform name: every *.localhost
        // name resolves to ::1 and the swarm ingress mesh serves IPv4 only, so a client that meets
        // the landmine hangs rather than failing over.
        assertThat(ids(phases)).startsWith("preflight", "network", "ipv6-loopback", "host-oom",
                "host-bbr", "bootstrap-ingress-prepare", "bootstrap-ingress", "wrapper", "sources",
                "recorded-state", "android-signing-key-check", "seed-golden-masters", "seed-pacts",
                "maven-seed");
        // The repositories are created before the train is planned, and every push it plans comes
        // before every replay and every deploy.
        assertThat(ids(phases)).containsSubsequence(
                "git-repos", "target-connected", "plan-train", "push-oci", "push-spa-idp",
                "release-eventstream", "deploy-idp");
        // qits-network-access is built and seed-deployed, and the host joins its private network
        // once, between the target's declaration and its runner (qits-2830). The registry's seed
        // deploy and the two proofs follow the join (qits-3273).
        assertThat(ids(phases)).containsSubsequence("seed-image-network-access-goservice",
                "seed-deploy-network-access-goservice", "target-localhost", "host-join",
                "seed-deploy-artifacts-goservice", "registry-tunnel", "names-ready", "target-runner",
                "target-connected");
        // qits-gateway is built after qits-network-access and seed-deployed right after it, so
        // host-join finds the tunnel's holder up whichever of the two holds it (qits-3284).
        assertThat(ids(phases)).containsSubsequence("seed-image-network-access-goservice",
                "seed-image-gateway", "seed-deploy-network-access-goservice", "seed-deploy-gateway",
                "host-join");
        // No edge is built or deployed (qits-3273).
        assertThat(ids(phases)).noneMatch(id -> id.equals("seed-image-edge")
                || id.equals("seed-deploy-edge") || id.equals("deploy-edge")
                || id.equals("edge-cert") || id.equals("certificates-writer"));
        assertThat(ids(phases)).endsWith("deploy-deployments", "summary",
                "teardown-bootstrap-builder");
        assertThat(phases).allSatisfy(phase -> assertThat(phase.title()).isNotBlank());
    }

    /**
     * <b>Each protocol jar lands immediately before the image that compiles against it, and
     * nowhere on a warm rerun.</b> qits-system pins the target runner's contract as a released
     * coordinate, so its image build does not resolve until the jar is in the file repository; a
     * run that builds no image seeds none. The CI runner's contract is gone with the CI runner
     * (qits-1547), and qits-ci's daemon contract with qits-ci (qits-4058).
     */
    @Test
    void theProtocolJarsAreSeededImmediatelyBeforeTheImagesThatCompileAgainstThem() {
        List<String> ids = ids(plan(Map.of()));

        int system = ids.indexOf("seed-image-system");
        assertThat(ids.get(system - 1)).isEqualTo("seed-qits-system-runner-protocol");
        assertThat(ids).containsSubsequence("maven-seed", "seed-qits-system-runner-protocol");
        assertThat(ids).doesNotContain("seed-qits-ci-runner-protocol",
                "seed-qits-ci-daemon-protocol", "seed-image-ci");

        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1")))).doesNotContain(
                "seed-qits-system-runner-protocol");
    }

    /**
     * <b>The golden masters and the runner library land before every build that resolves them</b>
     * (qits-1547): after maven-seed, whose containers-driver the runner build reads, before
     * qits-system's protocol seed and seed image, and long before the runner's native build.
     * Neither runs on a warm rerun, which builds nothing.
     */
    @Test
    void theRunnerLibraryIsSeededBeforeQitsSystemAndItsRunnerAreBuilt() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("seed-golden-masters", "maven-seed",
                "seed-qits-runner", "seed-qits-system-runner-protocol", "seed-image-system",
                "musl-builder", "system-runner-image");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .doesNotContain("seed-golden-masters", "seed-qits-runner");
    }

    /**
     * <b>The contract jars are in the file repository before ANYTHING is built</b> (qits-889):
     * the seed images pin pacts and qits-idp's golden masters, and maven-seed
     * builds two contracts kits that compile against golden masters. Neither phase needs a server,
     * so both precede everything of the platform; the store gets them from store-seed.
     */
    @Test
    void theContractJarsAreInTheFileRepositoryBeforeTheFirstBuild() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("sources", "seed-golden-masters", "seed-pacts",
                "maven-seed", "seed-image-artifacts-goservice");
        assertThat(ids).doesNotContain("publish-golden-masters", "publish-pacts");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .doesNotContain("seed-pacts", "seed-golden-masters");
    }

    /**
     * <b>The @qits npm packages are built before the first image that carries a client</b>
     * (qits-889): the mirror is the first, and every one of the nine builds its client against the
     * qits-npm-seed tarballs in its own seed-image phase. A warm rerun builds no client and so no
     * package.
     */
    @Test
    void theNpmPackagesAreBuiltBeforeTheFirstSeedClient() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("sources", "maven-seed", "seed-npm-packages",
                "seed-image-artifacts-goservice");
        for (String client : eu.wohlben.qits.cli.bootstrap.platform.PlatformModel.seedClients()) {
            assertThat(ids.indexOf("seed-npm-packages"))
                    .isLessThan(ids.indexOf("seed-image-" + client));
        }
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1")))).doesNotContain("seed-npm-packages");
    }

    /**
     * <b>Every compile-scoped coordinate a seed image takes from another repository's release lands
     * before that image</b> (qits-889): qits-system's two daemon contracts. The Go qits-projects
     * (qits-3398) compiles against no daemon contract, so qits-projects-daemon-protocol is seeded
     * for nobody. qits-ci's pin of the {@code qits} binary and its daemon contract went with it
     * (qits-4058).
     */
    @Test
    void theDaemonContractsTheSeedImagesCompileAgainstLandBeforeThem() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).doesNotContain("seed-qits-platform-access-cli-binary",
                "seed-qits-ci-daemon-protocol", "seed-image-ci");
        assertThat(ids).containsSubsequence("seed-image-projects-goservice",
                "seed-qits-workspace-daemon-protocol", "seed-qits-system-runner-protocol",
                "seed-image-system");
        assertThat(ids).doesNotContain("seed-qits-projects-daemon-protocol", "seed-image-projects");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1")))).doesNotContain(
                "seed-qits-workspace-daemon-protocol", "seed-qits-platform-access-cli-binary",
                "seed-image-projects-goservice");
    }

    /**
     * <b>NO PHASE BEFORE seed-idp TALKS TO A STORE OR A MIRROR</b> (qits-889). Nothing in phase 1
     * publishes, and no store or mirror is started by hand: the seed builds resolve from the
     * qits-maven-seed file repository and upstream. The two fixed-commit npm publishes are gone
     * with it — no lockfile at any pin resolves {@code 0.0.x} of either package.
     */
    @Test
    void noPhaseBeforeTheIdpPublishesOrStartsAStore() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));
            List<String> beforeIdp = ids.subList(0, ids.indexOf("seed-idp"));

            assertThat(beforeIdp).noneMatch(id -> id.startsWith("publish-"));
            assertThat(beforeIdp).doesNotContain("seed-artifacts", "seed-mirror", "store-seed",
                    "images-publish", "seed-images-publish", "daemon-publish");
            assertThat(ids).doesNotContain("seed-artifacts", "seed-mirror", "publish-ui-components",
                    "publish-angular", "publish-golden-masters");
            assertThat(ids).noneMatch(id -> id.matches("publish-qits-(userflows|coding-agents|"
                    + "auth-core|registries-oci|eventstream|githost-events|containers-driver|"
                    + "containers-client|runner)"));
        }
    }

    /**
     * <b>store-seed fills the store once, after the idp and the stack, and is the first publish
     * of the boot</b>: after register-token — the seed stack is healthy and the idp answers, so the
     * publishing credential can be commissioned — and before images-publish, inside the publish
     * half that publish-credential-release closes. In both arms: a warm rerun uploads what the
     * volume still holds that the store lacks.
     */
    @Test
    void theStoreIsSeededAfterTheIdpAndBeforeTheImagesArePublished() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));

            assertThat(ids).containsSubsequence("seed-idp", "seed-stack", "seed-health",
                    "register-token", "store-seed", "registry-ready", "images-publish",
                    "seed-images-publish", "daemon-publish", "publish-credential-release");
            assertThat(ids.get(ids.indexOf("images-publish") - 1)).isEqualTo("registry-ready");
            assertThat(ids.get(ids.indexOf("registry-ready") - 1)).isEqualTo("docker-anchor");
            assertThat(ids.get(ids.indexOf("docker-anchor") - 1)).isEqualTo("dns-records");
            assertThat(ids.get(ids.indexOf("dns-records") - 1)).isEqualTo("store-seed");
        }
    }

    /**
     * <b>NO IMAGE IS PUSHED BEFORE THE REGISTRY NAME ANSWERS OVER A CERTIFICATE THIS HOST TRUSTS —
     * in both arms</b> (owner ruling 2026-11-05; since qits-3273 that may be the temporary
     * certificate, signed by the platform CA that docker-anchor gave the docker daemon). Both
     * pushing phases sit after {@code registry-ready}; so does every seed deploy, whose pull goes
     * through the same name. The seed registry holds 443 from its first start: the handoff is the
     * phase straight before the seed stack.
     */
    @Test
    void noPushPhaseRunsBeforeTheRegistryCertificateIsProven() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));

            assertThat(ids.stream().filter("registry-ready"::equals)).hasSize(1);
            int proven = ids.indexOf("registry-ready");
            for (String push : List.of("images-publish", "seed-images-publish")) {
                assertThat(ids.indexOf(push)).as(push).isGreaterThan(proven);
            }
            assertThat(ids.stream().filter(id -> id.startsWith("seed-deploy-")))
                    .allSatisfy(id -> assertThat(ids.indexOf(id)).as(id).isGreaterThan(proven));
            assertThat(ids).containsSubsequence("seed-tls", "registry-tls-handoff", "seed-stack",
                    "seed-health", "docker-anchor", "registry-ready", "images-publish",
                    "seed-images-publish", "seed-deploy-idp", "seed-deploy-artifacts-goservice",
                    "registry-tunnel", "names-ready");
            assertThat(ids.get(ids.indexOf("seed-stack") - 1)).isEqualTo("registry-tls-handoff");
            // The registry's proof is names-ready's, narrowed: it comes before every push, and the
            // full gate stays where the target needs it.
            assertThat(proven).isLessThan(ids.indexOf("names-ready"));
        }
    }

    /**
     * <b>The registry's record is listed in the zone before anything looks the name up</b>
     * (qits-2293), in both arms: {@code dns-records} reads the Hetzner zone and resolves nothing,
     * and {@code registry-ready} — the first phase to dial {@code registry.qits.<domain>} — follows
     * it with only docker-anchor between them, which dials qits-certificates by its alias. So the
     * first lookup finds the record instead of caching NXDOMAIN.
     */
    @Test
    void theRegistryRecordIsListedBeforeTheRegistryNameIsDialled() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));

            assertThat(ids.stream().filter("dns-records"::equals)).hasSize(1);
            assertThat(ids.subList(ids.indexOf("dns-records"), ids.indexOf("dns-records") + 3))
                    .containsExactly("dns-records", "docker-anchor", "registry-ready");
            assertThat(ids).containsSubsequence("seed-stack", "seed-health", "dns-records",
                    "registry-ready", "images-publish", "names-ready");
        }
    }

    /**
     * The target's runner image is built straight after the musl builder image — it is compiled
     * in it — and before the seed stack, so it exists by the time it is started. The ci-slot image
     * every run executes in is a step image built before both. No qits-ci-daemon is built
     * (qits-4058).
     */
    @Test
    void theRunnerImageIsBuiltOnTheDaemonsToolchainBeforeTheStack() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids.get(ids.indexOf("musl-builder") + 1)).isEqualTo("system-runner-image");
        assertThat(ids).containsSubsequence("step-image-ci-slot", "seed-toolchain", "musl-builder",
                "system-runner-image", "seed-stack");
        assertThat(ids).doesNotContain("runner-image", "ci-daemon");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .doesNotContain("system-runner-image", "step-image-ci-slot", "musl-builder");
    }

    /**
     * <b>qits-maintenance and qits-release are seeded, and the image every qits-release step runs
     * in is built from two of the seed's own builds</b> (qits-4061): the seed qits-release image
     * and ci-slot, before it. It is pushed with the step images, so after the stack is healthy.
     */
    @Test
    void theReleaseServiceAndItsToolsImageAreSeeded() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("seed-image-maintenance-goservice", "seed-image-release",
                "step-image-ci-slot", "step-image-release-tools", "seed-stack", "images-publish");
        assertThat(ids).containsSubsequence("target-connected", "seed-deploy-maintenance-goservice",
                "seed-deploy-release", "plan-train");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .doesNotContain("step-image-release-tools", "seed-image-release")
                .contains("seed-deploy-release");
    }

    /**
     * <b>The images go into the store after the seed stack is healthy and before the publishing
     * credential is handed back — in both arms.</b> The push goes through the edge, it presents
     * that credential, and qits-ci refuses a run whose step image the store cannot pin.
     */
    @Test
    void theImagesArePushedBetweenTheStackAndTheCredentialsReturn() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));

            assertThat(ids).containsSubsequence("seed-stack", "seed-health", "register-token",
                    "registry-ready", "images-publish", "seed-images-publish", "daemon-publish",
                    "publish-credential-release", "qits-project");
            assertThat(ids.subList(ids.indexOf("images-publish"),
                    ids.indexOf("images-publish") + 3)).containsExactly(
                    "images-publish", "seed-images-publish", "daemon-publish");
        }
    }

    /**
     * <b>THE TARGET IS STARTED AND CONNECTED BEFORE THE FIRST RUN IS ASKED FOR — in both arms.</b>
     * Every CI run is a lease on a qits-system target (qits-1547), so a release replay with no
     * target queues until its wait gives up. After the seed deploys, qits-system's among them,
     * because the target registers with the qits-system the platform runs in steady state; and it
     * is a container, never a deployment, so nothing in the plan deploys one — or takes it down
     * again. The CI runner's pair and the workspaces runner's are both gone.
     */
    @Test
    void theTargetIsStartedAndConnectedBeforeTheFirstRun() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));

            assertThat(ids).containsSubsequence("seed-health", "images-publish",
                    "publish-credential-release", "qits-project", "git-repos",
                    "seed-deploy-system", "target-localhost", "host-join", "seed-deploy-artifacts-goservice",
                    "registry-tunnel", "names-ready", "target-runner", "target-connected",
                    "plan-train");
            // The host joins the private network between the declaration and the runner's start
            // (qits-2830); the registry's seed deploy frees 443 and the platform's names are
            // proved through the tunnel right before the runner dials them (qits-3273).
            int target = ids.indexOf("target-localhost");
            assertThat(ids.subList(target - 1, target + 11)).containsExactly(
                    "seed-deploy-gateway", "target-localhost", "host-join", "seed-deploy-artifacts-goservice",
                    "registry-tunnel", "names-ready", "target-runner", "target-connected",
                    // What the train needs, after the registry and the target (qits-4061).
                    "seed-deploy-maintenance-goservice", "seed-deploy-release",
                    // The Android signing key, once qits-release answers (qits-2397).
                    "android-signing-key", "plan-train");
            assertThat(ids.stream().filter(id -> id.startsWith("target-"))).hasSize(3);
            assertThat(ids).doesNotContain("runner-localhost", "runner-connected",
                    "workspaces-runner-localhost", "workspaces-runner-connected");
            assertThat(ids).noneMatch(id -> id.contains("decommission"));
        }
    }

    /**
     * <b>THE HOST JOINS ITS OWN PRIVATE NETWORK BEFORE ANYTHING PULLS FROM A PRIVATE NAME</b>
     * (qits-2830), in both arms:
     * <ul>
     *   <li>qits-network-access and qits-gateway are seed-deployed while the seed registry still
     *       serves its name publicly;
     *   <li>{@code host-join} is after {@code target-localhost}, which settles the target id it
     *       joins as, and before the registry's own seed deploy, whose twin held 443 until then
     *       (qits-3273);
     *   <li>and before {@code target-runner} — whose warm-rerun pull is a host pull of the private
     *       registry — and before {@code plan-train}, whose deploys all are.
     * </ul>
     */
    @Test
    void theHostJoinsAfterTheTargetAndBeforeAnyPrivatePull() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));

            int networkAccess = ids.indexOf("seed-deploy-network-access-goservice");
            assertThat(networkAccess).isNotNegative();
            // The gateway straight after the peers' source (qits-3284).
            assertThat(ids.get(networkAccess + 1)).isEqualTo("seed-deploy-gateway");
            int join = ids.indexOf("host-join");
            assertThat(join).isGreaterThan(ids.indexOf("target-localhost"))
                    .isLessThan(ids.indexOf("seed-deploy-artifacts-goservice"))
                    .isLessThan(ids.indexOf("registry-tunnel"))
                    .isLessThan(ids.indexOf("names-ready"))
                    .isLessThan(ids.indexOf("target-runner"))
                    .isLessThan(ids.indexOf("target-connected"))
                    .isLessThan(ids.indexOf("plan-train"));
            assertThat(ids.stream().filter("host-join"::equals)).hasSize(1);
        }
        // The train's every deploy pulls from the private registry: all of them after the join.
        List<String> trained = ids(plan(Map.of()));
        int join = trained.indexOf("host-join");
        assertThat(trained.stream().filter(id -> id.startsWith("deploy-")))
                .isNotEmpty()
                .allSatisfy(id -> assertThat(trained.indexOf(id)).as(id).isGreaterThan(join));
    }

    /**
     * <b>THE OWNER'S FOUR STEPS, in both arms.</b> Everything the platform needs is built locally
     * first; then the platform comes up as it runs in steady state — the seed images put live by
     * the deployer at their release tag, the registry last of them, after the host has joined;
     * then this host's target; and only then the first build, the release replays and
     * the train.
     * <ul>
     *   <li>The project, the repositories and the platform environment are all before the first
     *       seed deploy: the spec is read name-addressed at the tag, and the manual door deploys
     *       nothing without a designated environment.
     *   <li>The seed images are in the store before the publishing credential goes back — and so
     *       before the first deploy that pulls one.
     *   <li>The deployer is not seed-deployed: its self-update stays last of the train.
     * </ul>
     */
    @Test
    void theSeedImagesAreDeployedAfterTheRepositoriesAndBeforeTheTargetAndTheFirstBuild() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));

            List<String> seedDeploys = ids.stream().filter(id -> id.startsWith("seed-deploy-"))
                    .toList();
            assertThat(seedDeploys).containsExactly("seed-deploy-idp", "seed-deploy-certificates-goservice",
                    "seed-deploy-projects-goservice", "seed-deploy-workspaces-goservice", "seed-deploy-events-goservice",
                    "seed-deploy-dns", "seed-deploy-githost-goservice",
                    "seed-deploy-containers", "seed-deploy-system",
                    "seed-deploy-network-access-goservice", "seed-deploy-gateway", "seed-deploy-artifacts-goservice",
                    "seed-deploy-maintenance-goservice", "seed-deploy-release");
            // Contiguous but the last three: nothing builds, publishes or pushes in the middle of
            // step two. The registry's waits for the host's join (qits-3273); qits-maintenance's
            // and qits-release's for the target (qits-4061).
            int first = ids.indexOf("seed-deploy-idp");
            assertThat(ids.subList(first, first + seedDeploys.size() - 3))
                    .isEqualTo(seedDeploys.subList(0, seedDeploys.size() - 3));
            assertThat(ids).containsSubsequence("seed-deploy-gateway", "target-localhost",
                    "host-join", "seed-deploy-artifacts-goservice");
            assertThat(ids).containsSubsequence("seed-images-publish",
                    "publish-credential-release", "qits-project", "git-repos", "environment",
                    "deployment-settings", "seed-deploy-idp");
            // THE SETTINGS ARE THE LAST THING BEFORE THE FIRST DEPLOYMENT: every seed deploy — the
            // certificates writer's ACME rows above all — reads its environment from them, and the
            // environment reconcile before them is what proves the deployer answers writes.
            assertThat(ids.get(first - 1)).isEqualTo("deployment-settings");
            assertThat(ids.get(first - 2)).isEqualTo("environment");
            assertThat(ids.stream().filter("deployment-settings"::equals)).hasSize(1);
            assertThat(ids).containsSubsequence("target-localhost", "seed-deploy-artifacts-goservice",
                    "names-ready", "target-connected", "plan-train", "push-integrations-angular",
                    "release-integrations-angular", "deploy-idp", "deploy-certificates-goservice",
                    "deploy-deployments", "summary");
            assertThat(ids).doesNotContain("deploy-edge");
            assertThat(ids).doesNotContain("seed-deploy-deployments",
                    "seed-deploy-oci-postgresql");
            // The environment is reconciled once, before the first deployment of either kind.
            assertThat(ids.stream().filter("environment"::equals)).hasSize(1);
        }
    }

    @Test
    void theSeedOrderIsTheOneTheDependenciesForce() {
        List<String> ids = ids(plan(Map.of()));

        // maven-seed fills the file repository every seed image resolves from, so every image is
        // after it — in the order the libraries' consumers force, not one a store would.
        assertThat(ids).containsSubsequence("maven-seed",
                "seed-image-artifacts-goservice", "seed-image-githost-goservice", "seed-image-oci-postgresql",
                "seed-image-events-goservice", "seed-postgres", "seed-qits-runner",
                "seed-image-deployments", "seed-image-idp",
                "seed-image-containers", "seed-image-projects-goservice",
                "seed-qits-workspace-daemon-protocol", "seed-qits-system-runner-protocol", "seed-image-system", "step-image-ci-base",
                "step-image-ci-slot", "seed-toolchain", "musl-builder", "system-runner-image");
        // The system image consumes the jars maven-seed builds, and the store holds them by then,
        // from store-seed. No qits-ci image (qits-4058).
        assertThat(ids).containsSubsequence("maven-seed", "seed-image-system", "store-seed",
                "deploy-projects-goservice");
        assertThat(ids).doesNotContain("seed-image-ci", "ci-daemon", "seed-deploy-ci");
        assertThat(ids).containsSubsequence("store-seed", "deploy-githost-goservice");
        // No edge image: the edge is retired (qits-3273).
        assertThat(ids).doesNotContain("seed-image-edge");
        // AND THE IDENTITY ORDER INSIDE IT. The seed services' clients are created against a
        // running idp, so the idp comes up alone between the bootstrap's own pair and the five it
        // makes — and compose-file is BELOW all three, because the secrets it renders do not exist
        // until the idp has issued them.
        assertThat(ids).containsSubsequence("system-runner-image", "idp-bootstrap-client", "seed-idp",
                "idp-clients", "compose-file", "seed-stack", "seed-health",
                "register-token");
        // The deployer's extras file and the two phases that moved it into qits-configuration are
        // gone with that service (qits-765): the settings go to the deployer's own store.
        assertThat(ids).doesNotContain("pd-extras", "configuration-import", "configuration-flip",
                "seed-image-configuration", "seed-deploy-configuration", "deploy-configuration");
        assertThat(ids).containsSubsequence("system-runner-image", "seed-health", "deployment-settings");
        // The phase that wrote a secret per client into the generated files is gone outright.
        assertThat(ids).doesNotContain("idp-secrets");
        // postgres before every file that addresses it: the deployer refuses to boot without the
        // database, and seed-stack is what starts the deployer.
        // postgres before seed-idp too, and for two reasons at once: the idp refuses to boot
        // without its database, and idp-clients records every issued secret in the deployer's
        // registry on that same server.
        assertThat(ids).containsSubsequence("seed-image-oci-postgresql", "seed-postgres",
                "idp-bootstrap-client", "seed-idp", "idp-clients", "compose-file",
                "seed-stack");
        // The git host is in the seed stack rather than started by hand: nothing needs it before
        // compose brings it up, and git-repos — the first phase that PUTs against it — is after
        // the health wait.
        assertThat(ids).containsSubsequence("seed-image-githost-goservice", "seed-stack", "seed-health",
                "git-repos");
        // The retired pair is built by nothing: one component replaced both.
        assertThat(ids).doesNotContain("seed-image-cd", "seed-image-serviceregistry");
    }

    /**
     * <b>Every deploy is its own phase, after every replay, in an order every cutover rule
     * holds.</b> The order itself is {@code BootOrderEstateTest}'s and {@code CutoverRulesTest}'s;
     * this is the plan carrying it out: each {@link CutoverRules} pair and each RUNTIME edge among
     * the deploys (the idp's {@code idp:client}) puts its two phases in that order.
     */
    @Test
    void everyDeployableIsItsOwnPhaseInTheOrderTheTrainRunsIn() {
        List<String> ids = ids(plan(Map.of()));
        List<String> deploys = EstateFixture.estate().deploys();

        assertThat(ids.stream().filter(id -> id.startsWith("deploy-")).toList())
                .containsExactlyElementsOf(deploys.stream().map(name -> "deploy-" + name).toList());
        for (CutoverRules.Rule rule : CutoverRules.expand(CutoverRules.RULES,
                new java.util.LinkedHashSet<>(deploys))) {
            assertThat(ids.indexOf("deploy-" + rule.before()))
                    .as("%s before %s: %s", rule.before(), rule.after(), rule.reason())
                    .isLessThan(ids.indexOf("deploy-" + rule.after()));
        }
        for (String name : deploys) {
            if (!name.equals("idp") && !name.equals("observability")) {
                assertThat(ids.indexOf("deploy-idp")).as("%s declares idp:client", name)
                        .isLessThan(ids.indexOf("deploy-" + name));
            }
        }
        // Every replay before the first deploy: a deployable's build pins what they publish.
        int lastReplay = -1;
        for (int i = 0; i < ids.size(); i++) {
            if (ids.get(i).startsWith("release-")) {
                lastReplay = i;
            }
        }
        assertThat(lastReplay).isLessThan(ids.indexOf("deploy-" + deploys.getFirst()));
        assertThat(ids).doesNotContain("deploy-cd", "deploy-serviceregistry");
        // qits-network-access is seed-deployed (qits-2830) and, like every seed service, deployed
        // again in the train from its release run's image — after the idp, whose client it holds.
        assertThat(ids).containsSubsequence("seed-deploy-network-access-goservice", "host-join", "deploy-idp",
                "deploy-network-access-goservice");
        // The same for qits-gateway (qits-3284) and qits-dns (qits-3256, D6). qits-public is a
        // train deploy only: no service the boot brings up claims a path on it.
        assertThat(ids).containsSubsequence("seed-deploy-gateway", "host-join", "deploy-idp",
                "deploy-gateway");
        assertThat(ids).containsSubsequence("seed-image-dns", "seed-deploy-events-goservice",
                "seed-deploy-dns", "deploy-idp", "deploy-dns");
        assertThat(ids).contains("deploy-public")
                .doesNotContain("seed-deploy-public", "seed-image-public");
        // qits-dns answers the tunnel view before the host joins, and the rows that configure it
        // are written before any seed deploy reads them.
        assertThat(ids.indexOf("seed-deploy-dns")).isLessThan(ids.indexOf("host-join"))
                .isGreaterThan(ids.indexOf("deployment-settings"));
        // postgres is the seed database, never a train phase: re-reading its spec from qits-githost
        // (whose storage is postgres) is a circular dependency that crash-loops it.
        assertThat(ids).doesNotContain("deploy-oci-postgresql");
        // Pre-rename spellings deploy nothing and would push to repositories nobody reads.
        assertThat(ids).doesNotContain("deploy-platform-idp", "deploy-platform-deployments",
                "deploy-platform-artifacts", "deploy-platform-docs");
    }

    /**
     * <b>A dependency cycle fails {@code plan-train}, naming both members, before any train phase
     * runs.</b> Two repositories that pin each other's gitlinks cannot be ordered, and breaking the
     * cycle is a person's decision, not the boot's.
     */
    @Test
    void aGitlinkCycleFailsTheTrainPlanNamingBoth() throws Exception {
        Path estate = temp.resolve("estate");
        java.nio.file.Files.createDirectories(estate);
        java.nio.file.Files.writeString(estate.resolve(".gitmodules.fixture"), """
                [submodule "qits-a-javalib"]
                \tpath = components/a/qits-a-javalib
                \turl = ../qits-a-javalib.git
                [submodule "qits-b-javalib"]
                \tpath = components/b/qits-b-javalib
                \turl = ../qits-b-javalib.git
                """);
        for (String[] pair : new String[][] {{"qits-a-javalib", "qits-b-javalib"},
                {"qits-b-javalib", "qits-a-javalib"}}) {
            Path files = estate.resolve(pair[0]).resolve("files");
            java.nio.file.Files.createDirectories(files);
            java.nio.file.Files.writeString(files.resolve(".gitmodules.fixture"),
                    "[submodule \"" + pair[1] + "\"]\n\tpath = " + pair[1] + "\n\turl = ../"
                            + pair[1] + ".git\n");
            java.nio.file.Files.writeString(estate.resolve(pair[0]).resolve("gitlinks"),
                    pair[1] + " 0123456789abcdef0123456789abcdef01234567\n");
        }
        List<Phase> phases = BootstrapPlan.build(boot(withDomain(Map.of()),
                CheckoutProjectSource.Checkouts.fixture(estate)));
        Phase planTrain = phases.stream().filter(p -> p.id().equals("plan-train")).findFirst()
                .orElseThrow();

        assertThatThrownBy(() -> planTrain.action().run(context(followUps -> {
            throw new AssertionError("a cycle plans no train phase");
        })))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("dependency cycle: qits-a-javalib, qits-b-javalib");
    }

    private static Map<String, String> withDomain(Map<String, String> env) {
        Map<String, String> withDomain = new java.util.HashMap<>(Map.of(
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7"));
        withDomain.putAll(env);
        return withDomain;
    }

    /**
     * <b>WHERE THE PUBLIC CLONE URL COMES INTO EXISTENCE, and it is before the first push rather
     * than forty phases into the deploy train.</b> qits-projects is a seed service, so the project
     * is read and every (storage id, name) pair is registered while the bares are being made — and
     * every push of the run is then name-addressed.
     * <ul>
     *   <li><b>{@code qits-project} before {@code git-repos}</b>: a repository is registered under
     *       a project, so the project has to be there before the first one is created.
     *   <li><b>Both before every push</b>, which is what puts {@code projectId} and {@code repoName}
     *       on each push's event.
     *   <li><b>Both long before qits-githost's own deployment</b>, which closes the
     *       id-addressed scheme to qits-projects' client alone. The lifecycle PUTs are the only
     *       thing this run addresses that way, and they are all above that cutover.
     * </ul>
     */
    @Test
    void theRepositoriesAreRegisteredBeforeTheyArePushedTo() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("qits-project", "git-repos", "plan-train");
        // And the whole train that follows pushes through the address it created: every push,
        // replay and deploy is planned after git-repos.
        int gitRepos = ids.indexOf("git-repos");
        assertThat(ids).filteredOn(id -> id.startsWith("push-") || id.startsWith("release-")
                        || id.startsWith("deploy-"))
                .isNotEmpty()
                .allSatisfy(id -> assertThat(ids.indexOf(id)).as(id).isGreaterThan(gitRepos));
        // The phase that used to hang off qits-projects' deployment is gone with the wait it was:
        // the alias table answers from the seed on.
        assertThat(ids).doesNotContain("register-repos");
    }

    /** A warm rerun registers too: the alias table is asserted on every boot, never assumed. */
    @Test
    void aWarmRerunStillRegistersTheRepositories() {
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .containsSubsequence("qits-project", "git-repos", "deploy-projects-goservice");
    }

    /** A warm rerun writes the settings too: a PUT is an upsert, and a rerun asserts them. */
    @Test
    void aWarmRerunStillWritesTheSettings() {
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .containsSubsequence("environment", "deployment-settings", "seed-deploy-idp");
    }

    @Test
    void theReleasesTheWrapperBuildsInstallAreReplayedBeforeTheTrainDeploysAnything() {
        List<String> ids = ids(plan(Map.of()));

        // Each pair is a manifest edge: ui-components' package.json pins @qits/angular, and
        // eventstream's pom pins qits-db-core from the Quarkus integration release. Every replay
        // follows every push and precedes every deploy.
        assertThat(ids).containsSubsequence("push-integrations-angular",
                "release-integrations-angular", "deploy-idp");
        assertThat(ids).containsSubsequence("release-integrations-quarkus",
                "release-eventstream", "deploy-idp");
    }

    /**
     * The image publishers, and the one order among them that is not a preference: the workspace
     * base's replay is what puts qits/workspace-base in the registry, and both daemon builds PULL
     * it at a pinned version. Replaying a daemon first builds against a tag nothing has pushed.
     * <p>
     * The editor is one link further down the same chain — its Dockerfile is
     * {@code FROM ${WORKSPACE_IMAGE}} with a committed qits/workspace pin — but nothing pins the
     * editor's own image, so it is pushed and never replayed.
     */
    @Test
    void theWorkspaceBaseIsReplayedBeforeEverythingThatLayersOnIt() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("release-oci-workspace", "release-workspace-daemon");
        assertThat(ids).containsSubsequence("release-oci-workspace", "release-projects-daemon");
        assertThat(ids).doesNotContain("release-oci-workspace-editor");
        assertThat(ids).contains("push-oci-workspace-editor");
        // Still before the deployables: the workspaces service and qits-projects pin these images,
        // and a pin with nothing behind it fails at the first workspace launch rather than at
        // deploy.
        assertThat(ids).containsSubsequence("release-projects-daemon",
                "deploy-workspaces-goservice");
    }

    /**
     * The register token is minted at the first point the idp answers, and on every path. The row
     * it writes is in postgres, so it outlives the redeploys that follow — there is nothing to be
     * gained by waiting for them, and a warm rerun deserves the same first account as a bootstrap
     * from nothing.
     */
    @Test
    void theRegisterTokenIsMintedAsSoonAsTheIdpAnswers() {
        assertThat(ids(plan(Map.of()))).containsSubsequence("seed-health", "register-token",
                "git-repos");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1")))).contains("register-token");
    }

    /**
     * <b>The publishing identity goes back immediately after the last publish.</b> Only CI may
     * publish to qits-artifacts (user ruling 2026-09-13); the bootstrap holds the one exception and
     * holds it for minutes. The daemon binary is the last thing this program publishes, so the
     * hand-back sits directly behind it — everything below is a push, a deployment or a read. On
     * both paths, because {@code --skip-build} still publishes the daemon.
     */
    @Test
    void thePublishingCredentialIsHandedBackTheMomentTheLastPublishIsDone() {
        assertThat(ids(plan(Map.of())))
                .containsSubsequence("daemon-publish", "publish-credential-release", "git-repos");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .containsSubsequence("daemon-publish", "publish-credential-release");
        // Directly behind it: a phase in between would be one more phase that can fail and leave a
        // publishing credential standing.
        List<String> ids = ids(plan(Map.of()));
        assertThat(ids.get(ids.indexOf("daemon-publish") + 1))
                .isEqualTo("publish-credential-release");
    }

    /**
     * <b>What the domain brings, and where it has to sit</b> (qits-3273). The DNS-01 secret goes
     * before the stack file that mounts it: the seed qits-certificates alone calls Hetzner
     * directly; the deployed one goes through qits-egress, whose token is a deployer setting. The
     * seed TLS volume is given to the services' user before the stack starts. There is no
     * placeholder certificate and no ACME phase: qits-certificates serves its temporary
     * certificate at once and orders the real one over DNS-01, so no listener, and no port 80, has
     * to reach this host for it.
     */
    @Test
    void theDomainAddsTheSecretAndQitsCertificatesOwnsIssuance() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("idp-clients", "acme-dns-secret", "compose-file",
                "seed-tls", "registry-tls-handoff", "seed-stack", "seed-health");
        assertThat(ids.get(ids.indexOf("compose-file") - 1)).isEqualTo("acme-dns-secret");
        assertThat(ids).doesNotContain("dns-zone", "edge-acme", "edge-cert", "edge-dns-secret",
                "edge-tls-handoff");
    }

    /**
     * <b>There is no plan without a domain.</b> The command refuses such a run before it builds
     * one; a caller that got ahead of the refusal is told the refusal's own words rather than
     * handed a plan with the domain's phases quietly missing.
     */
    @Test
    void thereIsNoPlanWithoutADomain() {
        assertThatThrownBy(() -> planExactly(Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QITS_DOMAIN");
        // The nameserver is retired outright: no seed image and no deployment.
        assertThat(ids(plan(Map.of())))
                .doesNotContain("seed-image-platform-dns", "deploy-platform-dns");
    }

    @Test
    void skipBuildDropsTheSeedBuildsAndSaysSo() {
        List<String> cold = ids(plan(Map.of()));
        List<String> warm = ids(plan(Map.of("QITS_SKIP_BUILD", "1")));

        assertThat(warm).contains("seed-skipped")
                .doesNotContain("musl-builder", "seed-image-edge",
                        "seed-image-oci-postgresql", "seed-image-events",
                        "seed-image-containers", "seed-qits-runner", "seed-toolchain",
                        "maven-seed");
        assertThat(warm.size()).isLessThan(cold.size());
        // The pipeline half is untouched: a warm rerun still pushes and still waits.
        assertThat(warm).contains("deploy-deployments", "plan-train", "push-oci", "summary");
        // postgres is NOT a build, so a warm rerun still runs it: it resolves the passwords both
        // generated files carry, and the server has to answer before the deployer starts.
        assertThat(warm).contains("seed-postgres");
        // And the identity order is in BOTH arms: a warm rerun's seed containers need the same
        // five clients, and a rerun is exactly where the recorded-row and the 409/rotate arms
        // earn their keep.
        assertThat(warm).containsSubsequence("seed-postgres", "idp-bootstrap-client", "seed-idp",
                "idp-clients", "compose-file", "seed-stack");
        // The wrapper phase is in every plan. An existing checkout is skipped when it RUNS, which
        // is what keeps the skip visible on the header line instead of silent in the plan.
        assertThat(warm).contains("wrapper");
    }

    /**
     * <b>The reclaim is the run's last act, and it is in every plan.</b> The builder is
     * bootstrap-time only — after this run every build goes through qits-containers to the host's
     * default builder — so what it leaves is a container and a multi-gigabyte state volume that
     * nothing will ask for again.
     * <p>
     * It is last for two reasons: nothing above it may build after it, and the summary phase only
     * BUILDS the closing account (BootstrapCommand prints it once the engine has finished), so a
     * phase below it still reads before the text a person is left with.
     */
    @Test
    void theBuilderIsTornDownLastAndInEveryPlan() {
        assertThat(ids(plan(Map.of())).getLast()).isEqualTo("teardown-bootstrap-builder");
        // A warm rerun built nothing, and it still carries the phase: a machine that reran the
        // boot is exactly the one holding last run's builder.
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .contains("teardown-bootstrap-builder");
        // KEPT IN THE PLAN when the flag says keep, and skipped where every other conditional
        // absence in this program is: at RUN time, so the reason lands on the header line rather
        // than the phase vanishing without a word. Same rule as the wrapper phase above.
        assertThat(ids(plan(Map.of("QITS_KEEP_BUILDER", "1"))))
                .contains("teardown-bootstrap-builder");
        assertThat(plan(Map.of("QITS_KEEP_BUILDER", "1")))
                .hasSameSizeAs(plan(Map.of()));
    }

    /**
     * <b>The workspaces service is built in phase 1 like every seed service</b> (qits-889), and it
     * is the Go service since qits-3354: after qits-system, before the identity order. The Java
     * qits-workspaces-service is built by nothing. A warm rerun does not build it.
     * qits-configuration, built beside it until its retirement (qits-1396), is built by nothing.
     */
    @Test
    void workspacesIsASeedImageAndConfigurationIsNone() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("seed-npm-packages",
                "seed-image-projects-goservice", "seed-qits-workspace-daemon-protocol", "seed-image-system",
                "seed-image-workspaces-goservice", "idp-bootstrap-client");
        assertThat(ids).doesNotContain("seed-image-configuration", "seed-image-workspaces",
                "seed-image-workspaces-service");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1"))))
                .doesNotContain("seed-image-workspaces-goservice");
    }

    /**
     * <b>The images the platform starts workspaces and agents from are built in phase 1, each
     * producer before its consumer</b> (qits-889): the qits binary after the toolchain it compiles
     * on, the browser base before the workspace bases, those before the workspace and agent
     * images — and all of it before the idp, so nothing is published before there is a credential
     * to publish with. images-publish pushes them after the idp.
     */
    @Test
    void theWorkspaceImagesAreBuiltProducersFirstBeforeTheIdp() {
        List<String> ids = ids(plan(Map.of()));

        assertThat(ids).containsSubsequence("seed-toolchain", "musl-builder", "system-runner-image",
                "seed-qits-cli", "seed-node-browser-base", "seed-workspace-base", "seed-workspace",
                "seed-project-agent", "idp-bootstrap-client", "seed-idp", "store-seed",
                "images-publish", "daemon-publish", "publish-credential-release");
        assertThat(ids(plan(Map.of("QITS_SKIP_BUILD", "1")))).doesNotContain("seed-qits-cli",
                "seed-node-browser-base", "seed-workspace-base", "seed-workspace",
                "seed-project-agent");
    }

    /**
     * <b>Every repository the model clones is built in phase 1, deferred to phase 4, or not built
     * at all, by name and with a reason</b> (qits-889) — a frontend of a deferred or not-built
     * service with it, since its bundle ships in that service's image. A repository added to the
     * model without any of the three is a gap the summary would not state.
     */
    @Test
    void everyRepositoryIsBuiltInPhaseOneOrDeferredOrNotBuilt() {
        eu.wohlben.qits.cli.bootstrap.platform.Estate estate = EstateFixture.estate();
        java.util.SortedMap<String, String> built = SeedPhases.phaseOneBuilds(estate);
        Map<String, String> deferred =
                eu.wohlben.qits.cli.bootstrap.platform.PlatformModel.DEFERRED_TO_PHASE_4;
        Map<String, String> notBuilt =
                eu.wohlben.qits.cli.bootstrap.platform.PlatformModel.NOT_BUILT;

        for (String name : estate.sourceRepos()) {
            boolean covered = built.containsKey(name) || deferred.containsKey(name)
                    || notBuilt.containsKey(name)
                    || (name.startsWith("spa-")
                            && (deferred.containsKey(name.substring(4))
                                    || notBuilt.containsKey(name.substring(4))));
            assertThat(covered)
                    .as("%s is neither built in phase 1, deferred to phase 4, nor not built", name)
                    .isTrue();
        }
        // The brief's six, each with its one-line reason.
        assertThat(deferred).containsKeys("stt", "docs", "observability", "orchestrator-goservice",
                "landing-app");
        // The train needs these two, so the seed builds them (qits-4061).
        assertThat(built).containsKeys("maintenance-goservice", "release");
        assertThat(deferred.values()).allSatisfy(reason -> assertThat(reason).isNotBlank());
        // The unused entry, with its one-line reason, and exactly it: the retired workspaces runner
        // and client left with their submodules, so the boot clones neither and lists neither.
        // The retired edge left the estate (qits-3261), so the boot clones it no more.
        assertThat(notBuilt).containsOnlyKeys("oci-workspace-editor");
        assertThat(notBuilt.keySet()).allSatisfy(name ->
                assertThat(estate.sourceRepos()).as("%s is a repository the boot clones", name)
                        .contains(name));
        assertThat(notBuilt.values()).allSatisfy(reason -> assertThat(reason).isNotBlank());
        // Nothing is both: a deferred repository phase 1 also built would be a stale entry —
        // except landing-app, whose PACTS phase 1 packs while the app itself is deferred.
        assertThat(deferred.keySet().stream().filter(built::containsKey))
                .containsExactly("landing-app");
        // Nothing not-built is also built in phase 1: that would be a stale entry too.
        assertThat(notBuilt.keySet().stream().filter(built::containsKey)).isEmpty();
        // The Go workspaces service is among the built, with its images and the Go library it
        // adds (qits-3354); the Java one and the retired configuration store are not in the model.
        assertThat(built).doesNotContainKeys("configuration", "spa-configuration", "workspaces",
                "workspaces-service");
        assertThat(built).containsKeys("workspaces-goservice", "system-golib",
                "oci-workspace", "workspace-daemon", "projects-daemon", "platform-access-monorepo");
    }

    /**
     * <b>qits-certificates is the writer from the seed stack on</b> (qits-3273): no phase hands
     * the role over, and no phase starts or waits for a seed edge. Its seed deploy comes right
     * after the idp's, before every other service's, so the deployed writer takes over the CA
     * volume the seed one made. In both arms.
     */
    @Test
    void qitsCertificatesIsTheWriterFromTheSeedStackOn() {
        for (Map<String, String> env : List.of(Map.<String, String>of(),
                Map.of("QITS_SKIP_BUILD", "1"))) {
            List<String> ids = ids(plan(env));

            assertThat(ids).doesNotContain("certificates-writer", "seed-deploy-edge",
                    "seed-image-edge", "edge-cert");
            assertThat(ids).containsSubsequence("deployment-settings", "seed-deploy-idp",
                    "seed-deploy-certificates-goservice", "seed-deploy-projects-goservice");
        }
    }
}

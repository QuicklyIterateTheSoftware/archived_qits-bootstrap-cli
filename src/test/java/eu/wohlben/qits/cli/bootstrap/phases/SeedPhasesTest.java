package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.ingress.BootstrapIngressLifecycle;
import eu.wohlben.qits.cli.bootstrap.ingress.BootstrapIngressMode;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseContext;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseSkipped;
import eu.wohlben.qits.cli.bootstrap.platform.GoSeed;
import eu.wohlben.qits.cli.bootstrap.platform.MuslToolchain;
import eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The phases shell docker and git, so a real bootstrap is their test. What is pure is tested here:
 * whether a COLD start gets past its third phase — a wrapper cloned without its submodules has an
 * empty directory at every gitlink, and the sources phase has to read that as "no local checkout"
 * rather than as "something is standing in its place" — and the seed library set, which decides
 * what the first image builds can resolve.
 */
class SeedPhasesTest {

    private static final eu.wohlben.qits.cli.bootstrap.platform.Estate ESTATE =
            eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.estate();

    @TempDir
    Path temp;

    @Test
    void aGitlinkWithNoSubmoduleCheckedOutIsEmpty() throws IOException {
        Path gitlink = Files.createDirectories(temp.resolve("services/qits-ci"));

        assertThat(SeedPhases.isEmptyDirectory(gitlink)).isTrue();
    }

    @Test
    void anythingAtAllInItIsNotEmptyAndStopsTheBoot() throws IOException {
        Path occupied = Files.createDirectories(temp.resolve("services/qits-events"));
        Files.writeString(occupied.resolve("README.md"), "not a checkout\n", StandardCharsets.UTF_8);

        assertThat(SeedPhases.isEmptyDirectory(occupied)).isFalse();
    }

    @Test
    void aCheckoutIsNotEmptyEither() throws IOException {
        Path checkout = Files.createDirectories(temp.resolve("services/qits-gateway"));
        Files.createDirectories(checkout.resolve(".git"));

        assertThat(SeedPhases.isEmptyDirectory(checkout)).isFalse();
    }

    // --- network: qits-net and qits-private (qits-2811) ------------------------------------------

    /** A boot on a scripted daemon; the phase reads this process's own /etc/hostname for itself. */
    /**
     * A boot whose own container name is a fixed short id, not the machine's /etc/hostname: a
     * workstation's host name need not be a valid container name.
     */
    private Boot networkBoot(ScriptedRunner runner) throws IOException {
        Path self = temp.resolve("hostname");
        Files.writeString(self, "0123456789ab\n");
        Boot boot = new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log")), runner);
        boot.docker.withSelfFile(self);
        return boot;
    }

    /**
     * <b>A bootstrap from nothing: both networks are made, and the run joins both.</b> qits-private
     * is created the deployer's way — encrypted, attachable, on its fixed subnet — because the
     * deployer puts every private service there and nowhere else, and from the first seed deploy
     * those aliases answer only on it.
     */
    @Test
    void theNetworkPhaseMakesBothNetworksAndJoinsBoth() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker network inspect")) {
                return ScriptedRunner.failed("Error: no such network");
            }
            if (line.contains(".NetworkSettings.Networks")) {
                return ScriptedRunner.ok("bridge ");
            }
            return ScriptedRunner.ok();
        });
        Boot boot = networkBoot(runner);
        String self = boot.docker.selfName();
        Recorder ctx = new Recorder();

        new SeedPhases(boot).joinNetwork().action().run(ctx);

        assertThat(runner.lines()).contains(
                "docker network create -d overlay --attachable qits-net",
                "docker network create -d overlay --attachable --opt encrypted --subnet 10.231.0.0/20"
                        + " --label qits.platform.deployments.network=private qits-private",
                "docker network connect qits-net " + self,
                "docker network connect qits-private " + self);
        assertThat(ctx.logs).contains("  " + self + " joined qits-net",
                "  " + self + " joined qits-private");
        assertThat(Boot.PRIVATE_NETWORK).isEqualTo(PlatformModel.PRIVATE_NETWORK)
                .isEqualTo("qits-private");
    }

    /**
     * <b>A rerun: both networks stand and the run is on both</b> — adopted, never recreated, and
     * already attached is success. A connect docker refuses because the endpoint is already there
     * (the launcher, or a race) is success too.
     */
    @Test
    void theNetworkPhaseAdoptsBothNetworksAndAnAttachmentIsSuccess() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker network inspect")) {
                return ScriptedRunner.ok("overlay");
            }
            if (line.contains(".NetworkSettings.Networks")) {
                return ScriptedRunner.ok("qits-net ");
            }
            if (line.startsWith("docker network connect qits-private")) {
                return ScriptedRunner.failed("Error response from daemon: endpoint with name x"
                        + " already exists in network qits-private");
            }
            return ScriptedRunner.ok();
        });
        Boot boot = networkBoot(runner);
        String self = boot.docker.selfName();
        Recorder ctx = new Recorder();

        new SeedPhases(boot).joinNetwork().action().run(ctx);

        assertThat(runner.lines()).noneMatch(line -> line.contains("network create"))
                .noneMatch(line -> line.contains("network rm"))
                .noneMatch(line -> line.equals("docker network connect qits-net " + self));
        assertThat(ctx.logs).contains("  " + self + " is already on qits-net",
                "  " + self + " joined qits-private");
    }

    /** Any other refusal to join stops the phase: every alias of the run depends on it. */
    @Test
    void aJoinDockerRefusesForAnyOtherReasonStopsThePhase() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker network inspect")) {
                return ScriptedRunner.ok("overlay");
            }
            if (line.contains(".NetworkSettings.Networks")) {
                return ScriptedRunner.ok("qits-net ");
            }
            if (line.startsWith("docker network connect")) {
                return ScriptedRunner.failed("Error response from daemon: permission denied");
            }
            return ScriptedRunner.ok();
        });
        Boot boot = networkBoot(runner);

        assertThatThrownBy(() -> new SeedPhases(boot).joinNetwork().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("joining qits-private failed");
    }

    /**
     * A boot whose sources hold the Go git host's deployments.yml, which {@code tokens()} reads
     * the seed git host's storage from (qits-3155).
     */
    private Boot withGithostCheckout(Boot boot) {
        try {
            boot.state.srcDir = temp.resolve("src");
            Path file = boot.state.repoDir(PlatformModel.GITHOST).resolve(GithostDeclaration.PATH);
            java.nio.file.Files.createDirectories(file.getParent());
            java.nio.file.Files.writeString(file, "host: githost\n"
                    + "resources: postgresql:db, postgresql:eventstream:qits_githost_go_eventstream,"
                    + " idp:client\nvolumes: private:data:/data\n");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return boot;
    }

    /** The seed git host is started on the storage its own deployments.yml names (qits-3155). */
    @Test
    void theSeedGitHostTakesItsStorageFromItsDeclaration() {
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_ENV_NAME", "prod",
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7")),
                new RunLog(temp.resolve("run.log")));
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());

        Map<String, String> tokens = new SeedPhases(withGithostCheckout(boot)).tokens();

        assertThat(tokens).containsEntry("GITHOST_DATABASE", "qits_githost_goservice")
                .containsEntry("GITHOST_EVENTSTREAM_DATABASE", "qits_githost_go_eventstream")
                .containsEntry("GITHOST_VOLUME", "qits-githost-goservice-data")
                .containsEntry("GITHOST_DATA_PATH", "/data");
    }

    // --- which source one repository is built from ------------------------------------------------

    private static final String AT = "components/qits-ci/qits-ci";

    /** A checkout in the wrapper is the source, and there is nothing to refuse. */
    @Test
    void aCheckoutInTheWrapperIsAccepted() {
        assertThat(SeedPhases.localSourceRefusal("qits-ci", temp.resolve(AT), AT,
                true, true, true, true)).isNull();
    }

    /**
     * <b>The cold start, and it must stay silent.</b> The run clones the wrapper WITHOUT its
     * submodules on purpose — this phase clones every repository from the org anyway — so an empty
     * directory at every gitlink is the expected state and hides no local work.
     */
    @Test
    void aWrapperWithNoSubmoduleCheckedOutFallsBackToTheOrgWithoutASound() {
        assertThat(SeedPhases.localSourceRefusal("qits-ci", temp.resolve(AT), AT,
                true, false, false, false)).isNull();
    }

    /**
     * <b>The silence the layout flip would have turned into 48 wrong shas.</b> The wrapper declares
     * this repository, its directory holds no checkout, and its siblings do — a half-initialised
     * checkout. The org fallback would build last week's push and say so in one line among
     * thousands, so it stops the boot and names the fix.
     */
    @Test
    void aDeclaredModuleMissingFromAnInitialisedWrapperStopsTheBoot() {
        String refusal = SeedPhases.localSourceRefusal("qits-ci", temp.resolve(AT), AT,
                true, true, false, false);

        assertThat(refusal)
                .contains("qits-ci")
                .contains(AT)
                .contains("git submodule update --init " + AT);
    }

    /** A repository the wrapper does not declare has no local source to miss. */
    @Test
    void anUndeclaredRepositoryStillComesFromTheOrg() {
        assertThat(SeedPhases.localSourceRefusal("qits-stt", temp.resolve("services/qits-stt"),
                "services/qits-stt", false, true, false, false)).isNull();
    }

    /** Something that is not a checkout is standing in the directory — the older rule, unchanged. */
    @Test
    void somethingElseInTheDirectoryStopsTheBootWhoeverPutItThere() {
        assertThat(SeedPhases.localSourceRefusal("qits-ci", temp.resolve(AT), AT,
                false, false, false, true))
                .contains("is not a git checkout and is not empty");
    }

    /**
     * The seed set and its order. A jar missing here fails a seed image build minutes in, naming a
     * version nobody ever pushed; a jar in the wrong place fails the deploy that needs it.
     */
    @Test
    void theSeedLibrariesAreEveryJarASeedImageResolves() {
        assertThat(SeedPhases.SEED_LIBRARIES).containsExactly(
                "userflows", "integrations-quarkus", "eventstream",
                "containers-driver");
        // qits-4264: the container orchestrator's client is not seeded; the service is retired.
        assertThat(SeedPhases.SEED_LIBRARIES).doesNotContain("containers");
        // qits-3182: qits-githost-events is not seeded; no consumer pins it.
        assertThat(SeedPhases.SEED_LIBRARIES).doesNotContain("githost");
        // Dependency order, and every pair is forced by a pom: qits-eventstream against qits-db-core
        // and the orchestrator's two libraries against qits-db-core and qits-eventstream both.
        assertThat(SeedPhases.SEED_LIBRARIES).doesNotContain("blobstore", "registries",
                "coding-agents");
        assertThat(SeedPhases.SEED_LIBRARIES)
                .containsSubsequence("integrations-quarkus", "eventstream");
        // The docker driver, beside eventstream.
        assertThat(SeedPhases.SEED_LIBRARIES).containsSubsequence("eventstream", "containers-driver");
        // <b>qits-userflows resolves nothing of ours and seventeen root poms resolve it.</b> It is
        // TEST-scoped in every one of them, which buys a store nothing: `mvn package -DskipTests`
        // resolves test-scoped dependencies too, so a bootstrap's first seed image build died on
        // qits-userflows:pom (absent) while the repository was seeded but never published. First,
        // because the skip probe asks for the LAST entry.
        assertThat(SeedPhases.SEED_LIBRARIES).startsWith("userflows");
    }

    /**
     * A daemon is seeded by MODULE, and the git host not at all (qits-3182). Publishing a
     * daemon repository whole would build its binary to hand over a library; {@code -am} is what carries the root pom with
     * it, without which the jar resolves nowhere.
     */
    @Test
    void aDaemonPublishesItsProtocolAndALibraryPublishesWhole() {
        assertThat(SeedPhases.mavenModuleArgs(PlatformModel.GITHOST)).isEmpty();
        assertThat(SeedPhases.mavenModuleArgs("system-runner-daemon"))
                .isEqualTo(" -pl system-runner-protocol -am");
        assertThat(SeedPhases.mavenModuleArgs("containers-driver")).isEmpty();
        assertThat(SeedPhases.mavenModuleArgs("eventstream")).isEmpty();
        // Whole, and that is what carries the blob store: it is a module of this reactor.
        assertThat(SeedPhases.mavenModuleArgs("registries")).isEmpty();
        assertThat(SeedPhases.mavenModuleArgs("integrations-quarkus")).isEmpty();
        // Whole too: a parent pom with one module, and consumers need both — the parent's pom is
        // what the module's own pom names.
        assertThat(SeedPhases.mavenModuleArgs("userflows")).isEmpty();
    }

    /**
     * <b>The seed script reads Maven Central through a cache that outlives the run.</b> Without it
     * every bootstrap re-downloaded the whole dependency world with a cold local repository, and
     * four cold runs in one evening got this host throttled: the 2026-08-11 attempt 4 died at the
     * qits-blobstore publish on a 502 from the mirror's central proxy.
     */
    @Test
    void everySeedBuildResolvesThroughTheSharedCache() {
        String script = SeedPhases.seedScript(Map.of());

        assertThat(script.lines().filter(line -> line.startsWith("cd /src-")))
                .hasSize(SeedPhases.SEED_LIBRARIES.size())
                .allSatisfy(line ->
                        assertThat(line).contains("-Dmaven.repo.local=/cache/repository"));
        assertThat(SeedPhases.MAVEN_CACHE_MOUNT).isEqualTo("qits-maven-cache:/cache");
    }

    /**
     * <b>The cache keeps third-party bytes and never this platform's.</b> A seed build stamps a
     * calver that a later checkout reuses, so a remembered qits jar could satisfy a resolution that
     * this run's source would answer differently — under the same version, silently. Only released
     * artifacts are unique per bytes, and these are not released.
     */
    @Test
    void theQitsGroupIsPurgedBeforeAnythingIsBuilt() {
        String script = SeedPhases.seedScript(Map.of());

        assertThat(script).startsWith("set -eu\nrm -rf /cache/repository/eu/wohlben/qits\n");
        // Only our group: the third-party half of the cache is the whole point of having one.
        assertThat(SeedPhases.MAVEN_PURGE_QITS)
                .isEqualTo("rm -rf /cache/repository/eu/wohlben/qits\n");
    }

    /** The other phase-1 builds, which is what phase 18 was killed in. */
    @Test
    void aProtocolBuildCachesAndPurgesTheSameWay() {
        String script = new SeedPhases(
                new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log"))))
                .protocolScript("system-runner-daemon", List.of("2026.1.1"));

        assertThat(script).contains("rm -rf /cache/repository/eu/wohlben/qits\n");
        assertThat(script).contains("-Dmaven.repo.local=/cache/repository");
        // The purge is before the build, and the settings before both — a mirror written after the
        // mvn line configures nothing.
        assertThat(script.indexOf("SETTINGS"))
                .isLessThan(script.indexOf("rm -rf /cache/repository"));
        assertThat(script.indexOf("rm -rf /cache/repository")).isLessThan(script.indexOf("mvn "));
        // Still by module, and into the file repository only.
        assertThat(script).contains(" -pl system-runner-protocol -am")
                .contains("-DaltDeploymentRepository=seed::default::file:///repo")
                .doesNotContain("qits::default::");
    }

    // --- the versions a lagging pin adds ----------------------------------------------------------

    /**
     * <b>The 2026-09-05 defect, in the script it produces.</b> A consumer pinned an eventstream
     * release four hours behind the checkout, the temporary registry held only what the seed built,
     * and the phase died on a version nobody had published. Each pinned version is now its own tree
     * and its own build, and the checkout's is LAST — everything else prefers it.
     */
    @Test
    void everyPinnedVersionOfALibraryIsSeededBesideTheCheckout() {
        String script = SeedPhases.seedScript(Map.of(
                "eventstream", List.of("2026.904.82646", "2026.905.1")));

        List<String> builds = script.lines().filter(line -> line.startsWith("cd ")).toList();
        assertThat(builds).hasSize(SeedPhases.SEED_LIBRARIES.size() + 2);
        assertThat(builds).containsSubsequence(
                "cd /src-eventstream@2026.904.82646 && mvn -B -ntp deploy -DskipTests"
                        + " -Dmaven.repo.local=/cache/repository"
                        + " -Dqits.maven.repository.url=file:///repo"
                        + " -DaltDeploymentRepository=seed::default::file:///repo",
                "cd /src-eventstream@2026.905.1 && mvn -B -ntp deploy -DskipTests"
                        + " -Dmaven.repo.local=/cache/repository"
                        + " -Dqits.maven.repository.url=file:///repo"
                        + " -DaltDeploymentRepository=seed::default::file:///repo",
                "cd /src-eventstream && mvn -B -ntp deploy -DskipTests"
                        + " -Dmaven.repo.local=/cache/repository"
                        + " -Dqits.maven.repository.url=file:///repo"
                        + " -DaltDeploymentRepository=seed::default::file:///repo");
    }

    /**
     * The library ORDER is untouched by the extra versions: an older version of one library
     * resolves only libraries above it, whose own pinned versions this container has already
     * deployed.
     */
    @Test
    void pinnedVersionsDoNotDisturbTheLibraryOrder() {
        String script = SeedPhases.seedScript(Map.of(
                "eventstream", List.of("2026.904.82646"),
                "integrations-quarkus", List.of("2026.902.53026")));

        assertThat(script.lines().filter(line -> line.startsWith("cd ")).toList())
                .containsSubsequence("cd /src-integrations-quarkus@2026.902.53026"
                                + " && mvn -B -ntp deploy -DskipTests"
                                + " -Dmaven.repo.local=/cache/repository"
                                + " -Dqits.maven.repository.url=file:///repo"
                                + " -DaltDeploymentRepository=seed::default::file:///repo",
                        "cd /src-eventstream@2026.904.82646 && mvn -B -ntp deploy -DskipTests"
                                + " -Dmaven.repo.local=/cache/repository"
                                + " -Dqits.maven.repository.url=file:///repo"
                                + " -DaltDeploymentRepository=seed::default::file:///repo");
    }

    /**
     * A library nothing lags behind is built once, exactly as it always was — the pin closure adds
     * work only where the estate asks for it.
     */
    @Test
    void withNothingLaggingTheSeedIsOneBuildPerLibrary() {
        assertThat(SeedPhases.seedScript(Map.of()).lines()
                .filter(line -> line.startsWith("cd ")).toList())
                .hasSize(SeedPhases.SEED_LIBRARIES.size());
        assertThat(SeedPhases.seedTree("eventstream", null)).isEqualTo("/src-eventstream");
    }

    // --- the wire contract qits-system compiles against -------------------------------------------

    /** qits-system's root pom, which pins the target's runner — whitespace and all. */
    private static final String SYSTEM_POM = """
            <project>
              <properties>
                <qits.system-runner-protocol.version>
                    2026.930.132340
                </qits.system-runner-protocol.version>
              </properties>
            </project>
            """;

    /** The pin is the consumer checkout's own property, whitespace and all. */
    @Test
    void theProtocolVersionIsTheOneTheConsumerCheckoutPins() {
        assertThat(SeedPhases.protocolPin(SYSTEM_POM, "qits.system-runner-protocol.version",
                "qits-system"))
                .isEqualTo("2026.930.132340");
    }

    /**
     * <b>Anything that is not a released version stops the boot, and says which thing it is.</b> A
     * bootstrap can only publish what a release tag holds: a snapshot has no tag, and a reference
     * to another property is a value this reader cannot follow.
     */
    @Test
    void aPinThatIsNotAReleaseStopsTheBootWithItsName() {
        assertThatThrownBy(() -> SeedPhases.protocolPin(
                "<qits.system-runner-protocol.version>1.0.0-SNAPSHOT</qits.system-runner-protocol.version>",
                "qits.system-runner-protocol.version", "qits-system"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits.system-runner-protocol.version")
                .hasMessageContaining("1.0.0-SNAPSHOT")
                .hasMessageContaining("not a released version");
        assertThatThrownBy(() -> SeedPhases.protocolPin(
                "<qits.system-runner-protocol.version>${revision}</qits.system-runner-protocol.version>",
                "qits.system-runner-protocol.version", "qits-system"))
                .hasMessageContaining("not a released version");
        assertThatThrownBy(() -> SeedPhases.protocolPin("<project/>",
                "qits.system-runner-protocol.version", "qits-system"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-system's root pom")
                .hasMessageContaining("carries no <qits.system-runner-protocol.version>");
    }

    /**
     * <b>One module per pinned version, from the tag's own tree, into the FILE repository and
     * nowhere else</b> (qits-889): the seed image builds resolve from it, and the store gets the
     * jar from {@code store-seed} once there is an idp to publish under.
     */
    @Test
    void aProtocolJarIsBuiltFromItsTagIntoTheFileRegistryOnly() {
        SeedPhases phases = new SeedPhases(
                new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log"))));

        String script = phases.protocolScript("system-runner-daemon", List.of("2026.930.132340"));

        assertThat(script).startsWith("set -eu\n");
        assertThat(script.lines().filter(line -> line.startsWith("cd ")).toList())
                .containsExactly(
                        "cd /src@2026.930.132340 && mvn -B -ntp -s /root/.m2/settings.xml deploy "
                                + "-DskipTests -pl system-runner-protocol -am"
                                + " -Dmaven.repo.local=/cache/repository"
                                + " -Dqits.maven.repository.url=file:///repo"
                                + " -DaltDeploymentRepository=seed::default::file:///repo");
        // No credential, no server, no store: the settings mirror the qits repository to the volume.
        assertThat(script).doesNotContain("<server>").doesNotContain("Authorization")
                .doesNotContain("qits-artifacts").doesNotContain("qits-platform-mirror")
                .contains("<mirrorOf>qits-maven</mirrorOf>").contains("<url>file:///repo</url>");
        // Never the working tree: the checkout's own /src is not in the script at all.
        assertThat(script).doesNotContain("cd /src &&");
        // And the daemon's contract is the daemon's module.
        assertThat(phases.protocolScript("system-runner-daemon", List.of("2026.929.103640")))
                .contains("-pl system-runner-protocol -am");
    }

    private static final String RUNNER_PROTOCOL_JAR = "eu/wohlben/qits/qits-system-runner-protocol/"
            + "2026.930.132340/qits-system-runner-protocol-2026.930.132340.jar";

    /**
     * A boot whose sources directory is this test's, holding a system checkout that pins the
     * runner's contract.
     */
    private Boot protocolBoot(ScriptedRunner runner, CannedHttp http) throws IOException {
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_MACHINE_AUTH", "0",
                "QITS_DOMAIN", "qits-dev.eu",
                "QITS_SRC", temp.resolve("src").toString())),
                new RunLog(temp.resolve("run.log")), runner, http);
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        boot.state.srcDir = temp.resolve("src");
        boot.state.wrapperDir = temp;
        Path system = Files.createDirectories(boot.state.repoDir("system"));
        Files.writeString(system.resolve("pom.xml"), SYSTEM_POM, StandardCharsets.UTF_8);
        return boot;
    }

    private static void runProtocolPublish(Boot boot, PhaseContext ctx) throws Exception {
        new SeedPhases(boot).protocolSeed("system", "system-runner-daemon",
                "qits-system-runner-protocol", "qits.system-runner-protocol.version").action()
                .run(ctx);
    }

    /**
     * <b>A tag the clone does not hold stops the boot HERE, with the tag named.</b> The
     * alternative is a ci image build that fails minutes later on a coordinate nothing published.
     */
    @Test
    void aPinnedTagMissingFromTheDaemonCheckoutStopsTheBoot() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command ->
                command.contains("show") ? ScriptedRunner.failed("fatal: invalid object name")
                        : ScriptedRunner.ok());
        Boot boot = protocolBoot(runner, new CannedHttp());

        assertThatThrownBy(() -> runProtocolPublish(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-system-runner-protocol 2026.930.132340")
                .hasMessageContaining("qits-system-runner-daemon")
                .hasMessageContaining("no such tag");
        // And nothing was started for a jar there is no source for.
        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker create"));
    }

    /**
     * <b>A seed-deploy-only service with no release is passed by, not built</b> (qits-3284): its
     * seed deploy hands over a release or nothing, so an image built from a checkout with no
     * release tag would be read by nobody. qits-gateway is that case until its first release.
     */
    @Test
    void aSeedDeployOnlyImageWithNoReleaseIsNotBuilt() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            return line.contains(" tag --list") ? ScriptedRunner.ok("not-a-release")
                    : ScriptedRunner.ok();
        });
        Boot boot = new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log")), runner);
        boot.state.srcDir = temp;

        assertThatThrownBy(() -> new SeedPhases(boot).seedImage("gateway").action()
                .run(new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("qits-gateway-service has no release tag");
        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker")
                || line.contains("submodule"));
    }

    /** The file registry holds it: nothing is built, which is every warm rerun. */
    @Test
    void aProtocolJarTheFileRegistryHoldsIsNotSeededAgain() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command ->
                command.contains("--rm") ? ScriptedRunner.ok(RUNNER_PROTOCOL_JAR)
                        : ScriptedRunner.ok("<project/>"));
        CannedHttp http = new CannedHttp();
        Boot boot = protocolBoot(runner, http);

        assertThatThrownBy(() -> runProtocolPublish(boot, new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("2026.930.132340 is in the file registry");
        // And the store was not asked: no store runs in phase 1.
        assertThat(http.calls).isEmpty();
        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker create"));
    }

    /**
     * <b>The file registry lacks it.</b> The tag's tree is what goes into the container, the volume
     * is the one mounted, and the container is on no network of the platform's.
     */
    @Test
    void aProtocolJarTheFileRegistryLacksIsSeededFromTheTag() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker create")) {
                return ScriptedRunner.ok("cid-1");
            }
            // The file registry answers with nothing: the jar is not there.
            return line.contains("--rm") ? ScriptedRunner.ok() : ScriptedRunner.ok("<project/>");
        });
        Boot boot = protocolBoot(runner, new CannedHttp());

        runProtocolPublish(boot, new Recorder());

        List<String> create = runner.argv.stream()
                .filter(command -> command.size() > 1 && command.get(1).equals("create"))
                .findFirst().orElseThrow();
        assertThat(create).doesNotContain("--network")
                .containsSubsequence("-v", "qits-maven-seed:/repo")
                .containsSubsequence("-v", "qits-maven-cache:/cache");
        assertThat(create.getLast()).contains("seed::default::file:///repo")
                .doesNotContain("qits::default::");
        // The tag is exported as a worktree and copied in beside nothing else.
        assertThat(runner.lines()).anyMatch(line -> line.contains("worktree add")
                && line.contains("2026.930.132340"));
        assertThat(runner.lines()).anyMatch(line -> line.startsWith("docker cp ")
                && line.endsWith("cid-1:/src@2026.930.132340"));
        assertThat(runner.lines()).contains("docker start -a cid-1");
    }

    /**
     * <b>A contract two seed services pin, at both of their versions, in one phase</b> (qits-889):
     * qits-projects and qits-system compile against qits-workspace-daemon-protocol and their pins
     * lag independently, so each version is built from its own tag into the registries it lacks.
     */
    @Test
    void aContractTwoServicesPinIsSeededAtBothPins() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker create")) {
                return ScriptedRunner.ok("cid-2");
            }
            return line.contains("--rm") ? ScriptedRunner.ok() : ScriptedRunner.ok("<project/>");
        });
        Boot boot = protocolBoot(runner, new CannedHttp());
        Files.writeString(Files.createDirectories(boot.state.repoDir("projects")).resolve("pom.xml"),
                "<qits.system-runner-protocol.version>2026.1030.80103"
                        + "</qits.system-runner-protocol.version>", StandardCharsets.UTF_8);
        Files.writeString(boot.state.repoDir("system").resolve("pom.xml"),
                "<qits.system-runner-protocol.version>2026.1030.124906"
                        + "</qits.system-runner-protocol.version>", StandardCharsets.UTF_8);

        new SeedPhases(boot).protocolSeed(List.of("projects", "system"), "system-runner-daemon",
                "qits-system-runner-protocol", "qits.system-runner-protocol.version")
                .action().run(new Recorder());

        String script = runner.argv.stream()
                .filter(command -> command.size() > 1 && command.get(1).equals("create"))
                .findFirst().orElseThrow().getLast();
        assertThat(script.lines().filter(line -> line.startsWith("cd ")).toList())
                .anySatisfy(line -> assertThat(line).startsWith("cd /src@2026.1030.80103 &&")
                        .contains("-pl system-runner-protocol -am")
                        .endsWith("seed::default::file:///repo"))
                .anySatisfy(line -> assertThat(line).startsWith("cd /src@2026.1030.124906 &&")
                        .endsWith("seed::default::file:///repo"));
        // One purge and one settings file for the container, not one per version.
        assertThat(script.lines().filter(SeedPhases.MAVEN_PURGE_QITS.strip()::equals)).hasSize(1);
        assertThat(runner.lines()).filteredOn(line -> line.contains("worktree add")).hasSize(2);
    }

    // --- the runner image -------------------------------------------------------------------------

    /** The runner's Dockerfile, cut to its shape: a global ARG, the compile stage, the image stage. */
    private static final String RUNNER_DOCKERFILE = """
            # HOW THE RUNNER IS BUILT
            ARG BUILDER_IMAGE=qits/graalvmce-musl-builder:jdk-25

            FROM ${BUILDER_IMAGE} AS build
            USER root
            WORKDIR /qits-build
            COPY . .
            RUN ./mvnw -B -ntp -pl system-runner -am package -Dnative -DskipTests

            FROM scratch AS binary
            COPY --from=build /qits-build/system-runner/target/qits-system-runner /qits-system-runner

            # The image: the binary and a docker CLI on a small alpine base.
            FROM docker:29.8.1-cli AS image
            COPY --from=build /qits-build/system-runner/target/qits-system-runner /usr/local/bin/qits-system-runner
            RUN mkdir -p /var/lib/qits-system-runner && chmod 700 /var/lib/qits-system-runner
            ENTRYPOINT ["/usr/local/bin/qits-system-runner"]
            CMD []
            """;

    /**
     * <b>The image stage alone, fed the binary this boot built.</b> The compile happens in a
     * container on the shared cache, so the only line of the stage that changes is the copy out of
     * the {@code build} stage — the base image, the state directory and the entrypoint are the
     * repository's and arrive untouched.
     */
    @Test
    void theRunnerImageIsTheDockerfilesLastStageWithTheBinaryCopiedFromTheContext() {
        String stage = SeedPhases.runnerImageStage(RUNNER_DOCKERFILE, "qits-system-runner");

        assertThat(stage.lines().toList()).containsExactly(
                "ARG BUILDER_IMAGE=qits/graalvmce-musl-builder:jdk-25",
                "FROM docker:29.8.1-cli AS image",
                "COPY qits-system-runner /usr/local/bin/qits-system-runner",
                "RUN mkdir -p /var/lib/qits-system-runner && chmod 700 /var/lib/qits-system-runner",
                "ENTRYPOINT [\"/usr/local/bin/qits-system-runner\"]",
                "CMD []");
        // No stage of it compiles anything: the other two are gone whole.
        assertThat(stage).doesNotContain("--from=build").doesNotContain("mvnw");
    }

    /** A base image named through the mirror is read from its upstream, like every seed image's. */
    @Test
    void theRunnerImagesBaseLosesTheMirrorPrefixLikeEverySeedImage() {
        String stage = SeedPhases.runnerImageStage(RUNNER_DOCKERFILE.replace(
                "FROM docker:29.8.1-cli", "FROM mirror.dev.localhost:8080/hub/library/docker:29.8.1-cli"),
                "qits-system-runner");

        assertThat(stage).contains("FROM docker.io/library/docker:29.8.1-cli AS image");
    }

    /** A Dockerfile that lost the stage, or the copy, stops the boot rather than being guessed at. */
    @Test
    void aRunnerDockerfileThisBootCannotReadStopsIt() {
        assertThatThrownBy(() -> SeedPhases.runnerImageStage(
                "FROM alpine AS build\nRUN true\n", "qits-system-runner"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AS image");
        assertThatThrownBy(() -> SeedPhases.runnerImageStage(
                "FROM alpine AS image\nRUN true\n", "qits-system-runner"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("copies nothing from its build stage");
    }

    private static void runRunnerImage(Boot boot, PhaseContext ctx) throws Exception {
        new SeedPhases(boot).systemRunnerImage().action().run(ctx);
    }

    /**
     * <b>The whole build, command for command.</b> The tag qits-system pins goes into the ci-daemon's
     * builder container, the binary comes out into a directory under the sources directory —
     * because the image build mounts it, and the HOST's daemon resolves that mount — and the image
     * is tagged under the bare name, under the registry host and under the public registry name.
     */
    @Test
    void theRunnerIsCompiledFromThePinnedTagAndTaggedUnderTheRegistryHost() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker image inspect")) {
                return ScriptedRunner.failed("Error: No such image");
            }
            if (line.contains(" show 2026.930.132340:docker/Dockerfile")) {
                return ScriptedRunner.ok(RUNNER_DOCKERFILE.split("\n"));
            }
            return line.startsWith("docker create") ? ScriptedRunner.ok("cid-7")
                    : ScriptedRunner.ok();
        });
        Boot boot = protocolBoot(runner, new CannedHttp());

        runRunnerImage(boot, new Recorder());

        List<String> create = runner.argv.stream()
                .filter(command -> command.size() > 1 && command.get(1).equals("create"))
                .findFirst().orElseThrow();
        assertThat(create).doesNotContain("--network")
                .containsSubsequence("--entrypoint", "bash")
                .containsSubsequence("--memory", "6g")
                .containsSubsequence("-v", "qits-maven-seed:/repo:ro")
                .containsSubsequence("-v", "qits-maven-cache:/cache",
                        "qits/graalvmce-musl-builder:jdk-25", "-c");
        // The qits jars it resolves are the file repository's, mounted read-only; no store runs.
        assertThat(create.getLast())
                .contains("<mirrorOf>qits-maven</mirrorOf>")
                .contains("<url>file:///repo</url>")
                .doesNotContain("qits-artifacts").doesNotContain("qits-platform-mirror")
                .endsWith("rm -rf /cache/repository/eu/wohlben/qits\n"
                        + "cd /qits-build && ./mvnw -B -ntp -s /root/.m2/settings.xml -pl"
                        + " system-runner -am package -Dnative -DskipTests"
                        + " -Dquarkus.native.container-build=false"
                        + " -Dmaven.repo.local=/cache/repository"
                        + " -Dqits.maven.repository.url=file:///repo");
        Path context = temp.resolve("src/.exports/qits-system-runner-image");
        assertThat(runner.lines()).containsSubsequence(
                "docker start -a cid-7",
                "docker cp cid-7:/qits-build/system-runner/target/qits-system-runner "
                        + context.resolve("qits-system-runner"),
                "docker rm -f cid-7",
                "docker tag qits/qits-system-runner:2026.930.132340 "
                        + "registry.qits.qits-dev.eu/qits/qits-system-runner:2026.930.132340");
        // The tag's tree is what was compiled, never the checkout.
        assertThat(runner.lines()).anyMatch(line -> line.startsWith("docker cp ")
                && line.endsWith("cid-7:/qits-build")
                && line.contains("qits-system-runner-daemon@2026.930.132340"));
        // And the image build's context is that one directory, under the sources directory.
        assertThat(runner.lines()).anyMatch(line -> line.contains("-v " + context + ":/ctx:ro")
                && line.contains("name=qits/qits-system-runner:2026.930.132340"));
        assertThat(context).doesNotExist();
    }

    /** An image this host already holds is tagged and left alone: a version names one commit. */
    @Test
    void aRunnerImageThisHostHoldsIsNotBuiltAgain() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok("sha256:abc"));
        Boot boot = protocolBoot(runner, new CannedHttp());

        assertThatThrownBy(() -> runRunnerImage(boot, new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("qits/qits-system-runner:2026.930.132340 is already on this host");
        assertThat(runner.lines()).contains("docker tag qits/qits-system-runner:2026.930.132340 "
                + "registry.qits.qits-dev.eu/qits/qits-system-runner:2026.930.132340");
        // One registry name, and no machine-name tag beside it.
        assertThat(runner.lines()).noneMatch(line -> line.contains(".localhost"));
        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker create"));
    }

    /** A pinned tag the clone lacks stops the boot before anything is compiled. */
    @Test
    void aRunnerTagMissingFromTheCheckoutStopsTheBoot() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.failed("no"));
        Boot boot = protocolBoot(runner, new CannedHttp());

        assertThatThrownBy(() -> runRunnerImage(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("pins the runner at 2026.930.132340")
                .hasMessageContaining("no such tag");
        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker create"));
    }

    // --- the contract jars: golden masters and pacts (qits-1547, qits-889) -----------------------

    private SeedPhases plainPhases() {
        return new SeedPhases(
                new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log"))));
    }

    private static SeedPhases.ContractJar goldenMasters() {
        return new SeedPhases.ContractJar("qits-idp-golden-masters", "2026.1027.165632", "idp",
                "2026.1027.165632", null, "qits-idp golden masters (contracts)");
    }

    private static SeedPhases.ContractJar edgePact() {
        return new SeedPhases.ContractJar("qits-ci-frontend-pacts-qits-edge-service",
                "2026.1021.191659", "spa-ci", "2026.1021.191659", "qits-edge-service",
                "qits-ci pacts with qits-edge-service (contracts)");
    }

    /**
     * <b>Into the FILE repository with no server and no settings</b>: the phase runs before the
     * mirror exists, so the deploy plugin comes from Maven Central direct, and the jar is packed in
     * the platform packager's layout — a golden-masters tree whole, under its kind's root.
     */
    @Test
    void aGoldenMastersJarIsPackedFromItsArchiveIntoTheFileRepository() {
        String script = SeedPhases.contractScript(List.of(goldenMasters()));

        assertThat(script).startsWith("set -eu\n")
                .contains("mkdir -p /contracts/qits-idp-golden-masters@2026.1027.165632"
                        + " && tar -xf /tmp/qits-idp-golden-masters@2026.1027.165632.tar"
                        + " -C /contracts/qits-idp-golden-masters@2026.1027.165632")
                .contains("test -d /contracts/qits-idp-golden-masters@2026.1027.165632/golden-masters")
                .contains("jar cf /tmp/qits-idp-golden-masters-2026.1027.165632.jar"
                        + " -C /contracts/qits-idp-golden-masters@2026.1027.165632 golden-masters")
                .contains("mvn -B -ntp org.apache.maven.plugins:maven-deploy-plugin:3.1.2:deploy-file"
                        + " -Dfile=/tmp/qits-idp-golden-masters-2026.1027.165632.jar"
                        + " -DgroupId=eu.wohlben.qits -DartifactId=qits-idp-golden-masters"
                        + " -Dversion=2026.1027.165632 -Dpackaging=jar"
                        + " '-DgeneratePom.description=qits-idp golden masters (contracts)'"
                        + " -Dmaven.repo.local=/cache/repository -DrepositoryId=seed"
                        + " -Durl=file:///repo");
        // No settings file, no mirror, no store: nothing of the platform is up yet.
        assertThat(script).doesNotContain("settings.xml").doesNotContain("qits::")
                .doesNotContain("prod-qits-artifacts");
    }

    /**
     * <b>A pact jar holds ONE provider's pacts</b>, the top-level {@code pacts/?*_<provider>.json}
     * of the consumer's release — {@code ContractPackager.pacts}' rule — under {@code pacts/}, and a
     * consumer with none for that provider stops the container with the coordinate named.
     */
    @Test
    void aPactJarHoldsOneProvidersPactsUnderPacts() {
        String script = SeedPhases.contractScript(List.of(edgePact()));
        String pack = "/tmp/pack/qits-ci-frontend-pacts-qits-edge-service@2026.1021.191659";

        assertThat(script)
                .contains("find /contracts/qits-ci-frontend-pacts-qits-edge-service@2026.1021.191659"
                        + "/pacts -maxdepth 1 -type f -name '?*_qits-edge-service.json'"
                        + " -exec cp {} " + pack + "/pacts/ \\;")
                .contains("ls " + pack + "/pacts | grep -q . || { echo "
                        + "'qits-ci-frontend-pacts-qits-edge-service 2026.1021.191659: no "
                        + "pacts/*_qits-edge-service.json to pack' >&2; exit 1; }")
                .contains("jar cf /tmp/qits-ci-frontend-pacts-qits-edge-service-2026.1021.191659.jar"
                        + " -C " + pack + " pacts")
                .contains(" -DartifactId=qits-ci-frontend-pacts-qits-edge-service"
                        + " -Dversion=2026.1021.191659 -Dpackaging=jar"
                        + " '-DgeneratePom.description=qits-ci pacts with qits-edge-service"
                        + " (contracts)'")
                .contains("-DrepositoryId=seed -Durl=file:///repo");
        assertThat(script).doesNotContain("golden-masters");
    }

    /** {@code ContractPackager.pacts}: a top-level {@code <consumer>_<provider>.json}, nothing else. */
    @Test
    void aPactFileIsAProvidersByItsNameAlone() {
        assertThat(SeedPhases.pactFor("qits-ci-frontend_qits-edge-service.json",
                "qits-edge-service")).isTrue();
        assertThat(SeedPhases.pactFor(
                "qits-ci-frontend_qits-ui-components-jslib_qits-ci-service.json",
                "qits-ci-service")).isTrue();
        assertThat(SeedPhases.pactFor("pacts/qits-ci-frontend_qits-ci-service.json",
                "qits-ci-service")).isTrue();
        assertThat(SeedPhases.pactFor("qits-ci-frontend_qits-ci-service.json",
                "qits-edge-service")).isFalse();
        // Nothing before the underscore is no consumer's pact.
        assertThat(SeedPhases.pactFor("_qits-edge-service.json", "qits-edge-service")).isFalse();
    }

    /** The description names {@code contracts.application}, as the platform's packager does. */
    @Test
    void thePactsDescriptionNamesTheConsumersApplication() {
        String yml = """
                # application: is not this one
                artifacts:
                  - name: x
                contracts:
                  # the application this SPA belongs to
                  application: qits-ci
                  pacts:
                    qits-ci-service: { packages: [maven] }
                """;

        assertThat(SeedPhases.contractApplication(yml, "qits-ci-frontend")).isEqualTo("qits-ci");
        assertThat(SeedPhases.contractApplication("artifacts: []\n", "qits-ci-frontend"))
                .isEqualTo("qits-ci-frontend");
        assertThat(SeedPhases.contractApplication(null, "qits-bootstrap-cli"))
                .isEqualTo("qits-bootstrap-cli");
    }

    /** The edge's root pom, cut to its contract pins and one library pin. */
    private static final String EDGE_POM = """
            <project>
              <groupId>eu.wohlben</groupId>
              <artifactId>qits</artifactId>
              <version>2026.1030.40907</version>
              <properties>
                <qits.idp-golden-masters.version>2026.1027.165632</qits.idp-golden-masters.version>
                <qits.idp-frontend-pacts-qits-edge-service.version>2026.1021.191659</qits.idp-frontend-pacts-qits-edge-service.version>
                <qits.deployments-goservice-pacts-qits-edge-service.version>2026.1028.12758</qits.deployments-goservice-pacts-qits-edge-service.version>
                <qits.nowhere-app-pacts-qits-edge-service.version>2026.1001.1</qits.nowhere-app-pacts-qits-edge-service.version>
                <qits.eventstream.version>2026.1018.151251</qits.eventstream.version>
              </properties>
            </project>
            """;

    /** qits-system's root pom with both pins the runner and golden-master closures read. */
    private static final String SYSTEM_PINS_POM = """
            <project>
              <properties>
                <qits.system-runner-protocol.version>2026.930.132340</qits.system-runner-protocol.version>
                <qits.runner.version>2026.1029.234609</qits.runner.version>
              </properties>
            </project>
            """;

    private ScriptedRunner contractRunner() {
        return new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.contains("rev-parse -q --verify refs/tags/2026.1028.12758")) {
                // The tag is gone; the release commit is not.
                return ScriptedRunner.failed();
            }
            if (line.contains("rev-parse -q --verify refs/tags/")) {
                return ScriptedRunner.ok("deadbeef");
            }
            if (line.contains(" log --all ")) {
                return ScriptedRunner.ok(
                        "0123abcd bump(qits-1): quotes release(2026.1028.12758): in passing",
                        "6dbeb40a release(2026.1028.12758): qits-1690: a rolled-back deployment");
            }
            if (line.contains("ls-tree --name-only 2026.1021.191659:pacts")) {
                return ScriptedRunner.ok("qits-idp-frontend_qits-ci-service.json",
                        "qits-idp-frontend_qits-ui-components-jslib_qits-edge-service.json");
            }
            if (line.contains("ls-tree --name-only 6dbeb40a:pacts")) {
                return ScriptedRunner.ok("qits-deployments-goservice_qits-edge-service.json");
            }
            if (line.contains("show 2026.1021.191659:.config/qits/release.yml")) {
                return ScriptedRunner.ok("contracts:", "  application: qits-idp");
            }
            if (line.contains("ls-tree --name-only 2026.1027.165632:golden-masters")) {
                return ScriptedRunner.ok("index.json");
            }
            if (line.startsWith("git") && line.contains(" show ")) {
                return ScriptedRunner.failed("fatal: invalid object name");
            }
            if (line.startsWith("docker create")) {
                return ScriptedRunner.ok("cid-7");
            }
            // The file repository holds nothing yet; everything else just works.
            return ScriptedRunner.ok();
        });
    }

    private Boot contractBoot(ScriptedRunner runner) throws IOException {
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_MACHINE_AUTH", "0",
                "QITS_DOMAIN", "qits-dev.eu",
                "QITS_SRC", temp.resolve("src").toString())),
                new RunLog(temp.resolve("run.log")), runner, new CannedHttp());
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        boot.state.srcDir = temp.resolve("src");
        boot.state.wrapperDir = temp;
        // Any Maven seed image's poms will do; certificates moved to Go (qits-3708).
        Path edge = Files.createDirectories(boot.state.repoDir("idp"));
        Files.writeString(edge.resolve("pom.xml"), EDGE_POM, StandardCharsets.UTF_8);
        Path system = Files.createDirectories(boot.state.repoDir("system"));
        Files.writeString(system.resolve("pom.xml"), SYSTEM_PINS_POM, StandardCharsets.UTF_8);
        return boot;
    }

    /**
     * <b>From the seed images' poms to a packed jar, with no server</b>: each pin a seed image's
     * poms carry is found in the consumer's checkout — the tag, or the {@code release(<version>):}
     * commit when the tag is gone — its {@code pacts/} archived, copied in and deployed into the
     * file repository from a container on no network. A consumer this boot clones nothing of is
     * said, not guessed; golden masters are the other phase's.
     */
    @Test
    void thePactsTheSeedImagesPinArePackedFromTheConsumersReleases() throws Exception {
        ScriptedRunner runner = contractRunner();
        Boot boot = contractBoot(runner);
        Recorder ctx = new Recorder();

        new SeedPhases(boot).seedPacts().action().run(ctx);

        List<String> create = runner.argv.stream()
                .filter(command -> command.size() > 1 && command.get(1).equals("create"))
                .findFirst().orElseThrow();
        assertThat(create).doesNotContain("--network")
                .containsSubsequence("-v", "qits-maven-seed:/repo");
        String script = create.getLast();
        assertThat(script)
                .contains("-DartifactId=qits-idp-frontend-pacts-qits-edge-service"
                        + " -Dversion=2026.1021.191659")
                .contains("'-DgeneratePom.description=qits-idp pacts with qits-edge-service"
                        + " (contracts)'")
                .contains("-DartifactId=qits-deployments-goservice-pacts-qits-edge-service"
                        + " -Dversion=2026.1028.12758")
                // No release.yml read for that one: the description falls back to the repository.
                .contains("'-DgeneratePom.description=qits-deployments-goservice pacts with"
                        + " qits-edge-service (contracts)'")
                .doesNotContain("golden-masters").doesNotContain("nowhere");
        // The bytes are archives of the consumers' checkouts at the release — the commit, where
        // the tag is gone, and never the one that merely quotes it.
        assertThat(runner.lines()).anyMatch(line -> line.equals("git -C "
                + boot.state.repoDir("spa-idp") + " archive --format=tar -o "
                + boot.state.srcDir.resolve(".exports")
                        .resolve("qits-idp-frontend-pacts-qits-edge-service@2026.1021.191659.tar")
                + " 2026.1021.191659 -- pacts"));
        assertThat(runner.lines()).anyMatch(line -> line.startsWith("git -C "
                + boot.state.repoDir(PlatformModel.DEPLOYMENTS) + " archive") && line.contains(" 6dbeb40a -- pacts"));
        assertThat(runner.lines()).anyMatch(line -> line.startsWith("docker cp ") && line.endsWith(
                "cid-7:/tmp/qits-idp-frontend-pacts-qits-edge-service@2026.1021.191659.tar"));
        assertThat(runner.lines()).contains("docker start -a cid-7");
        assertThat(ctx.logs).anyMatch(line -> line.contains("qits-nowhere-app-pacts-qits-edge-service")
                && line.contains("no repository this boot clones"));
    }

    /** The golden masters the same poms pin, by the same route, into the same file repository. */
    @Test
    void theGoldenMastersTheSeedImagesPinArePackedFromTheProvidersTags() throws Exception {
        ScriptedRunner runner = contractRunner();
        Boot boot = contractBoot(runner);

        new SeedPhases(boot).seedGoldenMasters().action().run(new Recorder());

        String script = runner.argv.stream()
                .filter(command -> command.size() > 1 && command.get(1).equals("create"))
                .findFirst().orElseThrow().getLast();
        assertThat(script).contains("-DartifactId=qits-idp-golden-masters"
                        + " -Dversion=2026.1027.165632")
                .contains("'-DgeneratePom.description=qits-idp golden masters (contracts)'")
                .contains("-Durl=file:///repo")
                .doesNotContain("-pacts-");
        assertThat(runner.lines()).anyMatch(line -> line.startsWith("git -C "
                + boot.state.repoDir("idp") + " archive")
                && line.endsWith(" 2026.1027.165632 -- golden-masters"));
    }

    // --- the seed image preflight (qits-889) -----------------------------------------------------

    private static final String EVENTSTREAM_JAR =
            "eu/wohlben/qits/qits-eventstream/2026.1018.151251/qits-eventstream-2026.1018.151251.jar";

    /** A two-module reactor: the root manages, the service module pins. */
    private Path edgeReactor() throws IOException {
        Path repo = Files.createDirectories(temp.resolve("src/qits-edge-service"));
        Files.writeString(repo.resolve("pom.xml"), """
                <project>
                  <groupId>eu.wohlben</groupId>
                  <artifactId>qits</artifactId>
                  <version>2026.1030.40907</version>
                  <properties>
                    <qits.eventstream.version>2026.1018.151251</qits.eventstream.version>
                    <qits.idp-golden-masters.version>2026.1027.165632</qits.idp-golden-masters.version>
                  </properties>
                  <dependencyManagement><dependencies>
                    <dependency>
                      <groupId>eu.wohlben.qits</groupId>
                      <artifactId>qits-idp-golden-masters</artifactId>
                      <version>${qits.idp-golden-masters.version}</version>
                      <scope>test</scope>
                    </dependency>
                  </dependencies></dependencyManagement>
                </project>
                """, StandardCharsets.UTF_8);
        Path service = Files.createDirectories(repo.resolve("service"));
        Files.writeString(service.resolve("pom.xml"), """
                <project>
                  <parent><groupId>eu.wohlben</groupId><artifactId>qits</artifactId>
                    <version>2026.1030.40907</version></parent>
                  <groupId>eu.wohlben.qits</groupId>
                  <artifactId>qits-edge-service</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>${project.groupId}</groupId>
                      <artifactId>qits-eventstream</artifactId>
                      <version>${qits.eventstream.version}</version>
                    </dependency>
                    <dependency>
                      <groupId>eu.wohlben.qits</groupId>
                      <artifactId>qits-idp-golden-masters</artifactId>
                    </dependency>
                  </dependencies>
                </project>
                """, StandardCharsets.UTF_8);
        // A fixture pom under src/ is no module, and a build directory is no source.
        Path fixture = Files.createDirectories(service.resolve("src/test/resources/fixture"));
        Files.writeString(fixture.resolve("pom.xml"), """
                <project><dependencies><dependency><groupId>eu.wohlben.qits</groupId>
                <artifactId>qits-fixture</artifactId><version>1</version></dependency>
                </dependencies></project>
                """, StandardCharsets.UTF_8);
        return repo;
    }

    /**
     * <b>Every coordinate the reactor pins, asked of the volume in ONE container, and every missing
     * one named in the refusal</b> — with its scope and the pom that pins it — before a native
     * build that would have died on the first of them.
     */
    @Test
    void aSeedImageWhoseCoordinatesTheVolumeLacksStopsWithTheWholeList() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command ->
                ScriptedRunner.ok(EVENTSTREAM_JAR));
        Boot boot = new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log")),
                runner, new CannedHttp());
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        Path repo = edgeReactor();

        assertThatThrownBy(() -> new SeedPhases(boot).mavenPreflight(
                new Recorder(), "edge", repo))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits/edge cannot be built: 1 of the qits coordinates")
                .hasMessageContaining("qits-idp-golden-masters:2026.1027.165632 (test, service/pom.xml)")
                .hasMessageNotContaining("qits-eventstream:")
                .hasMessageNotContaining("qits-fixture");
        assertThat(runner.argv).singleElement().satisfies(command -> {
            assertThat(command).startsWith("docker", "run", "--rm", "-v", "qits-maven-seed:/repo:ro");
            assertThat(command.getLast()).contains("[ -f '/repo/" + EVENTSTREAM_JAR + "' ]")
                    .contains("qits-idp-golden-masters-2026.1027.165632.jar");
        });
    }

    /** All there: the phase goes on to its build, having said so. */
    @Test
    void aSeedImageWhoseCoordinatesAreAllThereGoesOn() throws Exception {
        String goldenMasters = "eu/wohlben/qits/qits-idp-golden-masters/2026.1027.165632/"
                + "qits-idp-golden-masters-2026.1027.165632.jar";
        ScriptedRunner runner = new ScriptedRunner(command ->
                ScriptedRunner.ok(EVENTSTREAM_JAR, goldenMasters));
        Boot boot = new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log")),
                runner, new CannedHttp());
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        Recorder ctx = new Recorder();

        new SeedPhases(boot).mavenPreflight(ctx, "edge", edgeReactor());

        assertThat(ctx.logs).anyMatch(line -> line.contains("all 2 qits coordinates"));
    }

    /** A probe that could not run is a stop with docker's words, never "everything is missing". */
    @Test
    void aProbeThatCannotRunIsNotReadAsEveryJarMissing() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command ->
                ScriptedRunner.failed("Cannot connect to the Docker daemon"));
        Boot boot = new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log")),
                runner, new CannedHttp());
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        Path repo = edgeReactor();

        assertThatThrownBy(() -> new SeedPhases(boot).mavenPreflight(
                new Recorder(), "edge", repo))
                .hasMessageContaining("asking the qits-maven-seed volume for 2 coordinates failed")
                .hasMessageNotContaining("cannot be built");
    }

    /** The refusal is null when nothing is missing, and names type and classifier when it is. */
    @Test
    void thePreflightRefusalNamesEveryMissingCoordinate() {
        eu.wohlben.qits.cli.bootstrap.platform.MavenPins.Coordinate jar =
                new eu.wohlben.qits.cli.bootstrap.platform.MavenPins.Coordinate(
                        "qits-eventstream", "1", "jar", "", "compile", "pom.xml");
        eu.wohlben.qits.cli.bootstrap.platform.MavenPins.Coordinate bom =
                new eu.wohlben.qits.cli.bootstrap.platform.MavenPins.Coordinate(
                        "qits-bom", "2", "pom", "", "import", "pom.xml");

        assertThat(SeedPhases.preflightRefusal("ci", List.of(jar),
                List.of(jar.repositoryPath()))).isNull();
        assertThat(SeedPhases.preflightRefusal("ci", List.of(jar, bom), List.of()))
                .contains("2 of the qits coordinates")
                .contains("  qits-eventstream:1 (compile, pom.xml)")
                .contains("  qits-bom:2:pom (import, pom.xml)");
    }

    /**
     * Only the seed images that are Maven builds are checked: the database image is a FROM line,
     * and the git host, the workspaces service, the registry, the gateway, qits-dns and the projects
     * service Go builds (qits-3155, qits-3354, qits-3560, qits-3284, qits-3256, qits-3398).
     */
    /** release-tools.Dockerfile as committed in qits-build-images-oci (qits-4061), cut down. */
    private static final String RELEASE_TOOLS = """
            ARG QITS_DOMAIN
            ARG QITS_RELEASE_IMAGE=registry.qits.${QITS_DOMAIN}/qits/qits-release:2026.1211.214314
            ARG CI_SLOT_IMAGE
            FROM ${QITS_RELEASE_IMAGE} AS qits-release
            FROM ${CI_SLOT_IMAGE} AS release-tools
            COPY --from=qits-release /work/qits-release-service /usr/local/bin/qits-release-service
            FROM release-tools
            """;

    /**
     * <b>The release-tools image starts from this run's own builds</b> (qits-4061): the seed
     * qits-release image and ci-slot, never a registry. A file whose bases changed shape is
     * refused.
     */
    @Test
    void theReleaseToolsImageIsBuiltFromTheSeedReleaseImageAndCiSlot() {
        String local = SeedPhases.releaseToolsDockerfile(RELEASE_TOOLS, "rt",
                SeedPhases.RELEASE_SEED_IMAGE, "qits/build-images/ci-slot:latest");

        assertThat(local).contains("ARG QITS_RELEASE_IMAGE=qits/release:latest\n")
                .contains("ARG CI_SLOT_IMAGE=qits/build-images/ci-slot:latest\n")
                .doesNotContain("registry.qits.");
        assertThatThrownBy(() -> SeedPhases.releaseToolsDockerfile(
                "FROM registry.qits.x/qits/qits-release:1\n", "rt", SeedPhases.RELEASE_SEED_IMAGE,
                "qits/build-images/ci-slot:latest"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QITS_RELEASE_IMAGE");
        assertThat(SeedPhases.RELEASE_TOOLS_IMAGE).isEqualTo("qits/build-images/release-tools");
    }

    @Test
    void theMavenSeedImagesAreTheCoreLessTheDatabaseAndTheGoBuilds() {
        assertThat(SeedPhases.mavenSeedImages()).containsExactlyElementsOf(
                PlatformModel.CORE.stream().filter(name -> !name.equals("oci-postgresql"))
                        .filter(name -> !name.equals(PlatformModel.GITHOST))
                        .filter(name -> !name.equals(PlatformModel.WORKSPACES))
                        .filter(name -> !name.equals(PlatformModel.ARTIFACTS))
                        .filter(name -> !name.equals(PlatformModel.EVENTS))
                        .filter(name -> !name.equals(PlatformModel.CERTIFICATES))
                        .filter(name -> !name.equals(PlatformModel.PROJECTS))
                        .filter(name -> !name.equals(PlatformModel.DEPLOYMENTS))
                        .filter(name -> !name.equals(PlatformModel.NETWORK_ACCESS))
                        .filter(name -> !name.equals("gateway"))
                        .filter(name -> !name.equals("dns"))
                        .filter(name -> !name.equals(PlatformModel.MAINTENANCE))
                        .filter(name -> !name.equals(PlatformModel.RELEASE)).toList());
    }

    /**
     * <b>maven-seed resolves what it did not build from the file repository</b> — the golden
     * masters the contracts kits compile against — never from the live registry its poms default
     * to. Every seed library is published whole (qits-4264: the container orchestrator's client,
     * the one module-shaped entry, left with the service).
     */
    @Test
    void theMavenSeedResolvesFromTheFileRepository() {
        String script = SeedPhases.seedScript(Map.of());

        assertThat(script.lines().filter(line -> line.startsWith("cd /src-")))
                .allSatisfy(line -> assertThat(line)
                        .contains(" -Dqits.maven.repository.url=file:///repo")
                        .doesNotContain(" -pl "));
        assertThat(script).doesNotContain("/src-containers ");
        assertThat(script).contains("cd /src-containers-driver && mvn -B -ntp deploy -DskipTests");
    }

    // --- the runner library (qits-1547) ----------------------------------------------------------

    /**
     * The runner library from its tags, whole, its module poms' test scope stripped first — in
     * the container's copy — and one deploy per version into the file repository, resolving qits
     * jars from the same volume.
     */
    @Test
    void theRunnerLibraryIsBuiltFromItsTagsWithItsTestScopeStripped() {
        String script = SeedPhases.runnerScript(List.of("2026.1023.80958", "2026.1023.52004"));

        assertThat(script).startsWith("set -eu\n");
        assertThat(script.split("rm -rf /cache/repository", -1)).hasSize(2);
        assertThat(script.lines().filter(line -> line.startsWith("cd ")).toList()).containsExactly(
                "cd /src@2026.1023.80958 && mvn -B -ntp -s /root/.m2/settings.xml deploy"
                        + " -DskipTests -Dmaven.repo.local=/cache/repository"
                        + " -Dqits.maven.repository.url=file:///repo"
                        + " -DaltDeploymentRepository=seed::default::file:///repo",
                "cd /src@2026.1023.52004 && mvn -B -ntp -s /root/.m2/settings.xml deploy"
                        + " -DskipTests -Dmaven.repo.local=/cache/repository"
                        + " -Dqits.maven.repository.url=file:///repo"
                        + " -DaltDeploymentRepository=seed::default::file:///repo");
        assertThat(script).contains("<url>file:///repo</url>").doesNotContain("qits::default::")
                .doesNotContain("<server>");
        // The strip comes before each tree's build, and never touches the root pom.
        assertThat(script).containsSubsequence(SeedPhases.stripTestDependencies("/src@2026.1023.80958"),
                "cd /src@2026.1023.80958");
        assertThat(SeedPhases.stripTestDependencies("/src@v")).contains("-mindepth 2")
                .contains("scope>test<");
    }

    /** The strip removes a test dependency and keeps the compile one beside it. */
    @Test
    void theTestScopeStripRemovesOnlyTestDependencies() throws Exception {
        Path module = Files.createDirectories(temp.resolve("tree/runner-protocol"));
        Files.writeString(temp.resolve("tree/pom.xml"), "<project><dependencyManagement>"
                + "<dependency><artifactId>managed</artifactId><scope>test</scope></dependency>"
                + "</dependencyManagement></project>", StandardCharsets.UTF_8);
        Files.writeString(module.resolve("pom.xml"), "<project><dependencies>\n"
                + "<dependency>\n<artifactId>keep</artifactId>\n</dependency>\n"
                + "<dependency>\n<artifactId>qits-ci-runner-protocol</artifactId>\n"
                + "<scope>test</scope>\n</dependency>\n"
                + "<dependency>\n<artifactId>also-kept</artifactId>\n<scope>compile</scope>\n"
                + "</dependency>\n</dependencies></project>", StandardCharsets.UTF_8);

        Process strip = new ProcessBuilder("sh", "-c",
                SeedPhases.stripTestDependencies(temp.resolve("tree").toString()))
                .redirectErrorStream(true).start();
        assertThat(strip.waitFor()).isZero();

        assertThat(Files.readString(module.resolve("pom.xml"))).contains("keep", "also-kept")
                .doesNotContain("qits-ci-runner-protocol");
        assertThat(Files.readString(temp.resolve("tree/pom.xml"))).contains("managed");
    }

    // --- what phase 1 resolves through, and what store-seed presents (qits-889) -----------------

    /**
     * <b>The phase-1 settings resolve qits jars from the volume and nothing else of the
     * platform's</b>: one exact-id mirror of {@code qits-maven} to {@code file:///repo}, Central
     * left as it is, and no {@code <server>} — nothing in phase 1 deploys to a server.
     */
    @Test
    void thePhaseOneSettingsMirrorTheQitsRepositoryToTheVolume() {
        String settings = SeedPhases.seedSettings();

        assertThat(settings).contains("<id>qits-maven</id>")
                .contains("<mirrorOf>qits-maven</mirrorOf>")
                .contains("<url>file:///repo</url>")
                .doesNotContain("<servers>").doesNotContain("central")
                .doesNotContain("qits-artifacts").doesNotContain("qits-platform-mirror");
    }

    /** {@code bearerOf} is still what the container masking reads a header value through. */
    @Test
    void theBearerOfAHeaderIsItsTokenAlone() {
        assertThat(SeedPhases.bearerOf(null)).isEmpty();
        assertThat(SeedPhases.bearerOf("Bearer t")).isEqualTo("t");
        assertThat(SeedPhases.bearerOf("t")).isEqualTo("t");
    }

    private static final String STORE = "http://prod-qits-artifacts-goservice:8080/artifacts/maven/maven";

    /**
     * <b>store-seed: the whole {@code eu/wohlben/qits} subtree, one PUT per file, the bearer on
     * every request.</b> Asked for first with a HEAD, so a coordinate the store holds is never
     * written again (immutable release paths answer different bytes with a 403); metadata never
     * sent (the store derives it and discards a client's); checksums with their file; poms last.
     */
    @Test
    void theStoreSeedScriptUploadsTheSubtreeUnderTheBearer() {
        String script = SeedPhases.storeSeedScript(STORE, "Bearer publish-token");

        assertThat(script).startsWith("set -eu\n")
                .contains("base='" + STORE + "'\n")
                .contains("cat > /tmp/auth <<'AUTH'\nAuthorization: Bearer publish-token\nAUTH\n")
                .contains("cd /repo\n")
                .contains("find eu/wohlben/qits -type f ! -name 'maven-metadata*'")
                .contains("! -name '*.sha1'")
                .contains("find eu/wohlben/qits -type f -name '*.pom' | sort >> /tmp/files");
        // Every request presents the header file: the HEAD and each PUT.
        assertThat(script).contains("-I -H @/tmp/auth \"$base/$f\"")
                .contains("-T \"$1\" -H @/tmp/auth \"$base/$1\"");
        // Held is left alone, absent is uploaded, anything else stops the phase.
        assertThat(script).contains("200) held=$((held + 1)); continue ;;")
                .contains("404) ;;")
                .contains("asking the store for $f answered $code\" >&2; exit 1");
        assertThat(script).contains("for sum in md5 sha1 sha256 sha512; do");
        // The bearer is in the header file and nowhere on a command line.
        assertThat(script.lines().filter(line -> line.contains("publish-token"))).hasSize(1);
        // Non-poms before poms: the pom is what a presence check reads as published.
        assertThat(script.indexOf("! -name '*.pom' | sort > /tmp/files"))
                .isLessThan(script.indexOf("-name '*.pom' | sort >> /tmp/files"));
    }

    /** No credential is no script: the store is never published to bare. */
    @Test
    void theStoreSeedRefusesToBuildABareUpload() {
        assertThatThrownBy(() -> SeedPhases.storeSeedScript(STORE, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("never published to bare");
        assertThatThrownBy(() -> SeedPhases.storeSeedScript(STORE, " "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** The container: on qits-net to reach the store, the volume read-only. */
    @Test
    void theStoreSeedContainerReadsTheVolumeOnQitsNet() {
        List<String> create = SeedPhases.storeSeedCommand(STORE, "Bearer t");

        assertThat(create).containsSubsequence("docker", "create", "--network", "qits-net")
                .containsSubsequence("-v", "qits-maven-seed:/repo:ro")
                .doesNotContain("qits-maven-cache:/cache");
        assertThat(create.getLast()).isEqualTo(SeedPhases.storeSeedScript(STORE, "Bearer t"));
    }

    /**
     * <b>The script, run.</b> A fake curl answers HEAD 200 for one held jar and 404 for the rest:
     * the held one and its checksum are not PUT, the absent ones are — with their checksums,
     * poms last — and metadata is never sent.
     */
    @Test
    void theStoreSeedScriptSkipsHeldFilesAndUploadsTheRest() throws Exception {
        Path repo = Files.createDirectories(temp.resolve("repo/eu/wohlben/qits/qits-a/1"));
        Files.writeString(repo.resolve("qits-a-1.jar"), "a");
        Files.writeString(repo.resolve("qits-a-1.jar.sha1"), "s");
        Files.writeString(repo.resolve("qits-a-1.pom"), "p");
        Files.writeString(repo.resolve("qits-a-1.pom.md5"), "m");
        Files.writeString(repo.getParent().resolve("maven-metadata.xml"), "x");
        Path held = Files.createDirectories(temp.resolve("repo/eu/wohlben/qits/qits-b/2"));
        Files.writeString(held.resolve("qits-b-2.jar"), "b");
        Files.writeString(held.resolve("qits-b-2.jar.sha1"), "s");
        Path bin = Files.createDirectories(temp.resolve("bin"));
        Path log = temp.resolve("curl.log");
        Files.writeString(bin.resolve("curl"), """
                #!/bin/sh
                url=""; put=""; head=""
                for a in "$@"; do
                  case "$a" in http*) url="$a" ;; -I) head=1 ;; esac
                done
                prev=""
                for a in "$@"; do [ "$prev" = "-T" ] && put="$a"; prev="$a"; done
                if [ -n "$head" ]; then
                  echo "HEAD $url" >> %1$s
                  case "$url" in *qits-b-2.jar) printf 200 ;; *) printf 404 ;; esac
                else
                  echo "PUT $put" >> %1$s
                fi
                """.formatted(log));
        bin.resolve("curl").toFile().setExecutable(true);
        String script = SeedPhases.storeSeedScript(STORE, "Bearer t")
                .replace("/tmp/", temp + "/")
                .replace("cd /repo\n", "cd " + temp.resolve("repo") + "\n");

        ProcessBuilder builder = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true);
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        Process run = builder.start();
        String out = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(run.waitFor()).as(out).isZero();

        assertThat(out).contains("store-seed: 2 uploaded, 1 already held");
        List<String> puts = Files.readAllLines(log).stream()
                .filter(line -> line.startsWith("PUT ")).toList();
        assertThat(puts).containsExactly(
                "PUT eu/wohlben/qits/qits-a/1/qits-a-1.jar",
                "PUT eu/wohlben/qits/qits-a/1/qits-a-1.jar.sha1",
                "PUT eu/wohlben/qits/qits-a/1/qits-a-1.pom",
                "PUT eu/wohlben/qits/qits-a/1/qits-a-1.pom.md5");
        assertThat(Files.readString(log)).doesNotContain("maven-metadata");
    }

    /** An empty volume is said, not failed: there is nothing to upload. */
    @Test
    void theStoreSeedScriptSaysSoWhenTheVolumeIsEmpty() throws Exception {
        Path empty = Files.createDirectories(temp.resolve("empty"));
        String script = SeedPhases.storeSeedScript(STORE, "Bearer t")
                .replace("/tmp/", temp + "/").replace("cd /repo\n", "cd " + empty + "\n");

        Process run = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start();
        String out = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(run.waitFor()).isZero();
        assertThat(out).contains(SeedPhases.STORE_SEED_EMPTY);
    }

    // --- the qits CLI (qits-4726) ----------------------------------------------------------------

    /**
     * Whole copies of files of qits-platform-access-monorepo, docker/Dockerfile and go.mod:
     * {@code qits-platform-access-monorepo.Dockerfile} is release 2026.1222.95213 (main, 79d0df65);
     * {@code .one-file.*} is c5780d6e of external/qits-4482-one-file, where a Go program carries
     * the Java CLI; {@code .go.*} is 9b0013f5 of external/qits-4482-java-frozen, which is only Go.
     * A build here cannot read that repository: copy them again when it changes them.
     */
    private static String cliFile(String name) throws IOException {
        return Files.readString(Path.of("src/test/resources/seed-dockerfiles/"
                + "qits-platform-access-monorepo." + name), StandardCharsets.UTF_8);
    }

    private static List<String> cliBuildLines(String dockerfile) {
        return dockerfile.lines().filter(line -> !line.strip().startsWith("#")
                && !line.startsWith("ARG ")).toList();
    }

    private static void assertCliSeedAsksNoPlatformHost(String seed) {
        assertThat(seed)
                .contains("COPY --from=qits-m2 /eu/wohlben/qits/toolchain/x86_64-linux-musl-native/"
                        + "11.2.1/x86_64-linux-musl-native-11.2.1.tgz /musl.tgz\n")
                .contains("COPY --from=qits-m2 /eu/wohlben/qits/toolchain/zlib/1.3.1/"
                        + "zlib-1.3.1.tar.gz /zlib.tar.gz\n")
                .contains("QITS_MAVEN_REPOSITORY_URL:-file:///qits-m2}")
                .contains("ARG TOOLCHAIN_BASE=quay.io/quarkus/");
        assertThat(cliBuildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits."));
    }

    /** The released CLI: tarball ARGs that name another ARG, and no Go stage. */
    @Test
    void theCliOfTodayIsBuiltFromTheVolume() throws IOException {
        String seed = SeedPhases.qitsCliDockerfile(cliFile("Dockerfile"), "cli", List.of());

        assertCliSeedAsksNoPlatformHost(seed);
        assertThat(seed).doesNotContain("go mod");
    }

    /** The CLI of qits-4482: its Go stages take the platform's module from the volume too. */
    @Test
    void theOneFileCliTakesItsGoModuleFromTheVolume() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(cliFile("one-file.go.mod.fixture"));
        String seed = SeedPhases.qitsCliDockerfile(cliFile("one-file.Dockerfile"), "cli", modules);
        String edit = "go mod edit -replace=qits.wohlben.eu/qits-integrations-golib="
                + "/qits-m2/go/qits-integrations-golib@2026.1222.115353";

        assertThat(modules).extracting(GoSeed.Module::repository)
                .containsExactly("qits-integrations-golib");
        assertThat(ESTATE.sourceRepos()).as("the boot clones the module's repository")
                .contains(PlatformModel.sourceNameOf("qits-integrations-golib"));
        assertCliSeedAsksNoPlatformHost(seed);
        assertThat(seed)
                .contains("FROM docker.io/library/golang:")
                .contains(edit + "; \\\n    GOPROXY=https://proxy.golang.org,off go mod download\n")
                .contains(edit + " && \\\n    set -eu; \\\n    export GOPROXY=off;")
                .doesNotContain("qits-netrc");
    }

    /** The CLI without Java: no Maven and no tarball, only Go and the platform's module. */
    @Test
    void theGoCliIsBuiltWithoutMaven() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(cliFile("go.go.mod.fixture"));
        String seed = SeedPhases.qitsGoCliDockerfile(cliFile("go.Dockerfile"), "cli", modules);
        String edit = "go mod edit -replace=qits.wohlben.eu/qits-integrations-golib="
                + "/qits-m2/go/qits-integrations-golib@2026.1222.131132";

        assertThat(cliBuildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits.") || line.contains("mvnw"));
        assertThat(seed)
                .contains("FROM docker.io/library/golang:")
                .contains("FROM registry.access.redhat.com/ubi9/ubi-minimal:")
                .contains("AS service\n").contains("FROM scratch AS binary\n")
                .contains("ARG QITS_VERSION\n")
                .contains(edit + "; \\\n    GOPROXY=https://proxy.golang.org,off go mod download\n")
                .contains(edit + " && \\\n    set -eu; \\\n    version=");
    }

    // --- the qits CLI in the workspace base (qits-4393) ------------------------------------------

    /**
     * Whole copies of files of qits-workspace-oci: {@code .pom-pin.*} is release 2026.1222.135321,
     * which downloads the CLI at its pom's version; {@code .image-pin.Dockerfile} is
     * external/qits-4393-go-cli, which copies the CLI out of an image.
     */
    private static String workspaceBaseFile(String name) throws IOException {
        return Files.readString(Path.of("src/test/resources/seed-dockerfiles/"
                + "qits-workspace-oci." + name), StandardCharsets.UTF_8);
    }

    /** A base whose pom pins the CLI takes the binary out of the build context. */
    @Test
    void aWorkspaceBaseWithThePomPinIsBuiltWithTheSeedsBinary() throws IOException {
        String committed = workspaceBaseFile("pom-pin.Dockerfile");
        SeedPhases.CliPin pin = SeedPhases.cliPin(committed,
                workspaceBaseFile("pom-pin.pom.xml.fixture"), "base");
        String seed = SeedPhases.workspaceBaseDockerfile(committed, "base", "browser:1", pin);

        assertThat(pin).isEqualTo(new SeedPhases.CliPin("2026.1222.95213", false));
        assertThat(seed)
                .contains("ARG BROWSER_BASE=browser:1\n")
                .contains("COPY --chmod=0755 qits /usr/local/bin/qits\nRUN qits --help >/dev/null "
                        + "&& echo \"qits=2026.1222.95213\" > /etc/qits-cli-version\n")
                .doesNotContain("qits-cli-pin/pom.xml");
    }

    /** A base that pins the CLI's image takes it from this run's own build of that image. */
    @Test
    void aWorkspaceBaseWithTheImagePinIsBuiltOnTheSeedsImage() throws IOException {
        String committed = workspaceBaseFile("image-pin.Dockerfile");
        SeedPhases.CliPin pin = SeedPhases.cliPin(committed, null, "base");
        String seed = SeedPhases.workspaceBaseDockerfile(committed, "base", "browser:1", pin);

        assertThat(pin).isEqualTo(new SeedPhases.CliPin("2026.1222.95213", true));
        assertThat(seed)
                .contains("ARG BROWSER_BASE=browser:1\n")
                .contains("ARG QITS_CLI_IMAGE=" + SeedPhases.CLI_IMAGE + ":2026.1222.95213\n")
                .contains("COPY --from=qits-cli ");
    }

    /** No pin, another image, no release: the boot stops and names the base. */
    @Test
    void aWorkspaceBaseWithoutAReadableCliPinStopsTheBoot() {
        assertThatThrownBy(() -> SeedPhases.cliPin("FROM scratch\n", null, "the base"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the base has neither");
        for (String image : List.of("qits/other:1", SeedPhases.CLI_IMAGE + ":${V}",
                SeedPhases.CLI_IMAGE)) {
            assertThatThrownBy(() -> SeedPhases.cliPin("ARG QITS_CLI_IMAGE=registry.qits.x/" + image
                    + "\n", "<project/>", "the base"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("the base pins `ARG QITS_CLI_IMAGE=");
        }
        assertThatThrownBy(() -> SeedPhases.workspaceBaseDockerfile(
                "ARG BROWSER_BASE=x:1\nFROM ${BROWSER_BASE}\n", "the base", "browser:1",
                new SeedPhases.CliPin("1", false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the base neither downloads nor copies");
    }

    // --- the toolchain the musl builder image is made of -----------------------------------------

    /**
     * <b>The musl builder image is the toolchain stages of the runner's own Dockerfile</b>
     * (qits-3883), on quay.io's base and with the tarballs out of the volume. The compile stage
     * names the platform's registry in a RUN; it is cut away, not excused.
     */
    @Test
    void theMuslBuilderIsBuiltFromTheToolchainStagesOfTheRunnersDockerfile() throws IOException {
        String committed = Files.readString(Path.of("src/test/resources/seed-dockerfiles/"
                + "qits-system-runner-daemon.Dockerfile"));

        String dockerfile = SeedPhases.muslBuilderDockerfile(committed);

        assertThat(dockerfile.lines().filter(line -> line.startsWith("FROM "))).containsExactly(
                "FROM scratch AS tarballs", "FROM ${TOOLCHAIN_BASE} AS toolchain");
        assertThat(dockerfile).contains("\nARG TOOLCHAIN_BASE=quay.io/quarkus/")
                .contains("\nCOPY --from=qits-m2 /eu/wohlben/qits/toolchain/zlib/1.3.1/")
                .doesNotContain("\nADD ").doesNotContain("package -Dnative -DskipTests");
        assertThatThrownBy(() -> SeedPhases.muslBuilderDockerfile(
                committed.replace(" AS toolchain\n", " AS tools\n")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-system-runner-daemon/docker/Dockerfile has no")
                .hasMessageContaining("AS toolchain");
    }

    private static final String MUSL_DOCKERFILE = """
            #   x86_64-linux-musl-native.tgz  89080066 B  sha256 eb1db6f0f3c2bdbdbfb993d7ef7e2eeef82ac1259f6a6e1757c33a97dbcef3ad
            #   zlib-1.3.1.tar.gz              1512791 B  sha256 9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23
            #   docker build --build-arg MUSL_URL=https://more.musl.cc/11.2.1/x86_64-linux-musl/x86_64-linux-musl-native.tgz \\
            #                --build-arg ZLIB_URL=https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.gz \\
            ARG MUSL_URL=http://registry.dev.localhost:8080/artifacts/maven/maven/eu/wohlben/qits/toolchain/x86_64-linux-musl-native/11.2.1/x86_64-linux-musl-native-11.2.1.tgz
            ARG ZLIB_URL=http://registry.dev.localhost:8080/artifacts/maven/maven/eu/wohlben/qits/toolchain/zlib/1.3.1/zlib-1.3.1.tar.gz
            """;

    private static List<MuslToolchain.Tarball> bothTarballs() {
        return MuslToolchain.read(MUSL_DOCKERFILE, SeedPhases.MUSL_BUILDER_ORIGIN);
    }

    /**
     * <b>Downloaded, CHECKED, and only then published.</b> The pin comes from the repository that
     * consumes the bytes, and it is verified before the upload rather than after: a registry is
     * forever, and a truncated ninety-megabyte download from a community host would be a builder
     * image that fails for everyone afterwards.
     */
    @Test
    void theToolchainSeedVerifiesEachTarballBeforeItPublishesIt() {
        String script = SeedPhases.toolchainScript(bothTarballs());

        assertThat(script).startsWith("set -eu\n");
        assertThat(script).contains(
                "curl -fsSL --retry 3 --retry-delay 5 -o /tmp/x86_64-linux-musl-native-11.2.1.tgz"
                        + " 'https://more.musl.cc/11.2.1/x86_64-linux-musl/"
                        + "x86_64-linux-musl-native.tgz'");
        assertThat(script).contains(
                "echo \"eb1db6f0f3c2bdbdbfb993d7ef7e2eeef82ac1259f6a6e1757c33a97dbcef3ad  "
                        + "/tmp/x86_64-linux-musl-native-11.2.1.tgz\" | sha256sum -c -");
        // The check is BEFORE the deploy for every tarball, not once at the end.
        assertThat(script.indexOf("sha256sum -c -"))
                .isLessThan(script.indexOf("deploy-file"));
    }

    /**
     * <b>Into the FILE repository only (qits-889)</b>, with no settings file: the plugin comes from
     * Maven Central direct and the store gets the tarballs from {@code store-seed}.
     */
    @Test
    void theToolchainReachesTheFileRegistryAndNothingElse() {
        String script = SeedPhases.toolchainScript(bothTarballs());

        assertThat(script).contains("-DrepositoryId=seed -Durl=file:///repo")
                .doesNotContain("-DrepositoryId=qits").doesNotContain("settings.xml")
                .doesNotContain("prod-qits-artifacts");
        // And the mount that line needs is the one the library seed writes through.
        assertThat(SeedPhases.SEED_REPO_VOLUME).isEqualTo("qits-maven-seed");
        // Nothing missing is an empty script — the phase skips before it gets here.
        assertThat(SeedPhases.toolchainScript(List.of())).doesNotContain("curl");
    }

    /**
     * The coordinates are the ARG default's, so the file lands exactly where the Dockerfile's own
     * {@code ADD} would have looked for it — and the plugin is pinned rather than resolved by
     * prefix, because a bootstrap's answer to "which version is newest" is whatever the mirror
     * happened to cache.
     */
    @Test
    void theToolchainIsDeployedAtTheCoordinateTheDockerfileReads() {
        String script = SeedPhases.toolchainScript(bothTarballs());

        assertThat(script).contains("org.apache.maven.plugins:maven-deploy-plugin:3.1.2:deploy-file")
                .contains("-DgroupId=eu.wohlben.qits.toolchain")
                .contains("-DartifactId=x86_64-linux-musl-native -Dversion=11.2.1 -Dpackaging=tgz")
                .contains("-DartifactId=zlib -Dversion=1.3.1 -Dpackaging=tar.gz")
                .contains("-Dmaven.repo.local=/cache/repository");
    }

    /**
     * <b>ONE VALUE, TWO SPELLINGS, and the pair is the whole credential.</b> The {@code idp-clients}
     * phase records a secret under the APPLICATION — {@code qits-certificates}, which is the key
     * qits-deployments' {@code pd_resource} registry uses — and the generated files read it under
     * the same name, because a placeholder cannot be spelled with an environment name the template
     * does not know yet. A pair that drifted apart is an idp holding a secret that nothing on this
     * platform presents. qits-certificates holds the seed client the retired edge held (qits-3273).
     */
    @Test
    void theCertificatesSecretIsRecordedByApplicationAndReadByApplication() {
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_ENV_NAME", "prod",
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7")),
                new RunLog(temp.resolve("run.log")));
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        boot.state.serviceClientSecrets.put(PlatformModel.application(PlatformModel.CERTIFICATES), "s3cr3t");

        Map<String, String> tokens = new SeedPhases(withGithostCheckout(boot)).tokens();

        assertThat(tokens).containsEntry("IDP_CLIENT_SECRET_CERTIFICATES_GOSERVICE", "s3cr3t");
        // And the id beside it is the WIRE ALIAS, which the model already answers: there is no
        // second token for it, because a second spelling could not follow a plane change.
        assertThat(tokens).containsEntry("ALIAS_CERTIFICATES_GOSERVICE", "prod-qits-certificates-goservice");
        // AND NO BROWSER NAME TRAVELS WITH IT ANY MORE. Six tokens did — the door, the login host,
        // the return-host allow-list, the cookie domain, the rp id and the ceremony's origins — and
        // they were the fan-out itself: six readings of the ONE domain this run is told, rendered
        // into two files where each could go stale on its own. Two did, and sign-in broke. The
        // domain is rendered once, for qits-deployments, which propagates it as QITS_DOMAIN.
        assertThat(tokens).doesNotContainKeys("WEBAUTHN_RP_ID", "WEBAUTHN_ORIGINS",
                "PUBLIC_ORIGIN", "IDP_ORIGIN", "BROWSER_HOSTS", "SESSION_COOKIE_DOMAIN");
    }

    /**
     * <b>A DOMAIN PLATFORM RENDERS ITS DOMAIN ONCE, AND AS THE BARE DOMAIN.</b> Every browser name
     * this platform serves is derived from it — the door {@code qits.<domain>}, the login host
     * {@code idp.<env>.qits.<domain>}, the return-host list, the cookie domain and the passkey rp
     * id — and the derivation belongs to the service that serves the name, not to this run. So the
     * one thing a token carries is the value the owner stated, for qits-deployments, which puts it
     * in every container it deploys.
     * <p>
     * <b>This is what the sign-in break bought.</b> The edge's allow-list and the idp's were
     * composed separately here and drifted apart; nothing composed separately can drift when there
     * is only one value.
     */
    @Test
    void aDomainPlatformStatesItsDomainOnceForTheDeployerToPropagate() {
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_ENV_NAME", "dev",
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7")),
                new RunLog(temp.resolve("run.log")));
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());

        Map<String, String> tokens = new SeedPhases(withGithostCheckout(boot)).tokens();

        // The BARE domain. Not a door, not an origin, not an authority with a port: the
        // derivations are the consuming services' and each needs the unqualified value. The
        // deployer's own copy is a settings row now (DeploymentSettings), not a stack token.
        assertThat(tokens.get("SEED_DOMAIN")).contains("QITS_DOMAIN: qits-dev.eu");
        assertThat(tokens).doesNotContainKey("DEPLOYMENTS_DOMAIN_ARGS");
        // And no composed spelling beside it.
        assertThat(tokens).doesNotContainKeys("WEBAUTHN_RP_ID", "WEBAUTHN_ORIGINS",
                "PUBLIC_ORIGIN", "IDP_ORIGIN", "BROWSER_HOSTS", "SESSION_COOKIE_DOMAIN");
    }

    /**
     * <b>The seed registry holds 443 whatever mode the bootstrap ingress is in</b> (qits-3273):
     * every push goes to {@code registry.qits.<domain>}, which arrives on this host's 443, so the
     * seed qits-artifacts answers there from its first start. A public ingress gives 443 up in
     * {@code registry-tls-handoff} and keeps the progress page on 80.
     */
    @Test
    void aPublicBootstrapEdgeStillGivesTheSeedRegistryItsTlsPort() {
        Boot boot = new Boot(TestConfig.from(Map.of(
                "QITS_DOMAIN", "wohlben.eu", "QITS_PUBLIC_IP", "203.0.113.7",
                "QITS_BOOTSTRAP_INGRESS_PUBLIC", "true")),
                new RunLog(temp.resolve("run.log")));
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());

        Map<String, String> tokens = new SeedPhases(withGithostCheckout(boot)).tokens();

        assertThat(tokens.get("REGISTRY_TLS_PORTS")).contains("published: 443")
                .contains("target: 443").contains("mode: host");
        assertThat(tokens).doesNotContainKey("EDGE_SEED_TLS_PORTS").doesNotContainKey("EDGE_TLS");
    }

    /**
     * <b>registry-tls-handoff: a TLS ingress gives 443 to the seed registry and keeps the progress
     * page on 80</b> (qits-3273). Every image push goes to {@code registry.qits.<domain>}, which
     * arrives on this host's 443, and only the seed registry can answer it there. The ingress
     * container is replaced by a port-80-only one, and the mode it records is the plain-HTTP one,
     * so a retry does not bind 443 again.
     */
    @Test
    void theTlsHandoffGivesThePublicTlsPortToTheSeedRegistry() throws Exception {
        List<String> removed = new ArrayList<>();
        List<String> order = new ArrayList<>();
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker rm -f")) {
                removed.add(command.getLast());
                order.add("rm " + command.getLast());
                return ScriptedRunner.ok();
            }
            if (line.equals("docker ps -a --format {{.Names}}")) {
                return removed.isEmpty()
                        ? ScriptedRunner.ok(BootstrapIngressLifecycle.CONTAINER)
                        : ScriptedRunner.ok();
            }
            if (line.startsWith("docker inspect --type container -f {{.Config.Image}}")) {
                return ScriptedRunner.ok("qits-bootstrap:abc");
            }
            return ScriptedRunner.ok();
        });
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_DOMAIN", "wohlben.eu",
                "QITS_BOOTSTRAP_INGRESS_PUBLIC", "true")), new RunLog(temp.resolve("run.log")),
                runner);
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        boot.state.bootstrapIngressEnvFile = Files.createFile(temp.resolve("ingress.env"));
        // Undecided, a public ingress reads as PUBLIC_TLS — what a re-bootstrap with a retained
        // certificate pair runs in.
        assertThat(boot.ingress.mode()).isEqualTo(BootstrapIngressMode.PUBLIC_TLS);
        List<String> notes = new ArrayList<>();
        PhaseContext ctx = new PhaseContext() {
            @Override
            public void log(String line) {
            }

            @Override
            public void status(String status) {
                order.add("status " + status);
            }

            @Override
            public void note(String note) {
                notes.add(note);
            }

            @Override
            public void warn(String message) {
                order.add("warn " + message);
            }
        };
        java.time.Duration pause = SeedPhases.handoffNotice;
        SeedPhases.handoffNotice = java.time.Duration.ZERO;
        try {
            new SeedPhases(boot).registryTlsHandoff().action().run(ctx);
        } finally {
            SeedPhases.handoffNotice = pause;
        }

        // THE OPERATOR IS TOLD, before the door moves: the status line is what an open progress
        // page receives live and what the console prints, and it comes before the old ingress
        // goes. The note — console header, the page's phase list, state.json — keeps the address.
        assertThat(order).hasSize(2);
        assertThat(order.get(0)).startsWith("status THE PROGRESS PAGE MOVES to http://wohlben.eu")
                .contains("https://wohlben.eu goes to the platform's registry");
        assertThat(order.get(1)).isEqualTo("rm " + BootstrapIngressLifecycle.CONTAINER);
        assertThat(notes).singleElement().asString()
                .contains("the progress page is now http://wohlben.eu")
                .contains("https://wohlben.eu is the registry's");
        assertThat(boot.state.progressMovedTo).isEqualTo("http://wohlben.eu");
        assertThat(boot.ingress.progressAddress()).isEqualTo("http://wohlben.eu");

        assertThat(removed).containsExactly(BootstrapIngressLifecycle.CONTAINER);
        assertThat(boot.ingress.mode()).isEqualTo(BootstrapIngressMode.PUBLIC_HTTP);
        List<String> started = runner.argv.stream()
                .filter(command -> command.size() > 2 && command.get(1).equals("run")
                        && command.contains(BootstrapIngressLifecycle.CONTAINER))
                .findFirst().orElseThrow();
        assertThat(started).containsSubsequence("-p", "80:8080");
        // Asserted directly, never as a joined substring: the argv carries the JUnit @TempDir
        // path, whose random number occasionally contains "443" itself.
        List<String> published = new ArrayList<>();
        for (int i = 0; i < started.size() - 1; i++) {
            if (started.get(i).equals("-p")) {
                published.add(started.get(i + 1));
            }
        }
        assertThat(published).containsExactly("80:8080");
        assertThat(Files.readString(boot.state.bootstrapIngressEnvFile))
                .contains("QITS_BOOTSTRAP_INGRESS_MODE=PUBLIC_HTTP")
                .doesNotContain("TLS_PORT");
        // A second pass has nothing left to give.
        assertThatThrownBy(() -> new SeedPhases(boot).registryTlsHandoff().action()
                .run(new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("holds no 443 (PUBLIC_HTTP)");
    }

    /** An ingress that never held 443 — or none at all — has nothing to hand over. */
    @Test
    void theTlsHandoffIsANoOpWhenTheIngressHoldsNoTlsPort() throws Exception {
        for (Map<String, String> env : List.of(
                Map.of("QITS_DOMAIN", "wohlben.eu", "QITS_BOOTSTRAP_INGRESS_PUBLIC", "false"),
                Map.of("QITS_DOMAIN", "wohlben.eu", "QITS_BOOTSTRAP_INGRESS", "false"))) {
            ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
            Boot boot = new Boot(TestConfig.from(env), new RunLog(temp.resolve("run.log")),
                    runner);
            boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());

            assertThatThrownBy(() -> new SeedPhases(boot).registryTlsHandoff().action()
                    .run(new Recorder()))
                    .isInstanceOf(PhaseSkipped.class);
            assertThat(runner.argv).noneMatch(command -> command.contains("rm")
                    || command.contains("run"));
        }
    }

    private static final List<String> TAGS = List.of("2026.812.153438", "2026.811.090000");

    /**
     * THE BOOT'S IDENTITY for a DEPLOYABLE, and the reason it exists: a seed built from main
     * applies main's migrations, and the released successor the train deploys minutes later
     * refuses to start against a schema ahead of it. qits-ci, seeded and deployed until
     * qits-4058, is the one this cost. Same answer as the version the deploy phase asks for, by construction
     * — both go through PlatformModel.newestRelease over the version-sorted merged tags.
     */
    @Test
    void aDeployableStandsAtItsNewestRelease() {
        assertThat(SeedPhases.bootIdentity("system", ESTATE, TAGS)).isEqualTo("2026.812.153438");
    }

    /** A release publisher's output is a coordinate consumers pin, so it follows its tag too. */
    @Test
    void aReleasePublisherStandsAtItsNewestRelease() {
        assertThat(SeedPhases.bootIdentity("eventstream", ESTATE, TAGS))
                .isEqualTo("2026.812.153438");
    }

    /**
     * SEEDED AND NOTHING ELSE: main, however many tags it has. qits-oci's step images are consumed
     * by bare local tag and rebuilt every boot, so nothing pins a version of them and their tags go
     * stale unnoticed — the one whose newest tag predated the `build` user the step sandbox needs.
     */
    @Test
    void aSeededSourceWithNoVersionIdentityStaysOnMain() {
        // Pushed and neither deployed nor pinned at a release: the editor image and the database.
        assertThat(SeedPhases.bootIdentity("oci-workspace-editor", ESTATE, TAGS)).isEmpty();
        assertThat(SeedPhases.bootIdentity("oci-postgresql", ESTATE, TAGS)).isEmpty();
        // The SPA seed sources are the same shape: a placeholder bundle, then the real client from
        // the pipeline.
        assertThat(SeedPhases.bootIdentity("spa-projects", ESTATE, TAGS)).isEmpty();
    }

    /** In scope but never released: main, which is what an empty answer means to the caller. */
    @Test
    void aRepositoryWithNoReleaseStaysOnMain() {
        assertThat(SeedPhases.bootIdentity("system", ESTATE, List.of())).isEmpty();
        // A stray tag is not a release.
        assertThat(SeedPhases.bootIdentity("system", ESTATE, List.of("latest"))).isEmpty();
    }

    /**
     * <b>{@code --ship-mains} cannot reach this any more, and that is the assertion.</b> The flag
     * used to leave every checkout on main AND point the deploy ref there, so seed and successor
     * still agreed. There is no deploy ref: the successor is the last release whatever the seed was
     * built from, and a seed from main beside it applies migrations that successor has never heard
     * of. The identity takes the name and the tags, and nothing else may be added to it.
     */
    @Test
    void nothingButTheNameAndTheTagsDecidesWhatACheckoutStandsAt() {
        assertThat(SeedPhases.bootIdentity("system", ESTATE, TAGS)).isEqualTo("2026.812.153438");
        assertThat(SeedPhases.bootIdentity("eventstream", ESTATE, TAGS)).isEqualTo("2026.812.153438");
        assertThat(SeedPhases.bootIdentity("spa-projects", ESTATE, TAGS)).isEmpty();
    }

    /**
     * <b>qits-oci carries version identity since qits-3</b>: it is a replay — qits-workspace-oci's
     * Dockerfile pins qits/build-images/node-browser-base at a calver, and a pin is only as good as
     * the registry behind it — and the rule is deploys and replays. Its newest release therefore
     * has to carry what its step images need; the 2026-08 measurement above is the hazard.
     */
    @Test
    void theStepImagesStandAtTheirReleaseNowThatTheyAreReplayed() {
        assertThat(ESTATE.order().replays()).contains("oci");
        assertThat(SeedPhases.bootIdentity("oci", ESTATE, TAGS)).isEqualTo("2026.812.153438");
    }

    // --- the docker config.json helper --------------------------------------------------------------

    /**
     * The docker CLI's own file: four fixed keys around one base64 of {@code <id>:<secret>}, which
     * is the same document {@code docker login} writes. The registry host is the KEY inside it —
     * docker matches the credential by the name it is dialling — so a file keyed by anything but
     * the vhost a puller actually dials is a credential never offered. {@code dockerConfigJson} and
     * {@code dockerAuth} are shared with {@link PipelinePhases}' own push and pull config.json
     * writes; there is no seed-only caller of them any more since the three seed pullers' own
     * config volumes were retired (qits-2266).
     */
    @Test
    void aPullersConfigJsonIsWhatDockerLoginWouldHaveWritten() {
        String json = SeedPhases.dockerConfigJson(
                List.of("registry.qits.qits-dev.eu"), "qits-deployments", "s3cr3t");

        String auth = Base64.getEncoder().encodeToString(
                "qits-deployments:s3cr3t".getBytes(StandardCharsets.UTF_8));
        assertThat(json).isEqualTo(
                "{\"auths\":{\"registry.qits.qits-dev.eu\":{\"auth\":\"" + auth + "\"}}}\n");
        // The raw secret is not in the file: what travels is the base64, which is an encoding and
        // not protection — and that is exactly why the write masks both.
        assertThat(json).doesNotContain("s3cr3t");
    }

    /**
     * <b>The base system panels pull an image the MIRROR holds, so their file names two hosts.</b>
     * docker matches a credential by the host it is dialling and by nothing else, so a file keyed
     * only by the registry would be an anonymous glances pull — which the edge has refused since
     * 2026-08-14. One client and one secret behind both entries: it is the same identity at the
     * same door.
     */
    @Test
    void theSystemConsolesConfigJsonNamesTheRegistryAndTheMirror() {
        String json = SeedPhases.dockerConfigJson(
                List.of("registry.qits.qits-dev.eu", "mirror.qits.qits-dev.eu"),
                "qits-system", "s3cr3t");

        String auth = Base64.getEncoder().encodeToString(
                "qits-system:s3cr3t".getBytes(StandardCharsets.UTF_8));
        assertThat(json).isEqualTo("{\"auths\":{"
                + "\"registry.qits.qits-dev.eu\":{\"auth\":\"" + auth + "\"},"
                + "\"mirror.qits.qits-dev.eu\":{\"auth\":\"" + auth + "\"}}}\n");
        assertThat(json).doesNotContain("s3cr3t");
    }

    @Test
    void aPathThatIsNotThereIsNotAnEmptyDirectory() throws IOException {
        // Absent is its own answer — the sources phase clones from the org for both, but the two
        // must not be confused: only a directory can be read for what is in it.
        assertThat(SeedPhases.isEmptyDirectory(temp.resolve("nothing"))).isFalse();
        Files.writeString(temp.resolve("a-file"), "x", StandardCharsets.UTF_8);
        assertThat(SeedPhases.isEmptyDirectory(temp.resolve("a-file"))).isFalse();
    }

    // --- who already serves ------------------------------------------------------------------------

    private static final String ARTIFACTS = "prod-qits-artifacts-goservice";

    private static final String PD_ARTIFACTS = "qits-pd-prod-qits-artifacts-goservice-";

    /** This run's own hand-started seed, or an earlier run's: a container under the wire alias. */
    @Test
    void aContainerUnderTheWireAliasIsServing() {
        assertThat(SeedPhases.alreadyServing(ARTIFACTS, PD_ARTIFACTS,
                List.of(ARTIFACTS), List.of())).contains(ARTIFACTS);
    }

    /** A deployed store reads the same database and answers the same API: strictly better. */
    @Test
    void aDeployedContainerIsServingToo() {
        assertThat(SeedPhases.alreadyServing(ARTIFACTS, PD_ARTIFACTS,
                List.of(PD_ARTIFACTS + "a1b2c3d4"), List.of()))
                .contains(PD_ARTIFACTS + "a1b2c3d4");
    }

    /**
     * THE ONE THE STACK ADDED. A seed service's task container is named
     * {@code qits_prod-qits-artifacts.1.<taskid>}, so the container list answers nothing — and a
     * phase that then starts a container by hand puts a second store under one wire alias.
     */
    @Test
    void aSeedStackServiceIsServingAlthoughNoContainerCarriesTheName() {
        assertThat(SeedPhases.alreadyServing(ARTIFACTS, PD_ARTIFACTS,
                List.of("qits_prod-qits-artifacts-goservice.1.k3n1x9"), List.of("qits_" + ARTIFACTS)))
                .contains("qits_" + ARTIFACTS);
    }

    /** Both names a stack service answers to, because both are addresses on the network. */
    @Test
    void theBareServiceNameCountsAsWell() {
        assertThat(SeedPhases.alreadyServing("qits-idp", "qits-pd-qits-idp-",
                List.of(), List.of("qits-idp"))).contains("qits-idp");
    }

    /** Nothing of this application anywhere: the phase starts its own. */
    @Test
    void anotherApplicationsServiceIsNotThisOne() {
        assertThat(SeedPhases.alreadyServing(ARTIFACTS, PD_ARTIFACTS,
                List.of("prod-qits-ci"), List.of("qits_prod-qits-ci"))).isEmpty();
    }

    // --- the IPv6 loopback landmine ---------------------------------------------------------------

    /**
     * <b>The rule is one string in one place</b>: what the phase installs and what its failure
     * tells a person to type. The REJECT is what makes a client fall back to IPv4 at once; a DROP
     * would leave it hanging exactly as the ingress mesh's own accept does.
     */
    @Test
    void theIpv6LoopbackRuleRejectsWithAReset() {
        assertThat(SeedPhases.ip6tablesReject(8080))
                .containsExactly("ip6tables", "-I", "INPUT", "-i", "lo", "-p", "tcp",
                        "--dport", "8080", "-j", "REJECT", "--reject-with", "tcp-reset");
    }

    /**
     * <b>Idempotent by {@code -C}, and installed whatever the probe says.</b> The phase runs in the
     * plan's first minutes, forty phases before the swarm ingress binds that port — so nothing is
     * accepting v6 there yet, and a probe-and-repair would find nothing to do and leave the
     * landmine armed for the run that needs it. The probes are for the note.
     */
    @Test
    void theHelperChecksBeforeItInsertsAndInsertsWhateverTheProbeSaid() {
        String script = SeedPhases.ipv6LoopbackScript(8080);

        assertThat(script).contains("ip6tables -C INPUT -i lo -p tcp --dport 8080 -j REJECT "
                + "--reject-with tcp-reset");
        assertThat(script).contains("ip6tables -I INPUT -i lo -p tcp --dport 8080 -j REJECT "
                + "--reject-with tcp-reset || exit 1");
        // The check comes first, so a rerun stacks no duplicate rule.
        assertThat(script.indexOf("ip6tables -C")).isLessThan(script.indexOf("ip6tables -I"));
        // The insert is not inside any probe test: the probe only feeds the note.
        assertThat(script).contains("before=$(probe)").contains("after=$(probe)")
                .contains(SeedPhases.IPV6_MARKER);
        // The port is the edge's, everywhere in the script.
        assertThat(SeedPhases.ipv6LoopbackScript(9090)).contains("--dport 9090")
                .contains("nc -w 2 ::1 9090").doesNotContain("8080");
    }

    /**
     * <b>The seed TLS volume belongs to the services' user</b> (qits-3273): qits-certificates runs
     * as 1001 and writes the served certificate there, and a fresh named volume is root's.
     */
    @Test
    void theSeedTlsVolumeIsGivenToTheServicesUser() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_DOMAIN", "wohlben.eu")),
                new RunLog(temp.resolve("run.log")), runner);

        new SeedPhases(boot).seedTlsVolume().action().run(new Recorder());

        assertThat(SeedPhases.SEED_TLS_SCRIPT).contains("chown 1001:0 /tls");
        assertThat(runner.argv).anySatisfy(command -> assertThat(command)
                .contains("qits-certificates-seed-tls:/tls").contains(SeedPhases.SEED_TLS_SCRIPT));
    }

    // --- the bootstrap ingress, on a rerun ------------------------------------------------------

    /**
     * The deployer's registry is a service under the bare alias (the swarm driver's shape) or a
     * {@code qits-pd-} container (the docker driver's). The seed stack's own,
     * {@code qits_<alias>}, is not the deployer's: that is the bootstrap's, and the ingress stands
     * beside it for the whole local-build step (qits-3273: the last seed deploy, no edge).
     */
    @Test
    void onlyADeployerManagedEdgeCountsAsLive() {
        assertThat(SeedPhases.deployerManagedEdge(List.of(), List.of("prod-qits-artifacts-goservice"), "prod"))
                .isTrue();
        assertThat(SeedPhases.deployerManagedEdge(List.of("qits-pd-prod-qits-artifacts-goservice-1a2b3c4d"),
                List.of(), "prod")).isTrue();
        assertThat(SeedPhases.deployerManagedEdge(List.of("qits_prod-qits-artifacts-goservice.1.xyz"),
                List.of("qits_prod-qits-artifacts-goservice"), "prod")).isFalse();
        // Another application's deployment is not the registry's.
        assertThat(SeedPhases.deployerManagedEdge(List.of(), List.of("prod-qits-ci"), "prod"))
                .isFalse();
    }

    /**
     * <b>A RERUN OVER A DEPLOYED EDGE STARTS NO INGRESS</b>: neither phase does anything but look,
     * because a second door would bind 80/443 against the platform's own. The edge's seed deploy is
     * in the middle of the boot now, so this is the common rerun.
     */
    @Test
    void aRerunOverADeployedEdgeStartsNoBootstrapIngress() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command ->
                String.join(" ", command).startsWith("docker service ls")
                        ? ScriptedRunner.ok("prod-qits-artifacts-goservice", "qits_prod-qits-githost")
                        : ScriptedRunner.ok());
        Boot boot = new Boot(TestConfig.from(Map.of()), new RunLog(temp.resolve("run.log")), runner);
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        SeedPhases seed = new SeedPhases(boot);

        for (var phase : List.of(seed.bootstrapIngressPrepare(), seed.bootstrapIngressStart())) {
            assertThatThrownBy(() -> phase.action().run(new Recorder()))
                    .as(phase.id())
                    .isInstanceOf(PhaseSkipped.class)
                    .hasMessageContaining("prod-qits-artifacts-goservice is live");
        }
        assertThat(runner.lines()).allMatch(line -> line.startsWith("docker ps --format")
                || line.startsWith("docker service ls"));
        assertThat(boot.state.bootstrapIngressEnvFile).isNull();
    }

    // --- the workspace-side images (qits-889) ----------------------------------------------------

    private static String pom(String property, String version) {
        return "<project><properties><" + property + ">" + version + "</" + property
                + "></properties></project>";
    }

    /** The line a Go service's docker/Dockerfile pins the workspace image in. */
    private static String goPin(String version) {
        return "ARG QITS_DOMAIN=wohlben.eu\nARG WORKSPACE_IMAGE=registry.qits.${QITS_DOMAIN}/"
                + "qits/workspace:" + version + "\n";
    }

    /** A checkout that answers the release files the closure reads, and nothing else. */
    private static SeedPhases.ReleaseFiles releases(Map<String, String> files) {
        return (repository, version, path) -> files.get(repository + "@" + version + ":" + path);
    }

    /**
     * <b>Every version of every workspace-side image, closed over its bases</b>: qits/workspace at
     * each consumer's pin and at the version qits-projects' Dockerfile pins (qits-4214), the
     * workspace bases its Dockerfile names at those tags, and the browser base and qits binary
     * each base names, the binary by either pin.
     */
    @Test
    void theWorkspaceImagesAreClosedOverTheirBases() {
        Map<String, String> poms = Map.of(
                PlatformModel.WORKSPACES, goPin("10"),
                "system", pom(SeedPhases.WORKSPACE_IMAGE_PIN, "11"));
        String projectsPin = "ARG " + SeedPhases.WORKSPACE_IMAGE_ARG
                + "=registry.qits.${QITS_DOMAIN}/qits/workspace:20\n";
        Map<String, String> files = new java.util.HashMap<>();
        files.put("workspace-godaemon@10:docker/Dockerfile",
                "ARG WORKSPACE_BASE=registry.qits.${QITS_DOMAIN}/qits/workspace-base:1\n");
        files.put("workspace-godaemon@11:docker/Dockerfile",
                "ARG WORKSPACE_BASE=registry.qits.${QITS_DOMAIN}/qits/workspace-base:2\n");
        files.put("workspace-godaemon@20:docker/Dockerfile",
                "ARG WORKSPACE_BASE=registry.qits.${QITS_DOMAIN}/qits/workspace-base:1\n");
        String browser = "ARG BROWSER_BASE=registry.qits.${QITS_DOMAIN}/qits/build-images/"
                + "node-browser-base:99\n";
        files.put("oci-workspace@1:Dockerfile", browser);
        files.put("oci-workspace@1:pom.xml", pom(SeedPhases.CLI_PIN, "7"));
        files.put("oci-workspace@2:Dockerfile", browser + "ARG QITS_CLI_IMAGE=registry.qits."
                + "${QITS_DOMAIN}/" + SeedPhases.CLI_IMAGE + ":8\n");

        SeedPhases.WorkspaceImages closure = SeedPhases.workspaceImages(poms, projectsPin,
                releases(files));

        assertThat(closure.workspaces()).containsExactlyInAnyOrderEntriesOf(
                Map.of("10", "1", "11", "2", "20", "1"));
        assertThat(closure.bases()).containsExactlyInAnyOrderEntriesOf(
                Map.of("1", "99", "2", "99"));
        assertThat(closure.browserBases()).containsExactly("99");
        assertThat(closure.cli()).containsExactly("7", "8");
        assertThat(closure.cliImages()).containsExactly("8");
    }

    /**
     * <b>The Go qits-projects pins qits/workspace in its Dockerfile</b> (qits-4214): the tag of
     * {@code ARG WORKSPACE_IMAGE}. No file or no argument pins none; a tag that is no release
     * stops the boot. The estate's own Dockerfile carries a release.
     */
    @Test
    void theGoProjectsServicePinsTheWorkspaceImageInItsDockerfile() throws IOException {
        assertThat(SeedPhases.projectsWorkspaceImagePin(
                "ARG WORKSPACE_IMAGE=registry.qits.${QITS_DOMAIN}/qits/workspace:"
                        + "2026.1220.155923\n")).isEqualTo("2026.1220.155923");
        assertThat(SeedPhases.projectsWorkspaceImagePin(null)).isNull();
        assertThat(SeedPhases.projectsWorkspaceImagePin("FROM scratch\n")).isNull();
        assertThatThrownBy(() -> SeedPhases.projectsWorkspaceImagePin(
                "ARG WORKSPACE_IMAGE=registry.qits.${QITS_DOMAIN}/qits/workspace:${V}\n"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-projects-goservice")
                .hasMessageContaining(SeedPhases.GO_WORKSPACE_IMAGE_FILE);
        assertThat(SeedPhases.projectsWorkspaceImagePin(Files.readString(Path.of(
                "src/test/resources/estate/qits-projects-goservice/files/docker/"
                        + "Dockerfile.fixture"))))
                .matches("\\d{4}\\.\\d+\\.\\d+");
    }

    /** A consumer that pins no workspace image is owed none; a tag that is not there stops the boot. */
    @Test
    void aMissingReleaseOfAPinnedImageStopsTheBoot() {
        assertThat(SeedPhases.workspaceImages(Map.of("system", "<project/>"), null,
                releases(Map.of())).workspaces()).isEmpty();
        assertThatThrownBy(() -> SeedPhases.workspaceImages(
                Map.of(PlatformModel.WORKSPACES, goPin("10")), null,
                releases(Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-workspace-godaemon 10")
                .hasMessageContaining("git fetch --tags");
        assertThatThrownBy(() -> SeedPhases.workspaceImages(
                Map.of(PlatformModel.WORKSPACES, goPin("10")), null,
                releases(Map.of("workspace-godaemon@10:docker/Dockerfile",
                        "ARG WORKSPACE_BASE=${BASE}\n"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("names no versioned base");
    }

    /**
     * <b>The Go workspaces service pins the workspace image in its Dockerfile</b> (qits-3931), the
     * line its code reads the version from. A pom-style pin under its name means nothing; a file
     * without the argument stops the boot rather than build a guess. Read from the estate's own
     * consumers list, so the Go service is one of them.
     */
    @Test
    void theGoWorkspacesServicePinsTheWorkspaceImageInItsDockerfile() {
        assertThat(SeedPhases.WORKSPACE_IMAGE_CONSUMERS)
                .containsExactly(PlatformModel.WORKSPACES, "system");
        assertThat(SeedPhases.workspaceImagePin(PlatformModel.WORKSPACES,
                goPin("2026.1206.233553")))
                .isEqualTo("2026.1206.233553");
        assertThat(SeedPhases.workspaceImagePin(PlatformModel.WORKSPACES, null)).isNull();
        assertThat(SeedPhases.workspaceImagePin("system",
                pom(SeedPhases.WORKSPACE_IMAGE_PIN, "7"))).isEqualTo("7");
        assertThat(SeedPhases.workspaceImagePin("system", "<project/>")).isNull();
        assertThatThrownBy(() -> SeedPhases.workspaceImagePin(PlatformModel.WORKSPACES,
                pom(SeedPhases.WORKSPACE_IMAGE_PIN, "7")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-workspaces-goservice")
                .hasMessageContaining(SeedPhases.GO_WORKSPACE_IMAGE_FILE);
    }

    /** A default that names another image, or no release, is refused for both Go services. */
    @Test
    void aWorkspacePinOfAnotherImageStopsTheBoot() {
        for (String reference : List.of("registry.qits.${QITS_DOMAIN}/qits/workspace-base:7",
                "registry.qits.${QITS_DOMAIN}/other/qits/workspace:7",
                "registry.qits.${QITS_DOMAIN}/qits/workspace",
                "registry.qits.${QITS_DOMAIN}/qits/workspace:latest",
                "registry.qits.${QITS_DOMAIN}/qits/workspace:${V}")) {
            String dockerfile = "ARG WORKSPACE_IMAGE=" + reference + "\n";
            assertThatThrownBy(() -> SeedPhases.workspaceImagePin(PlatformModel.WORKSPACES,
                    dockerfile)).as(reference).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("qits-workspaces-goservice's docker/Dockerfile")
                    .hasMessageContaining("names no released qits/workspace");
            assertThatThrownBy(() -> SeedPhases.projectsWorkspaceImagePin(dockerfile))
                    .as(reference).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("qits-projects-goservice's docker/Dockerfile");
        }
        assertThat(SeedPhases.workspaceImagePin(PlatformModel.WORKSPACES,
                "ARG WORKSPACE_IMAGE=qits/workspace:7\n")).isEqualTo("7");
    }

    /** A copy of the Go service's own file: the shape {@link SeedPhases#workspaceImagePin} reads. */
    @Test
    void theGoWorkspacesServicesDockerfileCarriesThePin() throws Exception {
        java.nio.file.Path file = java.nio.file.Path.of(
                "src/test/resources/seed-dockerfiles/qits-workspaces-goservice.Dockerfile");
        assertThat(SeedPhases.workspaceImagePin(PlatformModel.WORKSPACES,
                java.nio.file.Files.readString(file))).matches("[0-9]{4}\\.[0-9]+\\.[0-9]+");
    }

    /**
     * <b>The Go workspaces service's seed storage is what its deployments.yml declares</b>
     * (qits-3354), read with the deployer's rules: the deployer hands its successor the same two
     * databases and the same volume, so a cutover finds the data the seed wrote. The application
     * is the model's.
     */
    @Test
    void theGoWorkspacesServicesSeedStorageIsWhatItDeclares() throws Exception {
        eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration declared =
                eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration.parse(
                        java.nio.file.Files.readString(java.nio.file.Path.of(
                                "src/test/resources/estate/qits-workspaces-goservice/files/"
                                        + ".config/qits/deployments.yml.fixture")),
                        PlatformModel.repo(PlatformModel.WORKSPACES));
        assertThat(declared.application())
                .isEqualTo(PlatformModel.application(PlatformModel.WORKSPACES));
        assertThat(declared.database()).isEqualTo(SeedPhases.WORKSPACES_DATABASE);
        assertThat(declared.eventstreamDatabase())
                .isEqualTo(SeedPhases.WORKSPACES_EVENTSTREAM_DATABASE);
        assertThat(declared.volume()).isEqualTo(SeedPhases.WORKSPACES_VOLUME);
        assertThat(declared.dataPath()).isEqualTo("/data");
        assertThat(SeedPhases.SEED_DATABASES).contains(SeedPhases.WORKSPACES_DATABASE,
                SeedPhases.WORKSPACES_EVENTSTREAM_DATABASE)
                .doesNotContain("qits_workspaces", "qits_workspaces_eventstream");
    }

    /**
     * <b>The Go registry's seed storage is what its deployments.yml declares</b> (qits-3560), read
     * with the deployer's rules: the deployer hands its successor the same two databases and the
     * same volume, so a cutover finds every artifact the seed published. Nothing of the Java
     * registry's database is created.
     */
    @Test
    void theGoRegistrysSeedStorageIsWhatItDeclares() throws Exception {
        eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration declared =
                eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration.parse(
                        java.nio.file.Files.readString(java.nio.file.Path.of(
                                "src/test/resources/estate/qits-artifacts-goservice/files/"
                                        + ".config/qits/deployments.yml.fixture")),
                        PlatformModel.repo(PlatformModel.ARTIFACTS));
        assertThat(declared.application())
                .isEqualTo(PlatformModel.application(PlatformModel.ARTIFACTS));
        assertThat(declared.database()).isEqualTo(SeedPhases.ARTIFACTS_DATABASE);
        assertThat(declared.eventstreamDatabase())
                .isEqualTo(SeedPhases.ARTIFACTS_EVENTSTREAM_DATABASE);
        assertThat(declared.volume()).isEqualTo(SeedPhases.ARTIFACTS_VOLUME);
        assertThat(declared.dataPath()).isEqualTo("/data");
        assertThat(SeedPhases.SEED_DATABASES).contains(SeedPhases.ARTIFACTS_DATABASE,
                SeedPhases.ARTIFACTS_EVENTSTREAM_DATABASE).doesNotContain("qits_artifacts");
    }

    /** A base's layout directory is named after its image, one per version. */
    @Test
    void theLayoutOfABaseIsNamedAfterItsImage() {
        assertThat(SeedPhases.layout("qits/build-images/node-browser-base", "9"))
                .isEqualTo("node-browser-base@9");
        assertThat(SeedPhases.layout("qits/workspace-base", "1")).isEqualTo("workspace-base@1");
        assertThat(SeedPhases.image("qits/workspace", "1")).isEqualTo("qits/workspace:1");
    }

    @Test
    void goldenMastersOfADeletedReleaseComeFromTheOldestLaterOne() {
        List<String> tags = List.of("2026.1222.110540", "2026.1222.53627", "2026.1220.23645",
                "not-a-release", "2026.1210.191756");

        assertThat(SeedPhases.nextRelease(tags, "2026.1212.95021")).isEqualTo("2026.1220.23645");
        // By number, not by text: 53627 is before 110540.
        assertThat(SeedPhases.nextRelease(tags, "2026.1222.60000")).isEqualTo("2026.1222.110540");
        assertThat(SeedPhases.nextRelease(tags, "2026.1222.110540")).isNull();
        assertThat(SeedPhases.nextRelease(List.of(), "2026.1212.95021")).isNull();
    }
}

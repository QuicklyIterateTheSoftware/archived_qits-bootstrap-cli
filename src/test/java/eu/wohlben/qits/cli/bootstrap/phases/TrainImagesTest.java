package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseSkipped;
import eu.wohlben.qits.cli.bootstrap.platform.EstateFixture;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessRunner;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>The platform images the train's Dockerfiles pin are in the new store before the train</b>
 * (qits-4828), from real git repositories shaped like the estate of 2026-12-23.
 */
class TrainImagesTest {

    private static final String REGISTRY = "registry.qits.${QITS_DOMAIN}/";
    private static final String OLD = "2026.1223.101";
    private static final String NEW = "2026.1223.102";

    @TempDir
    Path temp;

    private Boot boot;
    private ScriptedRunner runner;
    private boolean imagesHeld;
    private final Recorder ctx = new Recorder();

    @BeforeEach
    void anEstateWhoseMainsPinOlderImages() throws Exception {
        ProcessRunner git = new ProcessRunner(null);
        runner = new ScriptedRunner(command -> {
            if (command.getFirst().equals("git")) {
                // A repository this test has not made has no files.
                return Files.isDirectory(Path.of(command.get(2)))
                        ? git.run(Cmd.of(command.toArray(String[]::new)), null)
                        : ScriptedRunner.ok();
            }
            if (command.getLast().startsWith("[ -f '/repo/")) {
                // The seed volume holds everything it is asked for.
                return ScriptedRunner.ok(java.util.regex.Pattern.compile("echo '([^']+)'")
                        .matcher(command.getLast()).results().map(held -> held.group(1))
                        .toArray(String[]::new));
            }
            return command.contains("inspect") && !imagesHeld ? ScriptedRunner.failed()
                    : ScriptedRunner.ok("cid");
        });
        boot = new Boot(TestConfig.from(Map.of("QITS_DOMAIN", "example.org",
                "QITS_PUBLIC_IP", "203.0.113.7")), new RunLog(temp.resolve("run.log")), runner);
        boot.state.wrapperDir = temp;
        boot.state.srcDir = Files.createDirectories(temp.resolve("src"));
        boot.deriveEstateFrom(EstateFixture.checkouts());

        String release = "FROM " + REGISTRY + "hub/library/golang:1.27 AS build\n"
                + "ARG GOPROXY\nCOPY go.mod go.sum ./\nRUN go mod download\nCOPY . .\n"
                + "RUN GOPROXY=off go build -o /out/r .\n";
        commit(PlatformModel.RELEASE, OLD, Map.of("go.mod", "module x\n", "go.sum", "",
                "docker/Dockerfile", release));
        commit(PlatformModel.RELEASE, NEW, Map.of("main.go", "package main\n"));
        commit("oci", OLD, Map.of("node-browser-base/Dockerfile", "FROM scratch\n"));
        commit("oci", NEW, Map.of("release-tools.Dockerfile",
                "# FROM " + REGISTRY + "qits/qits-release:2026.1223.1\nARG QITS_RELEASE_IMAGE="
                        + REGISTRY + "qits/qits-release:" + OLD + "\n",
                "testdata/Dockerfile", "FROM qits/none:" + OLD + "\n"));
        commit("platform-access-monorepo", OLD, Map.of("a", "a"));
        commit("platform-access-monorepo", NEW, Map.of("a", "b"));
        // The release the consumers lead to pins the old images, and main the new ones.
        commit("oci-workspace", OLD, Map.of("Dockerfile", workspaceBase(OLD)));
        commit("oci-workspace", NEW, Map.of("Dockerfile", workspaceBase(NEW)));
        commit(PlatformModel.WORKSPACE_DAEMON, OLD, Map.of("docker/Dockerfile",
                "ARG WORKSPACE_BASE=" + REGISTRY + "qits/workspace-base:" + OLD + "\n"));
        String consumer = "ARG WORKSPACE_IMAGE=" + REGISTRY + "qits/workspace:" + OLD + "\n";
        commit(PlatformModel.WORKSPACES, OLD, Map.of("docker/Dockerfile", consumer));
        commit(PlatformModel.PROJECTS, OLD, Map.of("docker/Dockerfile", consumer));
        commit("system-runner-daemon", OLD, Map.of("pom.xml", "<project><properties><"
                + SeedPhases.RUNNER_PIN_PROPERTY + ">1</" + SeedPhases.RUNNER_PIN_PROPERTY
                + "></properties></project>\n"));
        commit("mirror-node-daemon", OLD, Map.of("pom.xml", "<project><version>" + OLD
                + "</version></project>\n", "docker/Dockerfile", mirrorDockerfile()));
        commit("system", OLD, Map.of(SeedPhases.SYSTEM_PINS_FILE,
                "ARG SYSTEM_RUNNER=" + REGISTRY + "qits/qits-system-runner:" + OLD
                        + "\nARG MIRROR_NODE=" + REGISTRY + "qits/qits-mirror-node:" + OLD + "\n"));
    }

    /** What images-publish pushes holds every pin: main's, and not only what the consumers lead to. */
    @Test
    void everyPinnedImageIsPushed() throws Exception {
        SeedPhases seed = new SeedPhases(boot);

        List<PipelinePhases.StoreImage> pushed = PipelinePhases.storeImages(
                SeedPhases.systemRunner(boot), seed.workspaceStoreImages());

        assertThat(pushed).contains(
                new PipelinePhases.StoreImage("qits/qits-release", OLD),
                new PipelinePhases.StoreImage(SeedPhases.CLI_IMAGE, OLD),
                new PipelinePhases.StoreImage(SeedPhases.CLI_IMAGE, NEW),
                new PipelinePhases.StoreImage(SeedPhases.BROWSER_BASE_IMAGE, OLD),
                new PipelinePhases.StoreImage(SeedPhases.BROWSER_BASE_IMAGE, NEW));
        assertThat(seed.trainImagePins().keySet()).hasSize(7).allMatch(pushed::contains);
        assertThat(seed.unprovidedImages()).isEmpty();
    }

    /** An image nobody builds, and a release that is not there, are named with the file. */
    @Test
    void aPinNobodyProvidesIsNamedWithItsFile() throws Exception {
        commit("idp", OLD, Map.of("docker/Dockerfile", "FROM " + REGISTRY + "qits/new-base:" + OLD
                + "\nCOPY --from=" + REGISTRY + "qits/qits-release:2026.1223.999 /a /b\n"));

        assertThat(new SeedPhases(boot).unprovidedImages()).containsExactly(
                "qits/new-base:" + OLD + " (pinned by qits-idp-goservice/docker/Dockerfile)",
                "qits/qits-release:2026.1223.999 (pinned by qits-idp-goservice/docker/Dockerfile)");
    }

    /** The older release is built from its own tag, and a rerun that has the image builds nothing. */
    @Test
    void theOlderReleaseIsBuiltFromItsTag() throws Exception {
        var phase = new SeedPhases(boot).pinnedReleaseImages();

        phase.action().run(ctx);

        String tree = boot.state.srcDir.resolve(".exports/qits-release-service@" + OLD).toString();
        String name = "qits/qits-release:" + OLD;
        assertThat(runner.lines()).anyMatch(line -> line.contains("worktree add")
                && line.contains(tree) && line.endsWith(OLD));
        assertThat(runner.lines()).anyMatch(line -> line.contains("buildctl")
                && line.contains(tree) && line.contains("name=" + name));
        assertThat(runner.lines()).anyMatch(line -> line.endsWith(
                "tag " + name + " registry.qits.example.org/" + name));
        assertThat(Path.of(tree)).doesNotExist();

        imagesHeld = true;
        runner.argv.clear();
        assertThatThrownBy(() -> phase.action().run(ctx)).isInstanceOf(PhaseSkipped.class);
        assertThat(runner.lines()).noneMatch(line -> line.contains("buildctl"));
    }

    /**
     * The node mirror's image comes from the tag qits-system pins, with every platform input out of
     * the seed volume (qits-4827), and its pinned contracts are packed before.
     */
    @Test
    void theNodeMirrorIsBuiltFromItsTag() throws Exception {
        SeedPhases seed = new SeedPhases(boot);

        seed.mirrorNodeImages().action().run(ctx);

        String tree = boot.state.srcDir.resolve(".exports/qits-mirror-node-daemon@" + OLD).toString();
        String name = "qits/qits-mirror-node:" + OLD;
        assertThat(runner.lines()).anyMatch(line -> line.contains("worktree add")
                && line.contains(tree) && line.endsWith(OLD));
        assertThat(runner.lines()).anyMatch(line -> line.contains("buildctl")
                && line.contains(tree) && line.contains("name=" + name));
        assertThat(runner.lines()).anyMatch(line -> line.endsWith(
                "tag " + name + " registry.qits.example.org/" + name));
        assertThat(Path.of(tree)).doesNotExist();
        assertThat(seed.contractPoms(ctx)).anyMatch(pom -> pom != null
                && pom.contains("<version>" + OLD));

        imagesHeld = true;
        runner.argv.clear();
        assertThatThrownBy(() -> seed.mirrorNodeImages().action().run(ctx))
                .isInstanceOf(PhaseSkipped.class).hasMessageContaining("held: " + OLD);
        assertThat(runner.lines()).noneMatch(line -> line.contains("buildctl"));
    }

    /** A pinned mirror release that is not there is named like any other pin. */
    @Test
    void aPinnedNodeMirrorWithoutItsReleaseIsNamed() throws Exception {
        commit("system", NEW, Map.of(SeedPhases.SYSTEM_PINS_FILE, "ARG SYSTEM_RUNNER=" + REGISTRY
                + "qits/qits-system-runner:" + OLD + "\nARG MIRROR_NODE=" + REGISTRY
                + "qits/qits-mirror-node:2026.1223.999\n"));

        assertThat(new SeedPhases(boot).unprovidedImages()).containsExactly(
                "qits/qits-mirror-node:2026.1223.999 (pinned by qits-system-goservice/"
                        + SeedPhases.SYSTEM_PINS_FILE + ")");
    }

    /** What the mirror's Dockerfile takes from the platform: the two tarballs, the jars, a base. */
    private static String mirrorDockerfile() {
        String toolchain = "https://registry.qits.${QITS_DOMAIN}/artifacts/maven/maven/eu/wohlben/"
                + "qits/toolchain/";
        return "ARG QITS_DOMAIN=example.org\nARG MUSL_URL=" + toolchain
                + "x86_64-linux-musl-native/11.2.1/x86_64-linux-musl-native-11.2.1.tgz\n"
                + "FROM scratch AS tarballs\nADD $MUSL_URL /musl.tgz\n"
                + "FROM " + REGISTRY + "quay/quarkus/builder:jdk-25 AS build\nCOPY . .\n"
                + "RUN export QITS_MAVEN_REPOSITORY_URL=\"${QITS_MAVEN_REPOSITORY_URL:-https://"
                + "registry.qits.$QITS_DOMAIN/artifacts/maven/maven}\"; ./mvnw package\n"
                + "FROM alpine:3.22 AS image\nCOPY --from=build /b /b\n";
    }

    private static String workspaceBase(String version) {
        return "ARG BROWSER_BASE=" + REGISTRY + SeedPhases.BROWSER_BASE_IMAGE + ":" + version
                + "\nARG QITS_CLI_IMAGE=" + REGISTRY + SeedPhases.CLI_IMAGE + ":" + version + "\n";
    }

    /** One released commit on main. */
    private void commit(String name, String release, Map<String, String> files) throws Exception {
        Path repo = Files.createDirectories(boot.state.repoDir(name));
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.createDirectories(repo.resolve(file.getKey()).getParent());
            Files.writeString(repo.resolve(file.getKey()), file.getValue());
        }
        ProcessRunner git = new ProcessRunner(null);
        for (List<String> arguments : List.of(List.of("init", "-q", "-b", "main"),
                List.of("add", "."), List.of("-c", "user.name=t", "-c", "user.email=t@example.org",
                        "commit", "-qm", "x"), List.of("tag", release))) {
            List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
            command.addAll(arguments);
            ProcessResult result = git.run(Cmd.of(command.toArray(String[]::new)), null);
            assertThat(result.ok()).as(result.tailText(5)).isTrue();
        }
    }
}

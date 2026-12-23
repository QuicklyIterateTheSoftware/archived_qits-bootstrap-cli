package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessRunner;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>What the {@code sources} phase clones out of a wrapper that still declares the retired Java
 * runner and out of one that does not any more</b> (qits-4858), from real git repositories.
 */
class SourcesTest {

    private static final String RELEASE = "2026.1223.101";
    private static final List<String> JAVA_RUNNER =
            List.of("qits-system-runner-daemon", "qits-runner-javalib");

    @TempDir
    Path temp;

    private Boot boot;

    /**
     * The same platform before the archive and after it. Before, the two are declared, checked out
     * and pin releases of each other, which is what made a repository a replay of the train.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theRetiredJavaRunnerIsNotClonedWhetherTheWrapperDeclaresItOrNot(boolean declared)
            throws Exception {
        wrapper(declared, "qits/qits-system-runner-go");

        new SeedPhases(boot).sources().action().run(new Recorder());

        assertThat(cloned()).containsExactlyInAnyOrder("qits-bootstrap-cli", "qits-landing-app",
                "qits-system-goservice", "qits-system-runner-godaemon");
        assertThat(boot.estate().repos()).containsExactlyInAnyOrder("system",
                "system-runner-godaemon");
    }

    /**
     * A qits-system that pins the Java runner's image stops the boot here, before anything is built,
     * even while the repository that built it is still there.
     */
    @Test
    void aPinOfTheJavaRunnerStopsTheBootBeforeAnythingIsBuilt() throws Exception {
        wrapper(true, "qits/qits-system-runner");

        assertThatThrownBy(() -> new SeedPhases(boot).sources().action().run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits/qits-system-runner:" + RELEASE)
                .hasMessageContaining("the Java runner qits/qits-system-runner is retired")
                .hasMessageContaining("Release a qits-system that pins qits/qits-system-runner-go");
    }

    private List<String> cloned() throws IOException {
        try (Stream<Path> sources = Files.list(boot.state.srcDir)) {
            return sources.map(path -> path.getFileName().toString()).toList();
        }
    }

    /** A wrapper checkout with every submodule checked out, and a boot that has cloned nothing. */
    private void wrapper(boolean javaRunner, String pinnedRunner) throws Exception {
        boot = new Boot(TestConfig.from(Map.of("QITS_DOMAIN", "example.org",
                "QITS_PUBLIC_IP", "203.0.113.7")), new RunLog(temp.resolve("run.log")));
        boot.state.wrapperDir = Files.createDirectories(temp.resolve("wrapper"));
        boot.state.srcDir = Files.createDirectories(temp.resolve("src"));

        submodule("qits-bootstrap-cli", Map.of("a", "a"));
        submodule("qits-landing-app", Map.of("a", "a"));
        submodule("qits-system-goservice", Map.of(
                "go.mod", "module qits.example.com/qits-system-goservice\n",
                SeedPhases.SYSTEM_PINS_FILE, "ARG SYSTEM_RUNNER=registry.qits.${QITS_DOMAIN}/"
                        + pinnedRunner + ":" + RELEASE + "\n"));
        submodule("qits-system-runner-godaemon", Map.of("a", "a"));
        if (javaRunner) {
            submodule(JAVA_RUNNER.getFirst(), Map.of("pom.xml", "<project><properties>"
                    + "<qits.runner.version>" + RELEASE + "</qits.runner.version>"
                    + "</properties></project>\n"));
            submodule(JAVA_RUNNER.getLast(), Map.of(".config/qits/release.yml",
                    "archetype: javalib\nartifacts:\n"
                            + "  - { type: maven, name: \"eu.wohlben.qits:qits-runner-protocol\" }\n"));
        }
    }

    private void submodule(String repository, Map<String, String> files) throws Exception {
        String path = "components/" + repository + "/" + repository;
        Path modules = boot.state.wrapperDir.resolve(".gitmodules");
        Files.writeString(modules, (Files.exists(modules) ? Files.readString(modules) : "")
                + "[submodule \"" + repository + "\"]\n\tpath = " + path + "\n\turl = ../"
                + repository + ".git\n");
        Path repo = Files.createDirectories(boot.state.wrapperDir.resolve(path));
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.createDirectories(repo.resolve(file.getKey()).getParent());
            Files.writeString(repo.resolve(file.getKey()), file.getValue());
        }
        for (List<String> arguments : List.of(List.of("init", "-q", "-b", "main"),
                List.of("add", "."), List.of("-c", "user.name=t", "-c", "user.email=t@example.org",
                        "commit", "-qm", "x"), List.of("tag", RELEASE))) {
            List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
            command.addAll(arguments);
            ProcessResult result = new ProcessRunner(null).run(
                    Cmd.of(command.toArray(String[]::new)), null);
            assertThat(result.ok()).as(result.tailText(5)).isTrue();
        }
    }
}

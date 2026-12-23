package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.platform.EstateFixture;
import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessRunner;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>The Go modules the seed puts into the store</b> (qits-4819), from real git repositories. The
 * {@code h1:} sums are what {@code go mod download -json} (1.27.4) printed for the same files.
 */
class GoStoreSeedTest {

    private static final String QITS = "qits.qits-dev.eu/";

    private static final String SUMS = """
            qits.qits-dev.eu/qits-events-golden-masters v0.20261220.101 h1:OFUQZhDIJcJQq2Mgi6VzbThQBQAqWJ6FyamzTprH/2c=
            qits.qits-dev.eu/qits-events-golden-masters v0.20261220.101/go.mod h1:vZglY6dYjsKyGjnPuDi69UxjZMQqsF21hFLv0YnrvGs=
            qits.qits-dev.eu/qits-integrations-golib v0.20261220.102 h1:PY4pa7BvSrt0emEF8at0cAkr3P0DQEcC0gNU2RfahJg=
            qits.qits-dev.eu/qits-integrations-golib v0.20261220.102/go.mod h1:xKwKmYfq7XxDlqJm8fs1t5TN5unA3Nghe+b1PtJ38OQ=
            qits.qits-dev.eu/qits-integrations-golib/contracts v0.20261220.102 h1:Zhc+1Bw09NJs93InhYSWPqVvB7JILxfJins4N1KbMIs=
            qits.qits-dev.eu/qits-integrations-golib/contracts v0.20261220.102/go.mod h1:R18v5mQXSa2MxROHmFIhQBPz6FcMu96tOpIhu9P5PKA=
            """;

    private static final String REQUIRES = """
            module qits.qits-dev.eu/qits-idp-goservice

            require (
            \tqits.qits-dev.eu/qits-events-golden-masters v0.20261220.101
            \tqits.qits-dev.eu/qits-integrations-golib v0.20261220.102
            \tqits.qits-dev.eu/qits-integrations-golib/contracts v0.20261220.102
            )
            """;

    @TempDir
    Path temp;

    private Boot boot;
    private String note;
    private final Recorder ctx = new Recorder() {
        @Override
        public void note(String text) {
            note = text;
        }
    };

    /** The staged directory as {@code docker cp} saw it, and the last upload container's script. */
    private final List<String> copied = new ArrayList<>();
    private String script;

    @BeforeEach
    void aBootWithAProviderAndALibrary() throws Exception {
        ProcessRunner git = new ProcessRunner(null);
        boot = new Boot(TestConfig.from(Map.of("QITS_DOMAIN", "qits-dev.eu",
                "QITS_PUBLIC_IP", "203.0.113.7")), new RunLog(temp.resolve("run.log")),
                new ScriptedRunner(command -> {
                    if (command.getFirst().equals("git")) {
                        // A repository this test has not made has no files.
                        return Files.isDirectory(Path.of(command.get(2)))
                                ? git.run(Cmd.of(command.toArray(String[]::new)), null)
                                : ScriptedRunner.ok();
                    }
                    if (command.contains("cp")) {
                        copied.addAll(files(Path.of(command.get(command.size() - 2)
                                .replaceAll("/\\.$", ""))));
                    }
                    if (command.contains("create")) {
                        script = command.getLast();
                    }
                    return command.contains("start")
                            ? ScriptedRunner.ok("store-seed: 6 uploaded, 0 already held")
                            : ScriptedRunner.ok("cid");
                }), new Idp());
        boot.state.bootstrapSecret = "boot";
        boot.state.srcDir = Files.createDirectories(temp.resolve("src"));
        // The modules' repositories are looked up among the wrapper's submodules.
        Files.copy(Path.of("src/test/resources/estate/.gitmodules.fixture"),
                temp.resolve(".gitmodules"));
        boot.state.wrapperDir = temp;
        boot.deriveEstateFrom(EstateFixture.checkouts());
        repository("events-goservice", "2026.1220.101", Map.of("golden-masters/a.json", "{}\n",
                "main.go", "package main\n"));
        repository("integrations-golib", "2026.1220.102", Map.of(
                "go.mod", "module qits.qits-dev.eu/qits-integrations-golib\n",
                "lib.go", "package lib\n",
                "contracts/go.mod", "module qits.qits-dev.eu/qits-integrations-golib/contracts\n",
                "contracts/c.go", "package contracts\n",
                "testdata/go.mod", "module x\nrequire qits.qits-dev.eu/qits-none v0.20261220.1\n"));
    }

    /**
     * Golden masters, a library and the module in its subdirectory, each a {@code .mod} and a
     * {@code .zip} at the path the store serves it from, hashing to what the consumer's go.sum
     * says. The library's zip leaves the nested module out, and testdata pins nothing.
     */
    @Test
    void everyPinnedModuleIsPackedAsItsGoSumHoldsIt() throws Exception {
        repository("idp", "2026.1220.103", Map.of("go.mod", REQUIRES, "go.sum", SUMS));

        seed();

        assertThat(note).as(String.join("\n", ctx.logs))
                .endsWith("; Go modules: 6 uploaded, 0 already held");

        assertThat(copied).containsExactly(
                QITS + "qits-events-golden-masters/@v/v0.20261220.101.mod",
                QITS + "qits-events-golden-masters/@v/v0.20261220.101.zip",
                QITS + "qits-integrations-golib/@v/v0.20261220.102.mod",
                QITS + "qits-integrations-golib/@v/v0.20261220.102.zip",
                QITS + "qits-integrations-golib/contracts/@v/v0.20261220.102.mod",
                QITS + "qits-integrations-golib/contracts/@v/v0.20261220.102.zip");
        assertThat(ctx.logs).noneMatch(line -> line.startsWith("!!"));
        assertThat(script).contains("/artifacts/go/go'\n");
        assertThat(boot.state.srcDir.resolve(".exports/go-modules")).doesNotExist();
    }

    /** What nobody provides is named with who pins it, and the boot goes on with the rest. */
    @Test
    void aModuleNobodyProvidesIsNamedAndNotSent() throws Exception {
        String gone = QITS + "qits-integrations-golib v0.20261221.1";
        String retired = QITS + "qits-gone-golden-masters v0.20261220.1";
        repository("idp", "2026.1220.103", Map.of("go.mod", REQUIRES,
                "go.sum", SUMS.replace("OFUQ", "AAAA") + gone + "/go.mod h1:x=\n"
                        + retired + " h1:y=\n"));

        seed();

        assertThat(copied).hasSize(4).noneMatch(file -> file.contains("golden-masters"));
        List<String> warned = ctx.logs.stream().filter(line -> line.startsWith("!!")).toList();
        assertThat(warned).hasSize(3).allMatch(line ->
                line.endsWith("(pinned by qits-idp-goservice/go.mod)"));
        assertThat(warned).anyMatch(line -> line.contains(gone)
                && line.contains("has neither the tag 2026.1221.1"));
        assertThat(warned).anyMatch(line -> line.contains(retired)
                && line.contains("which this boot does not clone"));
        assertThat(warned).anyMatch(line -> line.contains("qits-events-golden-masters")
                && line.contains("the go.sum of qits-idp-goservice/go.mod wants"));
    }

    /** The store refuses modules of another domain, so they are not sent, and that is said once. */
    @Test
    void modulesOfAnotherDomainAreNotSent() throws Exception {
        repository("idp", "2026.1220.103", Map.of(
                "go.mod", REQUIRES.replace("qits.qits-dev.eu", "qits.example.org"),
                "go.sum", SUMS.replace("qits.qits-dev.eu", "qits.example.org")));

        seed();

        assertThat(note).endsWith("; Go modules: none");
        assertThat(copied).isEmpty();
        assertThat(ctx.logs).filteredOn(line -> line.startsWith("!!")).singleElement().asString()
                .contains("the store takes Go modules of qits.qits-dev.eu/ alone")
                .contains("qits.example.org/qits-events-golden-masters v0.20261220.101");
    }

    /** The script, run against a fake curl: a held file is left alone, so a rerun is harmless. */
    @Test
    void theUploadLeavesWhatTheStoreHolds() throws Exception {
        Path modules = temp.resolve("modules");
        for (String file : List.of("a/@v/v1.mod", "a/@v/v1.zip", "b/@v/v1.mod", "b/@v/v1.zip")) {
            Files.createDirectories(modules.resolve(file).getParent());
            Files.writeString(modules.resolve(file), "x");
        }
        Path bin = Files.createDirectories(temp.resolve("bin"));
        Path log = temp.resolve("curl.log");
        Files.writeString(bin.resolve("curl"), """
                #!/bin/sh
                for a in "$@"; do url=$a; done
                case "$*" in
                  *" -I "*) case "$url" in */a/*) printf 200 ;; *) printf 404 ;; esac ;;
                  *) echo "$url" >> %s ;;
                esac
                """.formatted(log));
        bin.resolve("curl").toFile().setExecutable(true);
        ProcessBuilder builder = new ProcessBuilder("sh", "-c",
                SeedPhases.goStoreSeedScript("https://store/go/go", "Bearer t")
                        .replace("/tmp/", temp + "/")
                        .replace("cd " + SeedPhases.GO_STORE_SEED_DIR + "\n",
                                "cd " + modules + "\n")).redirectErrorStream(true);
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        Process run = builder.start();
        String out = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(run.waitFor()).as(out).isZero();
        assertThat(out).contains("store-seed: 2 uploaded, 2 already held");
        assertThat(Files.readAllLines(log)).containsExactly("https://store/go/go/b/@v/v1.mod",
                "https://store/go/go/b/@v/v1.zip");
        assertThatThrownBy(() -> SeedPhases.goStoreSeedScript("https://store/go/go", null))
                .hasMessageContaining("never published to bare");
    }

    private void seed() throws Exception {
        new SeedPhases(boot).storeSeed().action().run(ctx);
    }

    /** The idp that commissions the publishing credential. */
    private static final class Idp extends Http {
        @Override
        public Response get(String url, Map<String, String> headers) {
            return new Response(200, "");
        }

        @Override
        public Response postJson(String url, String json, Map<String, String> headers) {
            return new Response(201, "{\"clientId\":\"dyn-publish\",\"secret\":\"issued\"}");
        }

        @Override
        public Response postForm(String url, String user, String password,
                                 Map<String, String> form) {
            return new Response(200, "{\"access_token\":\"minted\",\"expires_in\":3600}");
        }
    }

    /** One checkout with one released commit on main. */
    private void repository(String name, String release, Map<String, String> files)
            throws Exception {
        Path repo = Files.createDirectories(boot.state.repoDir(name));
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path target = repo.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue());
        }
        ProcessRunner runner = new ProcessRunner(null);
        for (List<String> git : List.of(List.of("init", "-q", "-b", "main"), List.of("add", "."),
                List.of("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", "x"),
                List.of("tag", release))) {
            List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
            command.addAll(git);
            ProcessResult result = runner.run(Cmd.of(command.toArray(String[]::new)), null);
            assertThat(result.ok()).as(result.tailText(5)).isTrue();
        }
    }

    private static List<String> files(Path directory) {
        try (Stream<Path> walk = Files.walk(directory)) {
            return walk.filter(Files::isRegularFile)
                    .map(file -> directory.relativize(file).toString()).sorted().toList();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}

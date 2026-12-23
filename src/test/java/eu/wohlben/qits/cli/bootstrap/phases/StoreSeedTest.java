package eu.wohlben.qits.cli.bootstrap.phases;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.api.Json;
import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.platform.ComposeTemplate;
import eu.wohlben.qits.cli.bootstrap.platform.EstateFixture;
import eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration;
import eu.wohlben.qits.cli.bootstrap.platform.NpmSeed;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>The Go modules (qits-4819) and the npm packages (qits-4824) the seed puts into the store</b>,
 * from real git repositories. The {@code h1:} sums are what {@code go mod download -json} (1.27.4)
 * printed for the same files.
 */
class StoreSeedTest {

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

    /** The staged files as {@code docker cp} saw them, and the last upload container's script. */
    private final Map<String, String> sent = new TreeMap<>();
    private String script;

    /** What the qits-npm-seed volume holds. */
    private final Map<String, byte[]> volume = new TreeMap<>();

    /** Each setting sent to the deployer, by its place. */
    private final Map<String, String> settings = new TreeMap<>();

    @BeforeEach
    void aBootWithAProviderAndALibrary() throws Exception {
        aBootOn("qits-dev.eu");
    }

    private void aBootOn(String domain) throws Exception {
        ProcessRunner git = new ProcessRunner(null);
        boot = new Boot(TestConfig.from(Map.of("QITS_DOMAIN", domain,
                "QITS_PUBLIC_IP", "203.0.113.7")), new RunLog(temp.resolve("run.log")),
                new ScriptedRunner(command -> {
                    if (command.getFirst().equals("git")) {
                        // A repository this test has not made has no files.
                        return Files.isDirectory(Path.of(command.get(2)))
                                ? git.run(Cmd.of(command.toArray(String[]::new)), null)
                                : ScriptedRunner.ok();
                    }
                    if (command.contains("run")) {
                        return ScriptedRunner.ok(volume.keySet().toArray(String[]::new));
                    }
                    if (command.contains("cp")) {
                        String from = command.get(command.size() - 2);
                        if (!from.startsWith("cid:")) {
                            // A directory is what is uploaded, a file a source to build.
                            if (Files.isDirectory(Path.of(from))) {
                                sent.putAll(files(Path.of(from)));
                            }
                        } else if (volume.containsKey(from.replace("cid:/qits-npm/", ""))) {
                            write(Path.of(command.getLast()),
                                    volume.get(from.replace("cid:/qits-npm/", "")));
                        } else {
                            return ScriptedRunner.failed("no such file");
                        }
                    }
                    if (command.contains("create") && command.contains("-c")) {
                        script = command.getLast();
                        // Where the seed and the deployed store both answer (qits-4839).
                        if (script.contains("store-seed: ")) {
                            assertThat(command).containsSubsequence("--network", "qits-private");
                        }
                    }
                    return command.contains("start")
                            ? ScriptedRunner.ok("store-seed: 6 uploaded, 0 already held")
                            : ScriptedRunner.ok("cid");
                }), new Platform());
        boot.state.bootstrapSecret = "boot";
        boot.state.srcDir = Files.createDirectories(temp.resolve("src"));
        // The modules' repositories are looked up among the wrapper's submodules.
        Files.copy(Path.of("src/test/resources/estate/.gitmodules.fixture"),
                temp.resolve(".gitmodules"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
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
                .endsWith("; Go modules: 6 uploaded, 0 already held; npm packages: none");

        assertThat(sent.keySet()).containsExactly(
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

        assertThat(sent.keySet()).hasSize(4).noneMatch(file -> file.contains("golden-masters"));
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

    /**
     * <b>On another domain than the sources', their prefix reaches the store and every service that
     * has to know it</b> (qits-4823): the seed stack's four, and the deployer's rows of all six.
     */
    @Test
    void thePrefixOfTheSourcesReachesEveryServiceOfAnotherDomain() throws Exception {
        deleteCheckouts();
        aBootOn("example.org");
        repository("idp", "2026.1220.103", Map.of("go.mod", REQUIRES, "go.sum", SUMS));

        seed();
        writeSettings();

        assertThat(sent.keySet()).as(String.join("\n", ctx.logs)).hasSize(6)
                .allMatch(file -> file.startsWith(QITS));
        assertThat(ctx.logs).noneMatch(line -> line.startsWith("!!"));
        assertThat(told(stack())).isEqualTo(Map.of(
                "prod-qits-artifacts-goservice QITS_GO_MODULE_PREFIX", "qits.qits-dev.eu",
                "prod-qits-system-go QITS_GO_MODULE_PREFIX", "qits.qits-dev.eu",
                "prod-qits-workspaces-goservice QITS_GO_MODULE_PREFIX", "qits.qits-dev.eu",
                "prod-qits-projects-goservice QITS_GO_MODULE_PREFIX", "qits.qits-dev.eu"));
        assertThat(told(settings)).isEqualTo(Map.of(
                "qits-artifacts-goservice/prod/QITS_GO_MODULE_PREFIX", PREFIX_ROW,
                "qits-release/prod/QITS_GO_MODULE_PREFIX", PREFIX_ROW,
                "qits-system-go/prod/QITS_GO_MODULE_PREFIX", PREFIX_ROW,
                "qits-workspaces-goservice/prod/QITS_GO_MODULE_PREFIX", PREFIX_ROW,
                "qits-projects-goservice/prod/QITS_GO_MODULE_PREFIX", PREFIX_ROW,
                "qits-maintenance-goservice/prod/QITS_MAINTENANCE_INTERNAL_GO_PREFIXES",
                PREFIX_ROW));
    }

    private static final String PREFIX_ROW = "{\"value\":\"qits.qits-dev.eu\",\"secret\":false}";

    /** On the sources' own domain every service derives the prefix, so none is told it. */
    @Test
    void nobodyIsToldThePrefixOnTheSourcesOwnDomain() throws Exception {
        writeSettings();

        assertThat(settings).isNotEmpty();
        assertThat(told(settings)).isEmpty();
        assertThat(told(stack())).isEmpty();
    }

    /** Two prefixes stop the boot with the files of each, whether a name or a pin carries one. */
    @Test
    void filesThatDisagreeOnThePrefixStopTheBootByName() throws Exception {
        repository("idp", "2026.1220.103", Map.of("go.mod", "module qits.example.org/qits-idp\n"));
        repository("system", "2026.1220.104", Map.of(
                "go.mod", "module qits.qits-dev.eu/qits-system-goservice\n",
                "go.sum", "qits.example.net/qits-x v0.20261220.1/go.mod h1:x=\n"));

        assertThatThrownBy(() -> boot.sourceNames()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits.example.org in qits-idp-goservice/go.mod;")
                .hasMessageContaining("qits.example.net in qits-system-goservice/go.mod;")
                .hasMessageEndingWith("qits.qits-dev.eu in qits-integrations-golib/contracts/go.mod, "
                        + "qits-integrations-golib/go.mod, qits-system-goservice/go.mod");
    }

    @Test
    void sourcesWithoutAPlatformModuleStopTheBoot() throws Exception {
        deleteCheckouts();

        assertThatThrownBy(() -> boot.sourceNames()).hasMessageContaining("no go.mod")
                .hasMessageContaining("qits.<domain>/<repository>");
    }

    /** The three services refuse to start on a prefix of another shape. */
    @Test
    void aPrefixTheServicesRefuseStopsTheBoot() throws Exception {
        deleteCheckouts();
        repository("idp", "2026.1220.103", Map.of("go.mod", "module qits.Example.org/qits-idp\n"));

        assertThatThrownBy(() -> boot.sourceNames()).hasMessageContaining("'qits.Example.org'");
    }

    private void deleteCheckouts() throws IOException {
        try (Stream<Path> walk = Files.walk(boot.state.srcDir)) {
            for (Path file : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    private void writeSettings() throws Exception {
        boot.state.pgSuperuserPassword = "pg";
        new PipelinePhases(boot).deploymentSettings().action().run(ctx);
    }

    /** Every environment variable of the stack file, as {@code <service> <name>}. */
    private Map<String, String> stack() throws Exception {
        Path declaration = boot.state.repoDir(PlatformModel.GITHOST).resolve(GithostDeclaration.PATH);
        Files.createDirectories(declaration.getParent());
        Files.writeString(declaration, "resources: postgresql:db, postgresql:eventstream:qits_e, "
                + "idp:client\nvolumes: private:data:/data\n");
        JsonNode services = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(
                new org.yaml.snakeyaml.Yaml().<Map<String, Object>>load(
                        ComposeTemplate.compose(new SeedPhases(boot).tokens())).get("services"));
        Map<String, String> environment = new TreeMap<>();
        services.properties().forEach(service -> service.getValue().path("environment").properties()
                .forEach(variable -> environment.put(service.getKey() + " " + variable.getKey(),
                        variable.getValue().asText())));
        assertThat(environment).isNotEmpty();
        return environment;
    }

    /** The entries that tell a service a Go module prefix. */
    private static Map<String, String> told(Map<String, String> places) {
        Map<String, String> told = new TreeMap<>(places);
        told.keySet().removeIf(place -> !place.contains("GO_MODULE_PREFIX")
                && !place.contains("GO_PREFIXES"));
        return told;
    }

    /**
     * Two versions of one package: main's lock pins one, and the commit a service's submodule
     * stands at pins the other. Each is sent as {@code npm publish} sends it, less the
     * {@code latest} tag, and qits-landing-app's pin is not: the train does not release it.
     */
    @Test
    void everyPinnedPackageIsSentWithTheIntegrityOfItsLocks() throws Exception {
        String old = angular("2026.1222.191233");
        String current = angular("2026.1222.200000");
        repository("idp-frontend", "2026.1222.1", Map.of("package-lock.json",
                lock("angular", "2026.1222.191233", old)));
        String pinned = git("idp-frontend", "rev-parse", "HEAD");
        repository("idp-frontend", "2026.1222.2", Map.of("package-lock.json",
                lock("angular", "2026.1222.200000", current)));
        submodule("idp", "qits-idp-frontend", pinned);
        repository("landing-app", "2026.1222.3", Map.of("package-lock.json",
                lock("events-golden-masters", "2026.1220.101", "sha512-x")));

        seed();

        assertThat(ctx.logs).noneMatch(line -> line.startsWith("!!"));
        assertThat(note).endsWith("; npm packages: 6 uploaded, 0 already held");
        assertThat(script).contains("/artifacts/npm/npm'\n");
        assertThat(sent.keySet()).containsExactly("@qits/angular/-/angular-2026.1222.191233.tgz",
                "@qits/angular/-/angular-2026.1222.200000.tgz");
        JsonNode document = Json.parse(sent.get("@qits/angular/-/angular-2026.1222.191233.tgz"));
        assertThat(document.path("name").asText()).isEqualTo("@qits/angular");
        assertThat(document.path("dist-tags").properties()).extracting(Map.Entry::getKey)
                .containsExactly("bootstrap");
        JsonNode version = document.path("versions").path("2026.1222.191233");
        assertThat(version.path("license").asText()).isEqualTo("MIT");
        assertThat(version.path("dist").path("integrity").asText()).isEqualTo(old);
        JsonNode attachment = document.path("_attachments")
                .path("@qits/angular-2026.1222.191233.tgz");
        assertThat(Base64.getDecoder().decode(attachment.path("data").asText()))
                .isEqualTo(volume.get("qits-angular-2026.1222.191233.tgz"));
        assertThat(boot.state.srcDir.resolve(".exports/npm-packages")).doesNotExist();
    }

    /** What nobody provides, or comes out as other bytes, is named with who pins it. */
    @Test
    void aPackageNobodyProvidesIsNamedAndNotSent() throws Exception {
        String good = angular("2026.1222.1");
        angular("2026.1222.2");
        String unbuilt = angular("2026.1222.3");
        volume.remove("qits-angular-2026.1222.3.tgz");
        repository("idp-frontend", "2026.1222.4", Map.of(
                "package-lock.json", lock("angular", "2026.1222.1", good),
                "a/package-lock.json", lock("angular", "2026.1222.2", "sha512-other"),
                "b/package-lock.json", lock("angular", "2026.1222.3", unbuilt),
                "c/package-lock.json", lock("angular", "2026.1222.9", good),
                "d/package-lock.json", lock("gone", "2026.1222.1", good),
                "e/package-lock.json", "{}"));
        submodule("idp", "qits-idp-frontend", "1234567890123456789012345678901234567890");

        seed();

        assertThat(sent.keySet()).as(String.join("\n", ctx.logs))
                .containsExactly("@qits/angular/-/angular-2026.1222.1.tgz");
        List<String> warned = ctx.logs.stream().filter(line -> line.startsWith("!!")).toList();
        assertThat(warned).hasSize(6);
        for (String wanted : List.of(
                "@qits/angular@2026.1222.2: built from its release it is sha512-",
                "qits-idp-frontend/a/package-lock.json wants sha512-other",
                "@qits/angular@2026.1222.3 is not in qits-npm-seed",
                "@qits/angular@2026.1222.9 (pinned by qits-idp-frontend/c/package-lock.json) cannot",
                "@qits/gone@2026.1222.1 (pinned by qits-idp-frontend/d/package-lock.json) cannot",
                "qits-idp-frontend/e/package-lock.json has no `packages` map",
                "the @qits packages qits-idp-goservice/webui pins: cannot list the files")) {
            assertThat(warned).anyMatch(line -> line.contains(wanted));
        }
    }

    /** The script, run against a fake curl: a held file is left alone, so a rerun is harmless. */
    @Test
    void theUploadLeavesWhatTheStoreHolds() throws Exception {
        assertThat(upload("held/@v/v1.mod", "held/@v/v1.zip", "b/@v/v1.mod", "b/@v/v1.zip"))
                .containsExactly("https://store/go/go/b/@v/v1.mod",
                        "https://store/go/go/b/@v/v1.zip");
        assertThatThrownBy(() -> SeedPhases.stagedStoreSeedScript("https://store/go/go", null))
                .hasMessageContaining("never published to bare");
    }

    /** An npm package is asked for as its tarball and published at its name. */
    @Test
    void anNpmPackageIsPublishedAtItsName() throws Exception {
        assertThat(upload("@qits/held/-/held-1.tgz", "@qits/held/-/x-1.tgz",
                "@qits/b/-/b-1.tgz", "@qits/b/-/b-2.tgz"))
                .containsExactly("https://store/go/go/@qits/b", "https://store/go/go/@qits/b");
    }

    /** Runs the upload of four files, two of them held, and answers the urls it sent to. */
    private List<String> upload(String... names) throws Exception {
        Path staged = temp.resolve("staged");
        for (String file : names) {
            Files.createDirectories(staged.resolve(file).getParent());
            Files.writeString(staged.resolve(file), "x");
        }
        Path bin = Files.createDirectories(temp.resolve("bin"));
        Path log = temp.resolve("curl.log");
        Files.writeString(bin.resolve("curl"), """
                #!/bin/sh
                for a in "$@"; do url=$a; done
                case "$*" in
                  *" -I "*) case "$url" in */held/*) printf 200 ;; *) printf 404 ;; esac ;;
                  *) echo "$url" >> %s ;;
                esac
                """.formatted(log));
        bin.resolve("curl").toFile().setExecutable(true);
        ProcessBuilder builder = new ProcessBuilder("sh", "-c",
                SeedPhases.stagedStoreSeedScript("https://store/go/go", "Bearer t")
                        .replace("/tmp/", temp + "/")
                        .replace("cd " + SeedPhases.STAGED_STORE_SEED_DIR + "\n",
                                "cd " + staged + "\n")).redirectErrorStream(true);
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        Process run = builder.start();
        String out = new String(run.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(run.waitFor()).as(out).isZero();
        assertThat(out).contains("store-seed: 2 uploaded, 2 already held");
        return Files.readAllLines(log);
    }

    /** A release of the library, with its tarball in the volume. Answers the integrity. */
    private String angular(String version) throws Exception {
        repository("integrations-angular-jslib", version, Map.of("pnpm-lock.yaml", "packages:\n",
                "package.json", "{\"name\":\"@qits/angular\",\"version\":\"" + version
                        + "\",\"license\":\"MIT\"}"));
        Path tarball = temp.resolve("angular.tgz");
        git("integrations-angular-jslib", "archive", "--format=tar.gz", "--prefix=package/", "-o",
                tarball.toString(), version);
        volume.put("qits-angular-" + version + ".tgz", Files.readAllBytes(tarball));
        return NpmSeed.integrity(Files.readAllBytes(tarball));
    }

    private static String lock(String name, String version, String integrity) {
        return "{\"packages\":{\"\":{},\"node_modules/@qits/" + name + "\":{\"version\":\"" + version
                + "\",\"integrity\":\"" + integrity + "\"}}}";
    }

    /** A checkout whose main records a submodule at webui. */
    private void submodule(String name, String submodule, String commit) throws Exception {
        repository(name, "2026.1222.100", Map.of(".gitmodules", "[submodule \"" + submodule
                + "\"]\n\tpath = webui\n\turl = ../" + submodule + ".git\n"));
        git(name, "update-index", "--add", "--cacheinfo", "160000," + commit + ",webui");
        commit(name);
    }

    private void seed() throws Exception {
        new SeedPhases(boot).storeSeed().action().run(ctx);
    }

    /** The idp that commissions the publishing credential, and the deployer's settings door. */
    private final class Platform extends Http {
        @Override
        public Response putJson(String url, String json, Map<String, String> headers) {
            settings.put(url.substring(url.indexOf("/settings/") + "/settings/".length()), json);
            return new Response(200, "{}");
        }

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

    /** One more released commit on main of a checkout. */
    private void repository(String name, String release, Map<String, String> files)
            throws Exception {
        Path repo = Files.createDirectories(boot.state.repoDir(name));
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path target = repo.resolve(file.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, file.getValue());
        }
        git(name, "init", "-q", "-b", "main");
        git(name, "add", ".");
        commit(name);
        git(name, "tag", release);
    }

    private void commit(String name) throws Exception {
        git(name, "-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", "x");
    }

    private String git(String name, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C",
                boot.state.repoDir(name).toString()));
        command.addAll(List.of(arguments));
        ProcessResult result = new ProcessRunner(null).run(
                Cmd.of(command.toArray(String[]::new)), null);
        assertThat(result.ok()).as(result.tailText(5)).isTrue();
        return result.trimmed();
    }

    private static Map<String, String> files(Path directory) {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(directory)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                files.put(directory.relativize(file).toString(),
                        Files.readString(file, StandardCharsets.ISO_8859_1));
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return files;
    }

    private static void write(Path file, byte[] bytes) {
        try {
            Files.write(file, bytes);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}

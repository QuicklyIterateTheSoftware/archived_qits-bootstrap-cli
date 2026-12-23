package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.config.BootstrapConfig;
import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.bootstrap.graph.manifest.DeploymentDeclaration;
import eu.wohlben.qits.cli.bootstrap.platform.CheckoutProjectSource;
import eu.wohlben.qits.cli.bootstrap.platform.ComposeTemplate;
import eu.wohlben.qits.cli.bootstrap.platform.DeploymentSettings;
import eu.wohlben.qits.cli.bootstrap.platform.GitModules;
import eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration;
import eu.wohlben.qits.cli.bootstrap.platform.GoSeed;
import eu.wohlben.qits.cli.bootstrap.platform.MavenPins;
import eu.wohlben.qits.cli.bootstrap.platform.MuslToolchain;
import eu.wohlben.qits.cli.bootstrap.platform.NpmSeed;
import eu.wohlben.qits.cli.bootstrap.platform.PinnedVersions;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.platform.SourceNames;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * <b>Every file of another repository that a seed reads, read for real</b> (qits-4728). The other
 * tests read copies, so a file that moves in its own repository breaks the next bootstrap and no
 * test. This one hands the real files to the methods the phases call.
 *
 * <pre>./mvnw test -Dtest=SeedSiblingsTest -Dseed.siblings=&lt;wrapper checkout&gt;</pre>
 *
 * <p>The directory is a checkout of qits-qits: its {@code .gitmodules}, and each submodule checked
 * out with its tags at the path declared there. Without the property nothing is checked and the
 * test is skipped, because a lone clone has no siblings. With it, a repository that is not there is
 * a failure. {@code .config/qits/release-steps.yml} runs it in the release gate on every sibling's
 * main.
 *
 * <p>The property has no {@code qits.} prefix on purpose: surefire hands it to every test, and the
 * program's strict configuration refuses a {@code qits.*} key it does not know.
 *
 * <p>One test per seed, so one run reports every break. A failure names the seed, the repository and
 * the file. No docker: what a build does with a good Dockerfile stays a real bootstrap's to prove.
 */
class SeedSiblingsTest {

    static final String SIBLINGS = "seed.siblings";

    @TempDir
    Path temp;

    private Path wrapper;
    private Boot boot;
    private SeedPhases seed;

    /** What one seed does with the files of one repository. */
    @FunctionalInterface
    private interface Check {
        void run() throws Exception;
    }

    @TestFactory
    Stream<DynamicTest> everySeedReadsItsSiblingsRealFiles() throws IOException {
        String siblings = System.getProperty(SIBLINGS, "");
        if (siblings.isBlank()) {
            return Stream.of(DynamicTest.dynamicTest("the siblings' real files",
                    () -> Assumptions.abort("no siblings to read. Run it with -D" + SIBLINGS
                            + "=<a qits-qits checkout with its submodules and their tags>")));
        }
        wrapper = Path.of(siblings).toAbsolutePath().normalize();
        standBoot();

        List<DynamicTest> cases = new ArrayList<>();
        for (String name : SeedPhases.namedBuilds().keySet()) {
            cases.add(check("sources", name, GitModules.FILE, () -> declared(name)));
        }
        cases.add(check("sources", null, "the declarations of every repository",
                () -> boot.estate()));
        cases.add(check("applications", null, "the deployments.yml of every deployable",
                this::applications));
        for (String library : SeedPhases.SEED_LIBRARIES) {
            cases.add(check("maven-seed", library, PinnedVersions.ROOT_POM, () -> library(library)));
        }
        for (String image : PlatformModel.CORE) {
            cases.add(check("seed-image-" + image, image, PlatformModel.dockerfilePath(image),
                    () -> SeedPhases.seedImageDockerfile(image, boot.state.repoDir(image))));
            if (PlatformModel.goSeedImage(image)) {
                cases.add(check("seed-image-" + image, image, "go.mod", () -> goSources(
                        SeedPhases.goSeedModules(boot.state.repoDir(image)))));
            }
            // The database has a deployments.yml and is no application of the stack, and the
            // deploy-only ones get every setting from the deployer.
            if (!image.equals("oci-postgresql") && !PlatformModel.SEED_DEPLOY_ONLY.contains(image)) {
                cases.add(check("compose-file", image, DeploymentDeclaration.PATH,
                        () -> stackSettings(image)));
            }
        }
        cases.add(check("seed-githost-storage", PlatformModel.GITHOST, GithostDeclaration.PATH,
                () -> seed.githostDeclaration().requireSeedApplication()));
        for (String image : SeedPhases.STEP_IMAGES) {
            cases.add(check("step-image-" + image, "oci", image + "/Dockerfile",
                    () -> SeedPhases.stepImageDockerfile(boot.state.repoDir("oci"), image)));
        }
        cases.add(check("step-image-release-tools", "oci", SeedPhases.RELEASE_TOOLS_DOCKERFILE,
                () -> SeedPhases.releaseToolsDockerfile(boot.state.repoDir("oci"))));
        cases.add(check("seed-image-release-pinned", PlatformModel.RELEASE,
                "the older releases the train pins", this::pinnedReleases));
        cases.add(check("images-publish", null, "the platform images the train's Dockerfiles pin",
                this::trainImages));
        cases.add(check("seed-toolchain", SeedPhases.TOOLCHAIN_REPO,
                SeedPhases.MUSL_BUILDER_DOCKERFILE, () -> SeedPhases.toolchainScript(
                        MuslToolchain.read(read(SeedPhases.TOOLCHAIN_REPO,
                                SeedPhases.MUSL_BUILDER_DOCKERFILE),
                                SeedPhases.MUSL_BUILDER_ORIGIN))));
        cases.add(check("musl-builder", SeedPhases.TOOLCHAIN_REPO,
                SeedPhases.MUSL_BUILDER_DOCKERFILE, () -> SeedPhases.muslBuilderDockerfile(
                        read(SeedPhases.TOOLCHAIN_REPO, SeedPhases.MUSL_BUILDER_DOCKERFILE))));
        cases.add(check("seed-golden-masters", "runner", PinnedVersions.ROOT_POM,
                this::runnerLibraryPins));
        cases.add(check("system-runner-image", "system", SeedPhases.SYSTEM_PINS_FILE,
                () -> runnerImage(SeedPhases.systemRunner(boot))));
        cases.add(check("system-runner-image", "system-runner-godaemon", "its newest release",
                this::newestGoRunnerImage));
        cases.add(check("seed-image-mirror-node", SeedPhases.MIRROR_NODE_DAEMON,
                "docker/Dockerfile", this::mirrorNode));
        cases.add(check("workspace image pin", PlatformModel.WORKSPACES,
                SeedPhases.GO_WORKSPACE_IMAGE_FILE, () -> SeedPhases.workspaceImagePin(
                        PlatformModel.WORKSPACES,
                        read(PlatformModel.WORKSPACES, SeedPhases.GO_WORKSPACE_IMAGE_FILE))));
        cases.add(check("workspace image pin", PlatformModel.PROJECTS,
                SeedPhases.GO_WORKSPACE_IMAGE_FILE, () -> SeedPhases.projectsWorkspaceImagePin(
                        read(PlatformModel.PROJECTS, SeedPhases.GO_WORKSPACE_IMAGE_FILE))));
        cases.add(check("seed-qits-cli", "platform-access-monorepo", "docker/Dockerfile",
                this::qitsCli));
        cases.add(check("seed-qits-cli", "platform-access-monorepo", "go.mod",
                this::qitsCliModules));
        cases.add(check("seed-node-browser-base", "oci", SeedPhases.BROWSER_BASE_DOCKERFILE,
                this::browserBases));
        cases.add(check("seed-workspace-base", "oci-workspace", "Dockerfile",
                this::workspaceBases));
        cases.add(check("seed-workspace", PlatformModel.WORKSPACE_DAEMON,
                SeedPhases.WORKSPACE_DOCKERFILE, this::workspaces));
        cases.add(check("seed-workspace", PlatformModel.WORKSPACE_DAEMON, "go.mod",
                this::workspaceModules));
        cases.add(check("store-seed", null, "the golden masters and pacts of every pom.xml",
                this::mavenContracts));
        cases.add(check("deployment-settings", null, "the prefix of the platform's Go modules",
                this::goModulePrefix));
        cases.add(check("deployment-settings", null, "the application of every row",
                this::settingsApplications));
        cases.add(check("store-seed", null, "the Go modules of every go.mod", this::goStore));
        cases.add(check("store-seed", null, "the public release tags of those modules",
                this::publicTags));
        cases.add(check("store-seed", null, "the @qits packages of every package-lock.json",
                this::npmStore));
        cases.add(check("store-seed", null, "the tarballs of those packages", this::npmTarballs));
        return cases.stream();
    }

    /**
     * A boot standing on the siblings. Its sources directory holds one checkout per repository,
     * under the repository's name, so here it is links into the wrapper: nothing is copied, and
     * the phases' own methods find the files where they always do.
     */
    private void standBoot() throws IOException {
        Path sources = Files.createDirectories(temp.resolve("src"));
        boot = new Boot(TestConfig.from(Map.of("QITS_DOMAIN", "example.org",
                "QITS_PUBLIC_IP", "203.0.113.7",
                "QITS_SRC", sources.toString())), new RunLog(temp.resolve("run.log")));
        boot.state.wrapperDir = wrapper;
        boot.state.srcDir = sources;
        seed = new SeedPhases(boot);
        for (String name : boot.state.sourceRepos()) {
            Files.createSymbolicLink(boot.state.repoDir(name), boot.state.wrapperCheckout(name));
        }
    }

    /** The links go first: JUnit warns about each link out of a directory it deletes. */
    @AfterEach
    void removeTheLinks() throws IOException {
        if (boot == null) {
            return;
        }
        for (String name : boot.state.sourceRepos()) {
            Files.deleteIfExists(boot.state.repoDir(name));
        }
        boot.log.close();
    }

    /** One test. A failure says which seed, which repository and which file, then what is wrong. */
    private static DynamicTest check(String seed, String repository, String file, Check check) {
        String what = seed + ": " + (repository == null ? "" : PlatformModel.repo(repository) + " ")
                + file;
        return DynamicTest.dynamicTest(what, () -> {
            try {
                check.run();
            } catch (NoSuchFileException e) {
                throw failure(what, "there is no " + e.getFile(), e);
            } catch (Exception e) {
                throw failure(what, String.valueOf(e.getMessage()), e);
            }
            System.out.println("ok      " + what);
        });
    }

    private static AssertionError failure(String what, String why, Exception cause) {
        System.out.println("FAILED  " + what);
        return new AssertionError(what + ": " + why, cause);
    }

    private void declared(String name) {
        String repository = PlatformModel.repo(name);
        if (!boot.state.wrapperDeclares(name)) {
            throw new IllegalStateException("the wrapper declares no submodule " + repository
                    + ", and a bootstrap builds from it: " + SeedPhases.namedBuilds().get(name));
        }
        if (!boot.git.isCheckout(boot.state.wrapperCheckout(name))) {
            throw new IllegalStateException(repository + " is declared and "
                    + boot.state.wrapperCheckout(name) + " holds no checkout");
        }
    }

    /**
     * <b>Every deployable is seeded and waited for under the application it declares</b>
     * (qits-4789). Every one that differs is named, not only the first.
     */
    private void applications() {
        List<String> differing = new ArrayList<>();
        for (String name : boot.estate().deploys()) {
            String declared = boot.estate().application(name);
            if (!declared.equals(PlatformModel.application(name))) {
                differing.add(PlatformModel.repo(name) + " declares " + declared
                        + " and the model says " + PlatformModel.application(name));
            }
        }
        if (!differing.isEmpty()) {
            throw new IllegalStateException(String.join("; ", differing));
        }
    }

    /**
     * <b>A seed service is handed what its own files say it needs</b> (qits-4784, qits-4785): what
     * its {@code deployments.yml} declares and the deployer would inject — the databases by name,
     * the idp client, the binds and the volumes — and the domain, the tier and the sources' Go
     * module prefix when its sources read them. A Go service reads no {@code QUARKUS_*} name, so one in its block belongs to a retired
     * Java service. Every fault is named, not only the first.
     */
    private void stackSettings(String name) throws IOException {
        Map<String, Object> service = stackService(PlatformModel.wireAlias(name,
                boot.config.envName()));
        Map<?, ?> environment = (Map<?, ?>) service.get("environment");
        List<?> mounts = service.get("volumes") instanceof List<?> list ? list : List.of();
        Map<String, Object> declared = yaml(read(name, DeploymentDeclaration.PATH));
        List<String> wrong = new ArrayList<>();

        for (String resource : entries(declared.get("resources"))) {
            String[] parts = resource.split(":");
            if (resource.equals("idp:client")) {
                // The idp's own: it mints its tokens itself, and no client exists before it runs.
                if (!boot.estate().application(name).equals(
                        CheckoutProjectSource.RESOURCE_PROVIDERS.get("idp"))) {
                    require(environment, wrong, "QITS_RESOURCE_IDP_URL",
                            "QITS_RESOURCE_IDP_CLIENT_ID", "QITS_RESOURCE_IDP_CLIENT_SECRET");
                }
                continue;
            }
            // postgresql:<name>[:<database>], with the deployer's derivation as the default.
            String prefix = "QITS_RESOURCE_" + parts[1].toUpperCase(java.util.Locale.ROOT);
            String database = parts.length > 2 ? parts[2]
                    : boot.estate().application(name).replace('-', '_');
            require(environment, wrong, prefix + "_URL", prefix + "_USERNAME",
                    prefix + "_PASSWORD");
            if (!String.valueOf(environment.get(prefix + "_URL")).endsWith("/" + database)) {
                wrong.add(prefix + "_URL does not name the declared database " + database);
            }
            if (!SeedPhases.SEED_DATABASES.contains(database)) {
                wrong.add("seed-postgres creates no database " + database);
            }
        }
        for (String bind : entries(declared.get("binds"))) {
            if (!mounts.contains(bind)) {
                wrong.add("the bind " + bind + " is not mounted");
            }
        }
        for (String volume : entries(declared.get("volumes"))) {
            String path = volume.substring(volume.lastIndexOf(':') + 1);
            if (mounts.stream().noneMatch(mount -> String.valueOf(mount).endsWith(":" + path))) {
                wrong.add("no volume is mounted at " + path + " (" + volume + ")");
            }
        }
        String sources = goSourcesOf(name);
        for (String platformName : List.of("QITS_DOMAIN", "QITS_ENVIRONMENT",
                SourceNames.GO_MODULE_PREFIX_KEY)) {
            if (sources.contains("\"" + platformName + "\"")) {
                require(environment, wrong, platformName);
            }
        }
        environment.keySet().stream().map(String::valueOf)
                .filter(setting -> setting.startsWith("QUARKUS_"))
                .forEach(setting -> wrong.add(setting + " is read by no Go service"));
        if (!wrong.isEmpty()) {
            throw new IllegalStateException("its block in the seed stack is wrong: "
                    + String.join("; ", wrong));
        }
    }

    private static void require(Map<?, ?> environment, List<String> wrong, String... names) {
        for (String name : names) {
            // Its presence: a password or a secret has no value before its phase ran.
            if (!environment.containsKey(name)) {
                wrong.add(name + " is missing");
            }
        }
    }

    /** One service of the stack file this boot would write. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> stackService(String alias) {
        Map<String, Object> services = (Map<String, Object>) yaml(
                ComposeTemplate.compose(seed.tokens())).get("services");
        if (services.get(alias) == null) {
            throw new IllegalStateException("the seed stack has no service " + alias);
        }
        return (Map<String, Object>) services.get(alias);
    }

    private static Map<String, Object> yaml(String text) {
        return new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(
                new org.yaml.snakeyaml.LoaderOptions())).load(text);
    }

    /** A comma-separated value of a {@code deployments.yml}. */
    private static List<String> entries(Object value) {
        return value == null ? List.of() : Stream.of(String.valueOf(value).split(","))
                .map(String::strip).filter(entry -> !entry.isEmpty()).toList();
    }

    /** The Go sources of a repository's own, less its tests. */
    private String goSourcesOf(String name) throws IOException {
        StringBuilder sources = new StringBuilder();
        try (Stream<Path> walk = Files.walk(boot.state.repoDir(name).toRealPath())) {
            for (Path file : walk.filter(path -> path.toString().endsWith(".go")
                    && !path.toString().endsWith("_test.go")).toList()) {
                sources.append(Files.readString(file, StandardCharsets.UTF_8));
            }
        }
        return sources.toString();
    }

    /** The library is a Maven build at every version the phase deploys. */
    private void library(String name) throws IOException {
        read(name, PinnedVersions.ROOT_POM);
        for (String version : boot.pinnedVersions(new Recorder()).extraVersions(name)) {
            fileAt(name, version, PinnedVersions.ROOT_POM);
        }
    }

    /**
     * The release each platform Go module is copied from is in its repository. Every module that is
     * not is named, not only the first.
     */
    private void goSources(List<GoSeed.Module> modules) {
        List<String> missing = new ArrayList<>();
        for (GoSeed.Module module : modules) {
            try {
                seed.goSource(module);
            } catch (IllegalStateException e) {
                missing.add(e.getMessage());
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(String.join("; ", missing));
        }
    }

    /**
     * <b>Every row of {@code deployment-settings} names an application a sibling's
     * {@code deployments.yml} declares</b> (qits-4836): the deployer takes a row for any name, and
     * one nobody deploys as is read by nobody.
     */
    private void settingsApplications() {
        List<String> declared = boot.estate().deploys().stream()
                .map(boot.estate()::application).toList();
        List<String> unknown = DeploymentSettings.of(new DeploymentSettings.Inputs(
                boot.config.envName(), boot.config.requiredDomain(), 9090, true, "production",
                "a@b", "token", "203.0.113.7", List.of("x.example.org"), "pg", "push", "key",
                boot.sourceNames())).stream()
                .filter(setting -> !declared.contains(setting.application()))
                .map(DeploymentSettings.Setting::toString).toList();
        if (!unknown.isEmpty()) {
            throw new IllegalStateException("no deployments.yml declares the application of "
                    + String.join(", ", unknown));
        }
    }

    /**
     * <b>The sources agree on the prefix of their Go modules, and every deployable whose sources
     * read a setting for it is told it</b> (qits-4823): this boot stands on another domain, where a
     * service that is not told looks for modules nobody has.
     */
    private void goModulePrefix() throws IOException {
        List<String> told = boot.sourceNames().settings(boot.config.requiredDomain()).stream()
                .map(setting -> setting.application() + " " + setting.key()).toList();
        List<String> read = new ArrayList<>();
        for (String name : boot.estate().deploys()) {
            String sources = goSourcesOf(name);
            for (String key : List.of(SourceNames.GO_MODULE_PREFIX_KEY,
                    SourceNames.MAINTENANCE_GO_PREFIXES_KEY)) {
                if (sources.contains("\"" + key + "\"")) {
                    read.add(PlatformModel.application(name) + " " + key);
                }
            }
        }
        System.out.println("        " + boot.sourceNames().goModulePrefix() + " -> "
                + String.join(", ", read));
        if (!Set.copyOf(read).equals(Set.copyOf(told))) {
            throw new IllegalStateException("the sources read " + read + " and the boot sets "
                    + told);
        }
    }

    /**
     * <b>Every platform Go module version a hosted repository pins can be packed from a release, and
     * is what its {@code go.sum} holds</b> (qits-4819): the train's releases download them from a
     * store that only this fills. Every one that nobody provides is named, not only the first.
     */
    private void goStore() throws IOException {
        Map<GoSeed.Module, Map<String, GoSeed.Sums>> pins = seed.goPins();
        List<String> missing = new ArrayList<>();
        for (Map.Entry<GoSeed.Module, Map<String, GoSeed.Sums>> pin : pins.entrySet()) {
            try {
                seed.goModule(pin.getKey(), pin.getValue());
            } catch (IllegalStateException e) {
                missing.add(e.getMessage());
            }
        }
        System.out.println("        " + (pins.size() - missing.size()) + " of " + pins.size()
                + " platform Go module versions are what go.sum holds");
        if (pins.isEmpty()) {
            throw new IllegalStateException("no go.mod pins a platform module, so none was read");
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(String.join("; ", missing));
        }
    }

    /** The release each of those modules is packed from has its tag where a bare machine clones. */
    private void publicTags() {
        List<PublicTags.Wanted> wanted = new ArrayList<>();
        seed.goPins().forEach((module, consumers) -> {
            SeedPhases.GoSource source = seed.goSource(module);
            wanted.add(new PublicTags.Wanted(PlatformModel.repo(source.repository()),
                    source.ref().replaceFirst("^refs/tags/", ""), module.path() + " "
                    + module.version() + ", pinned by " + String.join(", ", consumers.keySet())));
        });
        List<String> missing = PublicTags.missing(wanted,
                repository -> PublicTags.lsRemote(BootstrapConfig.ORG_URL + "/" + repository));
        System.out.println("        " + wanted.size() + " module versions, " + missing.size()
                + " without a public tag");
        if (!missing.isEmpty()) {
            throw new IllegalStateException(String.join("; ", missing));
        }
    }

    /**
     * <b>Every platform image version a repository of the train pins is one this boot puts into the
     * new store</b> (qits-4828): its release builds from it there. Every other one is named with the
     * files that pin it.
     */
    private void trainImages() throws IOException {
        Map<PipelinePhases.StoreImage, List<String>> pins = seed.trainImagePins();
        pins.forEach((image, files) -> System.out.println("        " + image.repository() + ":"
                + image.tag() + " <- " + String.join(", ", files)));
        if (pins.isEmpty()) {
            throw new IllegalStateException("no Dockerfile pins a platform image, so none was read");
        }
        List<String> missing = seed.unprovidedImages();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("no phase puts these into the new store: "
                    + String.join("; ", missing));
        }
        // And the two publishing phases really push what the check above counts on.
        List<PipelinePhases.StoreImage> pushed = new ArrayList<>(PipelinePhases.storeImages(
                SeedPhases.systemRunner(boot), seed.workspaceStoreImages()));
        PlatformModel.SEED_DEPLOYED.forEach(name -> pushed.add(PipelinePhases.seedStoreImage(name,
                PlatformModel.newestRelease(boot.git.tagsNewestFirst(boot.state.repoDir(name),
                        "main")))));
        pins.forEach((image, files) -> {
            if (!pushed.contains(image)) {
                missing.add(image.repository() + ":" + image.tag() + " (pinned by "
                        + String.join(", ", files) + ")");
            }
        });
        if (!missing.isEmpty()) {
            throw new IllegalStateException("no phase pushes these into the new store: "
                    + String.join("; ", missing));
        }
    }

    /** qits-release's Dockerfile and Go modules at each release {@code seed-image-release-pinned} builds. */
    private void pinnedReleases() throws IOException {
        for (String version : seed.pinnedReleases()) {
            Path tree = Files.createDirectories(temp.resolve("release@" + version));
            for (String path : List.of("go.mod",
                    PlatformModel.dockerfilePath(PlatformModel.RELEASE))) {
                Files.createDirectories(tree.resolve(path).getParent());
                Files.writeString(tree.resolve(path), fileAt(PlatformModel.RELEASE, version, path));
            }
            SeedPhases.seedImageDockerfile(PlatformModel.RELEASE, tree);
            goSources(SeedPhases.goSeedModules(tree));
        }
    }

    /**
     * <b>Every golden master and pact a Maven build of the train pins is one the boot packs</b>
     * (qits-4841): the build finds it in the new store alone, and nothing else puts the version it
     * pins there. Every other one is named, not only the first.
     */
    private void mavenContracts() throws IOException {
        Map<String, Set<String>> packed = MavenPins.contractPins(
                seed.contractPoms(new Recorder()), seed.seedReactors());
        List<String> missing = new ArrayList<>();
        for (String name : Stream.concat(boot.estate().order().replays().stream(),
                boot.estate().deploys().stream()).toList()) {
            String pom = boot.git.fileAt(boot.state.repoDir(name), "main", PinnedVersions.ROOT_POM);
            if (pom == null) {
                continue;
            }
            MavenPins.contractPins(List.of(pom), List.of()).forEach((contract, versions) ->
                    versions.stream()
                            .filter(version -> !packed.getOrDefault(contract, Set.of())
                                    .contains(version))
                            .forEach(version -> missing.add(contract + " " + version
                                    + " (pinned by " + PlatformModel.repo(name) + ")")));
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("no phase puts these into the new store: "
                    + String.join("; ", missing));
        }
    }

    /** What a runner's image is built from, at one release: the Java runner's or the Go one's. */
    private void runnerImage(SeedPhases.SystemRunner runner) throws IOException {
        String dockerfile = fileAt(runner.repository(), runner.version(),
                PlatformModel.dockerfilePath(runner.repository()));
        if (runner.go()) {
            List<GoSeed.Module> modules = GoSeed.modules(
                    fileAt(runner.repository(), runner.version(), "go.mod"));
            SeedPhases.goSystemRunnerDockerfile(dockerfile, runner, modules);
            goSources(modules);
        } else {
            seed.runnerVersions();
            SeedPhases.runnerImageStage(dockerfile, "qits-system-runner");
        }
    }

    /**
     * The golden masters qits-runner-javalib pins are packed whichever runner is pinned (qits-4812):
     * its release in the train reads them from the store.
     */
    private void runnerLibraryPins() throws IOException {
        List<String> versions = seed.runnerVersions();
        List<String> poms = seed.contractPoms(new Recorder());
        if (versions.isEmpty() ? !poms.contains(read("runner", PinnedVersions.ROOT_POM))
                : !poms.contains(fileAt("runner", versions.getFirst(), PinnedVersions.ROOT_POM))) {
            throw new IllegalStateException("seed-golden-masters does not read its pins");
        }
    }

    /**
     * The Go runner's newest release, whatever qits-system pins (qits-4812): a change there that
     * this boot cannot build is found before the pin moves to it.
     */
    private void newestGoRunnerImage() throws IOException {
        String name = SeedPhases.SYSTEM_RUNNERS.get(SeedPhases.GO_SYSTEM_RUNNER_IMAGE);
        runnerImage(new SeedPhases.SystemRunner(SeedPhases.GO_SYSTEM_RUNNER_IMAGE, name,
                PlatformModel.newestRelease(boot.git.tagsNewestFirst(boot.state.repoDir(name),
                        "main"))));
    }

    /**
     * The node mirror at the release qits-system pins (qits-4827): a Dockerfile the seed build can
     * rewrite, on the toolchain the volume gets, with the platform jars its pom pins.
     */
    private void mirrorNode() throws IOException {
        List<String> versions = seed.mirrorNodeVersions();
        if (versions.isEmpty()) {
            throw new IllegalStateException("qits-system pins no node mirror, so none was read");
        }
        for (String version : versions) {
            String origin = PlatformModel.repo(SeedPhases.MIRROR_NODE_DAEMON) + "@" + version;
            String committed = fileAt(SeedPhases.MIRROR_NODE_DAEMON, version, "docker/Dockerfile");
            SeedPhases.qitsCliDockerfile(committed, origin, List.of());
            List<String> seeded = MuslToolchain.read(read(SeedPhases.TOOLCHAIN_REPO,
                            SeedPhases.MUSL_BUILDER_DOCKERFILE), SeedPhases.MUSL_BUILDER_ORIGIN)
                    .stream().map(MuslToolchain.Tarball::storePath).toList();
            for (MuslToolchain.Tarball tarball : MuslToolchain.references(committed, origin)) {
                if (!seeded.contains(tarball.storePath())) {
                    throw new IllegalStateException(origin + " reads " + tarball.storePath()
                            + ", which seed-toolchain does not seed");
                }
            }
            String pom = fileAt(SeedPhases.MIRROR_NODE_DAEMON, version, PinnedVersions.ROOT_POM);
            if (!seed.contractPoms(new Recorder()).contains(pom)) {
                throw new IllegalStateException("seed-golden-masters does not read " + origin
                        + "'s pins");
            }
            // maven-seed builds what the mains pin: a release may pin a library none of them does.
            Matcher library = Pattern.compile("<qits[.]pact-consumer[.]version>([^<]+)<")
                    .matcher(pom);
            if (library.find() && !library.group(1).equals(PlatformModel.newestRelease(
                    boot.git.tagsNewestFirst(boot.state.repoDir("integrations-quarkus"), "main")))
                    && !boot.pinnedVersions(new Recorder()).extraVersions("integrations-quarkus")
                            .contains(library.group(1))) {
                throw new IllegalStateException(origin + " pins qits-pact-consumer "
                        + library.group(1) + ", which maven-seed does not build");
            }
        }
    }

    private void qitsCli() throws IOException {
        SeedPhases.WorkspaceImages closure = seed.workspaceImages();
        for (String version : closure.cli()) {
            String origin = PlatformModel.repo("platform-access-monorepo") + "@" + version
                    + "/docker/Dockerfile";
            String committed = fileAt("platform-access-monorepo", version, "docker/Dockerfile");
            List<GoSeed.Module> modules = cliModules(version);
            if (closure.cliImages().contains(version)) {
                SeedPhases.qitsGoCliDockerfile(committed, origin, modules);
            } else {
                SeedPhases.qitsCliDockerfile(committed, origin, modules);
            }
        }
    }

    private void qitsCliModules() throws IOException {
        for (String version : seed.workspaceImages().cli()) {
            goSources(cliModules(version));
        }
    }

    /** The CLI's platform Go modules at a release. A Java CLI may have no {@code go.mod}. */
    private List<GoSeed.Module> cliModules(String version) {
        String goMod = boot.git.fileAt(boot.state.repoDir("platform-access-monorepo"), version,
                "go.mod");
        return goMod == null ? List.of() : GoSeed.modules(goMod);
    }

    private void browserBases() throws IOException {
        for (String version : seed.workspaceImages().browserBases()) {
            SeedPhases.browserBaseDockerfile(
                    fileAt("oci", version, SeedPhases.BROWSER_BASE_DOCKERFILE),
                    PlatformModel.repo("oci") + "@" + version);
        }
    }

    private void workspaceBases() throws IOException {
        for (Map.Entry<String, String> base : seed.workspaceImages().bases().entrySet()) {
            String origin = PlatformModel.repo("oci-workspace") + "@" + base.getKey()
                    + "/Dockerfile";
            String committed = fileAt("oci-workspace", base.getKey(), "Dockerfile");
            SeedPhases.CliPin cli = SeedPhases.cliPin(committed, boot.git.fileAt(
                    boot.state.repoDir("oci-workspace"), base.getKey(), PinnedVersions.ROOT_POM),
                    origin);
            SeedPhases.workspaceBaseDockerfile(committed, origin,
                    SeedPhases.image(SeedPhases.BROWSER_BASE_IMAGE, base.getValue()), cli);
        }
    }

    private void workspaces() throws IOException {
        for (Map.Entry<String, String> workspace : seed.workspaceImages().workspaces().entrySet()) {
            String version = workspace.getKey();
            List<GoSeed.Module> modules = GoSeed.modules(
                    fileAt(PlatformModel.WORKSPACE_DAEMON, version, "go.mod"));
            SeedPhases.workspaceDockerfile(fileAt(PlatformModel.WORKSPACE_DAEMON, version,
                    SeedPhases.WORKSPACE_DOCKERFILE), PlatformModel.repo(
                            PlatformModel.WORKSPACE_DAEMON) + "@" + version, modules,
                    SeedPhases.image(SeedPhases.WORKSPACE_BASE_IMAGE, workspace.getValue()));
        }
    }

    private void workspaceModules() throws IOException {
        for (String version : seed.workspaceImages().workspaces().keySet()) {
            goSources(GoSeed.modules(fileAt(PlatformModel.WORKSPACE_DAEMON, version, "go.mod")));
        }
    }

    /**
     * <b>Every {@code @qits} npm version a lock of the train pins can be built from a release</b>
     * (qits-4824): the train's releases install them from a store that only this fills. Every one
     * that nobody provides is named, and so is a lock that cannot be read.
     */
    private void npmStore() {
        List<String> lost = new ArrayList<>();
        Map<NpmSeed.Pkg, Map<String, String>> pins = seed.npmPins(lost);
        seed.npmSources(pins, lost);
        pins.forEach((pkg, locks) -> System.out.println("        " + pkg.id() + " <- "
                + String.join(", ", locks.keySet())));
        if (!lost.isEmpty()) {
            throw new IllegalStateException(String.join("; ", lost));
        }
        if (pins.isEmpty()) {
            throw new IllegalStateException("no package-lock.json pins a @qits package, so none was"
                    + " read");
        }
    }

    /**
     * <b>And built the seed's way they are the bytes the locks name</b>: the script of the package
     * container, run here with its directories moved. It needs node, npm and pnpm, and an npm
     * registry: {@code npm_config_registry} where that is set, else npmjs.
     */
    private void npmTarballs() throws Exception {
        List<String> lost = new ArrayList<>();
        Map<NpmSeed.Pkg, Map<String, String>> pins = seed.npmPins(lost);
        Map<NpmSeed.Pkg, SeedPhases.NpmSource> sources = seed.npmSources(pins, lost);
        Map<NpmSeed.Pkg, Set<NpmSeed.Pkg>> needs = new LinkedHashMap<>();
        sources.forEach((pkg, source) -> needs.put(pkg, source.needs()));

        Path home = Files.createDirectories(temp.resolve("npm"));
        Path tmp = Files.createDirectories(home.resolve("t"));
        Path volume = Files.createDirectories(home.resolve("v"));
        for (SeedPhases.NpmSource source : sources.values()) {
            Boot.must(boot.git.archive(boot.state.repoDir(source.producer()), source.ref(),
                    source.directory(), tmp.resolve(Path.of(NpmSeed.archive(source.pkg()))
                            .getFileName()), null), "archiving " + source.pkg().id());
        }
        String script = NpmSeed.packagesScript(NpmSeed.buildOrder(needs).stream()
                        .map(pkg -> sources.get(pkg).build()).toList())
                .replace("/tmp/", tmp + "/").replace("/build", home + "/b")
                .replace(NpmSeed.MOUNT + "/", volume + "/")
                .replace(NpmSeed.UPSTREAM_REGISTRY, System.getenv().getOrDefault(
                        "npm_config_registry", NpmSeed.UPSTREAM_REGISTRY));
        ProcessBuilder builder = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true)
                .redirectOutput(home.resolve("log").toFile());
        // A pnpm the script installs stays in here, and pnpm clones no file: ZFS answers a clone
        // of a file just written with EAGAIN (qits-618).
        builder.environment().put("npm_config_prefix", home.toString());
        builder.environment().put("npm_config_package_import_method", "hardlink");
        builder.environment().merge("PATH", home + "/bin:", (path, bin) -> bin + path);
        // Three attempts, as for the clones: a registry can drop a connection too often once.
        for (int attempt = 1; ; attempt++) {
            Process run = builder.start();
            if (run.waitFor(4, TimeUnit.MINUTES) && run.exitValue() == 0) {
                break;
            }
            run.descendants().forEach(ProcessHandle::destroyForcibly);
            run.destroyForcibly().waitFor();
            List<String> log = Files.readAllLines(home.resolve("log"));
            String why = "the build failed or took four minutes (attempt " + attempt + " of 3):\n"
                    + String.join("\n", log.subList(Math.max(0, log.size() - 30), log.size()));
            if (attempt == 3) {
                throw new IllegalStateException(why);
            }
            System.out.println(why);
        }
        for (NpmSeed.Pkg pkg : sources.keySet()) {
            if (!pins.containsKey(pkg)) {
                continue;
            }
            try {
                SeedPhases.npmDocument(pkg, Files.readAllBytes(volume.resolve(pkg.file())),
                        pins.get(pkg));
                System.out.println("        " + pkg.id() + " is what its locks name");
            } catch (IllegalStateException e) {
                lost.add(e.getMessage());
            }
        }
        if (!lost.isEmpty()) {
            throw new IllegalStateException(String.join("; ", lost));
        }
    }

    /** A file of the checkout as it stands, which is what the phases read. */
    private String read(String name, String path) throws IOException {
        return Files.readString(boot.state.repoDir(name).resolve(path), StandardCharsets.UTF_8);
    }

    /** A file at a release tag, where the phase stops without one. */
    private String fileAt(String name, String version, String path) {
        String text = boot.git.fileAt(boot.state.repoDir(name), version, path);
        if (text == null) {
            throw new IllegalStateException(PlatformModel.repo(name) + " has no " + path
                    + " at the tag " + version);
        }
        return text;
    }
}

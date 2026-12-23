package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.platform.GitModules;
import eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration;
import eu.wohlben.qits.cli.bootstrap.platform.GoSeed;
import eu.wohlben.qits.cli.bootstrap.platform.MuslToolchain;
import eu.wohlben.qits.cli.bootstrap.platform.PinnedVersions;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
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
import java.util.List;
import java.util.Map;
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

    /**
     * <b>What the model names and the wrapper no longer declares, each with the ticket that ports
     * it.</b> Reported as skipped. A gap that is gone fails, so its entry is removed with it. Nothing
     * else belongs here: another failure is a bootstrap that does not work.
     *
     * @param name  the model name, which is in {@link PlatformModel#CORE}
     * @param seeds the seeds that cannot be checked for as long as it is missing
     */
    private record Gap(String name, String ticket, String seeds) {
    }

    private static final List<Gap> GAPS = List.of(
            // The runner's version comes from this repository's pom, and with it the runner library
            // and the protocol jar. The contract jars are read off the poms of both Java services, and
            // a Go module of their golden masters is packed from a release of theirs.
            new Gap("system", "qits-4784", "seed-image-system, system-runner-image (its version), "
                    + "seed-qits-system-runner-protocol, seed-qits-runner, seed-golden-masters, "
                    + "seed-pacts, seed-workspace (its pin), its golden masters in a go.mod"),
            // The one seed service with a client, so the @qits packages are read off its lock.
            new Gap("idp", "qits-4785", "seed-image-idp, seed-npm-packages, seed-golden-masters, "
                    + "seed-pacts, its golden masters in a go.mod"));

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
        for (Gap gap : GAPS) {
            cases.add(DynamicTest.dynamicTest("gap " + gap.ticket() + ": "
                    + PlatformModel.repo(gap.name()), () -> gap(gap)));
        }
        for (String name : SeedPhases.namedBuilds().keySet()) {
            if (!isGap(name)) {
                cases.add(check("sources", name, GitModules.FILE, () -> declared(name)));
            }
        }
        cases.add(check("sources", null, "the declarations of every repository",
                () -> boot.estate()));
        cases.add(check("applications", null, "the deployments.yml of every deployable",
                this::applications));
        for (String library : SeedPhases.SEED_LIBRARIES) {
            cases.add(check("maven-seed", library, PinnedVersions.ROOT_POM, () -> library(library)));
        }
        for (String image : PlatformModel.CORE) {
            if (!isGap(image)) {
                cases.add(check("seed-image-" + image, image, PlatformModel.dockerfilePath(image),
                        () -> SeedPhases.seedImageDockerfile(image, boot.state.repoDir(image))));
                if (PlatformModel.goSeedImage(image)) {
                    cases.add(check("seed-image-" + image, image, "go.mod", () -> goSources(
                            SeedPhases.goSeedModules(boot.state.repoDir(image)))));
                }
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
        cases.add(check("seed-toolchain", SeedPhases.TOOLCHAIN_REPO,
                SeedPhases.MUSL_BUILDER_DOCKERFILE, () -> SeedPhases.toolchainScript(
                        MuslToolchain.read(read(SeedPhases.TOOLCHAIN_REPO,
                                SeedPhases.MUSL_BUILDER_DOCKERFILE),
                                SeedPhases.MUSL_BUILDER_ORIGIN))));
        cases.add(check("musl-builder", SeedPhases.TOOLCHAIN_REPO,
                SeedPhases.MUSL_BUILDER_DOCKERFILE, () -> SeedPhases.muslBuilderDockerfile(
                        read(SeedPhases.TOOLCHAIN_REPO, SeedPhases.MUSL_BUILDER_DOCKERFILE))));
        cases.add(check("system-runner-image", "system-runner-daemon",
                PlatformModel.dockerfilePath("system-runner-daemon"), this::runnerImage));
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

    private static boolean isGap(String name) {
        return GAPS.stream().anyMatch(gap -> gap.name().equals(name));
    }

    private void gap(Gap gap) {
        String repository = PlatformModel.repo(gap.name());
        if (!PlatformModel.CORE.contains(gap.name()) || boot.state.wrapperDeclares(gap.name())) {
            throw new AssertionError("the gap " + gap.ticket() + " is closed: the model no longer "
                    + "names " + repository + ", or the wrapper declares it again. Remove it from "
                    + "SeedSiblingsTest.GAPS, so that its seeds are checked");
        }
        String why = gap.ticket() + ": the model names " + repository + " and the wrapper does not "
                + "declare it. Not checked: " + gap.seeds();
        System.out.println("skipped " + why);
        Assumptions.abort(why);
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

    /** The library is a Maven build at every version the phase deploys. */
    private void library(String name) throws IOException {
        read(name, PinnedVersions.ROOT_POM);
        for (String version : boot.pinnedVersions(new Recorder()).extraVersions(name)) {
            fileAt(name, version, PinnedVersions.ROOT_POM);
        }
    }

    /**
     * The release each platform Go module is copied from is in its repository. Every module that is
     * not is named, not only the first. The golden masters of a {@link #GAPS gap} are part of it.
     */
    private void goSources(List<GoSeed.Module> modules) {
        List<String> missing = new ArrayList<>();
        for (GoSeed.Module module : modules) {
            String provider = GoSeed.goldenMastersProvider(module);
            if (provider != null && isGap(provider)) {
                continue;
            }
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
     * The runner's image stage, at its newest release: the version a boot builds is qits-system's
     * pin, which is a gap ({@link #GAPS}).
     */
    private void runnerImage() {
        String version = PlatformModel.newestRelease(boot.git.tagsNewestFirst(
                boot.state.repoDir("system-runner-daemon"), "HEAD"));
        SeedPhases.runnerImageStage(fileAt("system-runner-daemon", version,
                PlatformModel.dockerfilePath("system-runner-daemon")), "qits-system-runner");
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

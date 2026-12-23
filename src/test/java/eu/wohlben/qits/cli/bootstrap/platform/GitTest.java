package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The git commands whose flags a boot depends on. What is asserted is the command line, the same
 * way the launcher's {@code docker run} argv is: a flag dropped here is a rerun that dies at exit
 * 128 in the middle of a seed image build.
 */
class GitTest {

    /**
     * <b>{@code --checkout --force}, and both are load-bearing.</b> Every service repository
     * declares {@code update = merge} for its frontend submodule, so without {@code --checkout} a
     * rerun whose checkout moved to another release tag asks git to merge two shallow, unrelated
     * histories and gets {@code refusing to merge unrelated histories}; without {@code --force} the
     * previous shallow tree standing at another commit blocks the checkout that replaces it.
     */
    @Test
    void theSubmoduleRefreshStandsTheNestedTreeAtTheGitlinkWhateverWasThere() {
        assertThat(Git.submodulesShallowCommand(Path.of("/src/qits-githost-service")))
                .containsExactly("git", "-C", "/src/qits-githost-service", "submodule", "update",
                        "--init", "--checkout", "--force", "--depth", "1");
    }

    /**
     * {@code --depth 1} stays: a gitlink that is no longer its frontend's branch tip is fetched by
     * sha, which GitHub answers for any reachable commit — measured against a release four days
     * old, so there is no full-fetch fallback to add.
     */
    @Test
    void theRefreshStaysShallow() {
        assertThat(Git.submodulesShallowCommand(Path.of("/src/x")))
                .containsSequence("--depth", "1");
    }

    /**
     * <b>A tree cloned out of the wrapper points its entries back at the org</b>, every {@code -c}
     * before the subcommand.
     */
    @Test
    void urlOverridesComeBeforeTheSubcommand() {
        assertThat(Git.submodulesShallowCommand(Path.of("/src/qits-ci-service"),
                Map.of("qits-ci-frontend",
                        "https://github.com/QuicklyIterateTheSoftware/qits-ci-frontend.git")))
                .containsExactly("git", "-C", "/src/qits-ci-service",
                        "-c", "submodule.qits-ci-frontend.url="
                                + "https://github.com/QuicklyIterateTheSoftware/qits-ci-frontend.git",
                        "submodule", "update", "--init", "--checkout", "--force", "--depth", "1");
        assertThat(Git.submodulesShallowCommand(Path.of("/src/x"), Map.of()))
                .isEqualTo(Git.submodulesShallowCommand(Path.of("/src/x")));
    }

    /**
     * <b>And it works against real git</b>: a relative {@code ../fe.git} in a tree cloned from a
     * local path names a directory that does not exist, and fails; overridden with a remote url —
     * {@code file://} here, standing in for the org — the nested tree is checked out at its gitlink.
     */
    @Test
    void aRelativeUrlInALocalCloneIsPointedBackAtTheRemote(@TempDir Path temp) throws Exception {
        Path fe = temp.resolve("fe");
        git(temp, "init", "-q", "-b", "main", fe.toString());
        Files.writeString(fe.resolve("index.html"), "fe");
        git(fe, "add", "index.html");
        git(fe, "commit", "-qm", "fe");
        Path service = temp.resolve("service");
        git(temp, "init", "-q", "-b", "main", service.toString());
        git(service, "submodule", "add", "-q", fe.toUri().toString(), "webui");
        git(service, "config", "-f", ".gitmodules", "submodule.webui.url", "../fe.git");
        git(service, "add", ".");
        git(service, "commit", "-qm", "service");
        Path clone = temp.resolve("src");
        git(temp, "clone", "-q", service.toString(), clone.toString());

        assertThat(run(Git.submodulesShallowCommand(clone)).exitCode).isNotZero();
        Result fixed = run(Git.submodulesShallowCommand(clone,
                Map.of("webui", fe.toUri().toString())));

        assertThat(fixed.exitCode).as(fixed.out).isZero();
        assertThat(clone.resolve("webui/index.html")).hasContent("fe");
    }

    /**
     * <b>The bootstrap branch's commit</b> (qits-4061): one commit on main that adds BOOTSTRAP.md
     * and nothing else, written without touching the working tree or the index, and the same
     * commit on every run.
     */
    @Test
    void theBootstrapCommitAddsOneFileOnMainAndIsTheSameEveryRun(@TempDir Path temp)
            throws Exception {
        Path repo = temp.resolve("repo");
        git(temp, "init", "-q", "-b", "main", repo.toString());
        Files.createDirectories(repo.resolve(".config/qits"));
        Files.writeString(repo.resolve(".config/qits/release.yml"), "release: {}\n");
        Files.writeString(repo.resolve("pom.xml"), "<project/>\n");
        git(repo, "add", ".");
        git(repo, "commit", "-qm", "main");
        String main = run(List.of("git", "-C", repo.toString(), "rev-parse", "HEAD")).out.strip();
        Git git = new Git(new eu.wohlben.qits.cli.bootstrap.proc.ProcessRunner(
                new eu.wohlben.qits.cli.bootstrap.proc.RunLog(temp.resolve("run.log"))));

        String commit = git.commitAddingFile(repo, main, "BOOTSTRAP.md", "released\n", "boot\n");

        assertThat(commit).matches("[0-9a-f]{40}");
        assertThat(git.commitAddingFile(repo, main, "BOOTSTRAP.md", "released\n", "boot\n"))
                .isEqualTo(commit);
        assertThat(run(List.of("git", "-C", repo.toString(), "rev-parse", commit + "^")).out
                .strip()).isEqualTo(main);
        assertThat(run(List.of("git", "-C", repo.toString(), "diff-tree", "--no-commit-id",
                "--name-status", "-r", main, commit)).out.strip()).isEqualTo("A\tBOOTSTRAP.md");
        assertThat(run(List.of("git", "-C", repo.toString(), "show", commit + ":BOOTSTRAP.md"))
                .out).isEqualTo("released\n");
        // The checkout is as it was: main checked out, nothing staged, no new file.
        assertThat(run(List.of("git", "-C", repo.toString(), "status", "--porcelain")).out)
                .isEmpty();
        assertThat(repo.resolve("BOOTSTRAP.md")).doesNotExist();
    }

    /**
     * <b>A clone that was killed is no checkout</b> (qits-4838): it stands beside its place, and the
     * next try begins without it.
     */
    @Test
    void aKilledCloneIsNotTakenForACheckout(@TempDir Path temp) throws Exception {
        Path target = temp.resolve("qits-dns-service");
        boolean[] killed = {true};
        Git git = new Git(new eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner(command -> {
            try {
                // What git leaves behind when it is killed, and what it makes when it is not.
                Path into = Path.of(command.getLast());
                assertThat(into).doesNotExist();
                Files.createDirectories(into.resolve(".git/objects"));
                Files.writeString(into.resolve(killed[0] ? "half" : "whole"), "");
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return new eu.wohlben.qits.cli.bootstrap.proc.ProcessResult(killed[0] ? -1 : 0,
                    List.of(), List.of(), killed[0], false);
        }));

        assertThat(git.clone("https://git.example.test/x.git", target, null).ok()).isFalse();
        assertThat(git.isCheckout(target)).isFalse();

        killed[0] = false;
        assertThat(git.clone("https://git.example.test/x.git", target, null).ok()).isTrue();
        assertThat(git.isCheckout(target)).isTrue();
        assertThat(target.resolve("whole")).exists();
        assertThat(target.resolve("half")).doesNotExist();
        assertThat(temp).isDirectoryNotContaining(p -> p.toString().endsWith(".cloning"));
    }

    /** Real git, into an empty directory: git's own words for a missing repository are a refusal. */
    @Test
    void aCloneIsMovedIntoPlaceAndAMissingRepositoryIsRefused(@TempDir Path temp) throws Exception {
        Path origin = temp.resolve("origin");
        git(temp, "init", "-q", "-b", "main", origin.toString());
        Files.writeString(origin.resolve("a"), "a");
        git(origin, "add", ".");
        git(origin, "commit", "-qm", "a");
        Path target = Files.createDirectory(temp.resolve("target"));
        Git git = new Git(new eu.wohlben.qits.cli.bootstrap.proc.ProcessRunner(
                new eu.wohlben.qits.cli.bootstrap.proc.RunLog(temp.resolve("run.log"))));

        assertThat(git.clone(origin.toString(), target, null).ok()).isTrue();
        assertThat(target.resolve("a")).hasContent("a");
        assertThat(run(List.of("git", "-C", target.toString(), "status", "--porcelain")).out)
                .isEmpty();

        var missing = git.clone(temp.resolve("none").toString(), temp.resolve("t2"), null);
        assertThat(missing.ok()).isFalse();
        assertThat(Git.refused(missing)).isTrue();
    }

    private record Result(int exitCode, String out) {}

    /**
     * No global or system config, so neither the developer's nor CI's settings decide the test —
     * and {@code file://} allowed here alone, since git refuses it for submodules by default.
     */
    private static Result run(List<String> command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
        builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
        builder.environment().put("GIT_CONFIG_COUNT", "1");
        builder.environment().put("GIT_CONFIG_KEY_0", "protocol.file.allow");
        builder.environment().put("GIT_CONFIG_VALUE_0", "always");
        builder.environment().put("GIT_AUTHOR_NAME", "t");
        builder.environment().put("GIT_AUTHOR_EMAIL", "t@t");
        builder.environment().put("GIT_COMMITTER_NAME", "t");
        builder.environment().put("GIT_COMMITTER_EMAIL", "t@t");
        Process process = builder.start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(process.waitFor(), out);
    }

    private static void git(Path in, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", in.toString()));
        command.addAll(List.of(args));
        Result result = run(command);
        assertThat(result.exitCode).as(result.out).isZero();
    }

    /**
     * <b>A release whose tag is gone is found by its release commit</b> — the subject the release
     * wrote, at its START: a bump that quotes a release in passing is not that release.
     */
    @Test
    void aReleaseCommitIsTheOneWhoseSubjectStartsWithIt() {
        assertThat(Git.releaseCommitIn(List.of(
                "0123abcd bump(qits-1): 1 dependencies after release(2026.1028.12758): x",
                "6dbeb40a release(2026.1028.12758): qits-1690: a rolled-back deployment",
                "9999aaaa release(2026.1028.12758): a second one is never read"),
                "2026.1028.12758")).isEqualTo("6dbeb40a");
        assertThat(Git.releaseCommitIn(List.of("6dbeb40a release(2026.1028.1275): near miss"),
                "2026.1028.12758")).isNull();
        // Fixed strings, every ref: the parentheses are no regex group, and a commit off main is
        // still the release's.
        assertThat(Git.releaseCommitSearch("2026.1028.12758")).containsExactly("log", "--all",
                "--format=%H %s", "--fixed-strings", "--grep=release(2026.1028.12758):");
    }

    /** One directory of one ref, as a tar file, and no checkout: {@code git archive -o}. */
    @Test
    void anArchiveIsOneDirectoryAtOneRef() {
        assertThat(Git.archiveCommand(Path.of("/src/qits-ci-frontend"), "2026.1021.191659",
                "pacts", Path.of("/src/.exports/x.tar")))
                .containsExactly("git", "-C", "/src/qits-ci-frontend", "archive", "--format=tar",
                        "-o", "/src/.exports/x.tar", "2026.1021.191659", "--", "pacts");
    }
}

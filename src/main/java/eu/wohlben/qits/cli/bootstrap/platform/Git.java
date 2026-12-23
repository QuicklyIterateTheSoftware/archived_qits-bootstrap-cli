package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessRunner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** The host's git. Same binary the user runs, same checkouts, same credentials. */
public class Git {

    private final ProcessRunner runner;

    public Git(ProcessRunner runner) {
        this.runner = runner;
    }

    public boolean isCheckout(Path dir) {
        return Files.exists(dir.resolve(".git"));
    }

    /**
     * <b>Cloned beside {@code to} and moved there once git is done</b> (qits-4838): git removes a
     * failed clone itself, but one that was killed leaves its {@code .git}, and {@link #isCheckout}
     * takes that for a checkout. No terminal prompt: a repository that wants a login is a refusal,
     * and never a question nobody sees.
     */
    public ProcessResult clone(String from, Path to, Consumer<String> out) {
        Path into = to.resolveSibling(to.getFileName() + ".cloning");
        try {
            deleteTree(into);
            try {
                Files.deleteIfExists(to);
            } catch (IOException e) {
                // A mount point, or a directory that is not empty — which git then refuses.
                into = to;
            }
            ProcessResult result = runner.run(Cmd.of("git", "clone", "--branch", "main",
                    "--single-branch", from, into.toString()).env("GIT_TERMINAL_PROMPT", "0")
                    .timeout(Duration.ofMinutes(30)), out);
            if (result.ok() && !into.equals(to)) {
                Files.move(into, to);
            }
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot put the clone of " + from + " at " + to, e);
        }
    }

    /** What git says when trying again changes nothing: no such repository or branch, no access. */
    private static final Pattern REFUSED = Pattern.compile("not found|does not exist"
            + "|does not appear to be a git repository|could not read Username"
            + "|could not read Password|Authentication failed|Permission denied|access denied"
            + "|Host key verification failed|returned error: 40[134]", Pattern.CASE_INSENSITIVE);

    /** The same for what is wrong on this side: no room, or a history that moved. */
    private static final Pattern LOCAL = Pattern.compile("No space left|already exists|fast-forward"
            + "|would be overwritten|not a git repository|unmerged", Pattern.CASE_INSENSITIVE);

    /** Whether the remote refused a clone or a pull, rather than the network losing it. */
    public static boolean refused(ProcessResult result) {
        return REFUSED.matcher(result.tailText(20)).find();
    }

    /** Whether a failed clone or pull may work on the next try. */
    public static boolean worthRetrying(ProcessResult result) {
        return !refused(result) && !LOCAL.matcher(result.tailText(20)).find();
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> files;
        try (var walk = Files.walk(root)) {
            files = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path file : files) {
            Files.delete(file);
        }
    }

    /**
     * {@code --tags} is load-bearing, not a nicety. The release replay reads the version to replay
     * off the newest tag reachable from main, and a plain pull moves the BRANCH without the tags —
     * measured: a refresh that carried the release commit but not its tag made the replay
     * faithfully re-release the previous version, republishing an old image and driving a
     * consumer's pin backwards through the follow-bumps.
     */
    public ProcessResult pullFastForward(Path repo, Consumer<String> out) {
        return in(repo, out, "pull", "--ff-only", "--tags");
    }

    /**
     * Is this checkout standing on no branch? A restoring boot leaves every source tree detached at
     * its release tag, and {@code git pull} on a detached HEAD fails — so the refresh asks this
     * before it pulls, rather than reading the failure as an untrustworthy source and stopping the
     * boot.
     */
    public boolean isDetached(Path repo) {
        return !in(repo, null, "symbolic-ref", "-q", "HEAD").ok();
    }

    /**
     * Put the checkout back on a branch. {@code -f} because this tree is the bootstrap's own — seed
     * builds copy the client they build into it and the pipeline overlay commits to it — so a
     * modified file here is this program's leftover and never a person's work.
     */
    public ProcessResult checkoutBranch(Path repo, String branch, Consumer<String> out) {
        return in(repo, out, "checkout", "-f", branch);
    }

    /**
     * Stand the checkout at one commit, on no branch. THE BOOT'S IDENTITY is applied with this: the
     * seed images, the seed publishes and the deployed successors are all built from the tree it
     * leaves, so a repository's release tag becomes the one version this boot means by it.
     */
    public ProcessResult checkoutDetached(Path repo, String ref, Consumer<String> out) {
        return in(repo, out, "checkout", "-f", "--detach", ref);
    }

    /**
     * <b>Stand every nested checkout exactly at its gitlink, whatever {@code .gitmodules} asks for
     * and whatever was there before.</b> Every service repository declares {@code update = merge}
     * for its {@code service/src/main/webui} frontend, which is right for a person following a
     * branch and wrong for a seed build: on a rerun whose checkout moved to another release tag,
     * git tried to MERGE the new gitlink into the previous shallow clone and died on
     * {@code refusing to merge unrelated histories} — two shallow trees have none in common —
     * taking {@code seed-image-githost} with it at exit 128, measured on 2026-09-05.
     * <p>
     * So {@code --checkout} overrides the declared strategy and {@code --force} discards whatever
     * the nested tree holds. Nothing of this run's is lost by either: the seed copies the client it built
     * into {@code dist/} AFTER this, and that path is untracked, so a forced checkout
     * leaves it alone — measured too. {@code --depth 1} still reaches a gitlink that is no longer a
     * branch tip: git asks the remote for the sha itself, which GitHub answers for any reachable
     * commit.
     */
    public ProcessResult submodulesShallow(Path repo, Map<String, String> urls,
                                           Consumer<String> out) {
        return runner.run(Cmd.of(submodulesShallowCommand(repo, urls))
                .timeout(Duration.ofMinutes(30)), out);
    }

    /** The command, in one place, so the flags that make a rerun survivable are provable. */
    static List<String> submodulesShallowCommand(Path repo) {
        return submodulesShallowCommand(repo, Map.of());
    }

    /**
     * The same, with some entries' urls overridden for this one command (qits-2516).
     * <p>
     * <b>A relative url does not survive a clone from a local path.</b> {@code ../<name>.git} is
     * resolved against the clone's origin, and for a repository cloned out of the operator's wrapper
     * that is {@code <wrapper>/components/<component>/<name>.git} — a directory that does not exist,
     * because git strips no {@code .git} from a local path. So each entry is pointed back at its
     * twin in the org, which is where the absolute url resolved before, and which answers for the
     * gitlink whatever the wrapper's own checkout of that frontend is pinned at. No override, no
     * {@code -c} — a repository cloned from the org gets exactly the command it always did.
     *
     * @param urls entry name to the url that entry is cloned from
     */
    static List<String> submodulesShallowCommand(Path repo, Map<String, String> urls) {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        new TreeMap<>(urls).forEach((entry, url) ->
                command.addAll(List.of("-c", "submodule." + entry + ".url=" + url)));
        command.addAll(List.of("submodule", "update",
                "--init", "--checkout", "--force", "--depth", "1"));
        return List.copyOf(command);
    }

    public String head(Path repo) {
        return in(repo, null, "rev-parse", "HEAD").trimmed();
    }

    public String shortHead(Path repo) {
        return in(repo, null, "rev-parse", "--short", "HEAD").trimmed();
    }

    public String shortRef(Path repo, String ref) {
        return in(repo, null, "rev-parse", "--short", ref).trimmed();
    }


    /** The newest release tag reachable from a ref, or empty when the repo has never released. */
    public String describeTag(Path repo, String ref) {
        ProcessResult result = in(repo, null, "describe", "--tags", "--abbrev=0", ref);
        return result.ok() ? result.trimmed() : "";
    }

    /**
     * The tags reachable from a ref, NEWEST VERSION FIRST — git's own version sort, which is the
     * order qits-ci collapses a multi-tag push by, so both sides of the platform mean the same
     * thing by "the newest tag".
     * <p>
     * Not {@link #describeTag}, which answers the nearest tag in HISTORY: a release cut on an older
     * commit and tagged later is nearer while being older, and the deploy ref must follow the
     * newest RELEASE rather than the newest ancestor. {@code --merged} keeps it to this history —
     * a tag on a side branch is not a release of main.
     * <p>
     * The list is bounded by the capture limit, which costs nothing: the caller wants the first
     * entry and the sort has already put it there.
     */
    public List<String> tagsNewestFirst(Path repo, String ref) {
        ProcessResult result = in(repo, null, "tag", "--list", "--sort=-v:refname", "--merged", ref);
        return result.ok()
                ? result.captured().stream().map(String::strip).filter(line -> !line.isBlank())
                        .toList()
                : List.of();
    }

    /**
     * <b>One file out of one ref, without touching the working tree</b> — null when the ref or the
     * file is not there, which is the honest answer for a tag the clone never fetched and for a
     * repository that carries no pom at all.
     * <p>
     * This is how the pin closure is read ({@link PinnedVersions}): a restoring boot stands every
     * checkout at its release tag, so {@code HEAD:pom.xml} is that tag's pom, and each pinned
     * version is read at its own tag beside it. The capture limit is raised because a root pom is
     * hundreds of lines and a truncated one would parse into a WRONG answer rather than a failure.
     */
    public String fileAt(Path repo, String ref, String path) {
        return fileAt(repo, ref, path, 20_000);
    }

    /**
     * The same, for a file that can outgrow twenty thousand lines — a pnpm lock is eleven thousand
     * today. Still null rather than a truncated file.
     */
    public String fileAt(Path repo, String ref, String path, int lines) {
        ProcessResult result = runner.run(Cmd.of(List.of("git", "-C", repo.toString(), "show",
                ref + ":" + path)).captureLimit(lines), null);
        return result.ok() && !result.truncated() ? result.out() : null;
    }

    /**
     * <b>The names directly inside one directory of a ref</b>, empty when the directory is not
     * there. Two small listings beat one recursive one: a repository's whole tree overruns the
     * capture limit, and what the pin closure wants is the Dockerfiles at the root and under
     * {@code docker/} and nothing else.
     *
     * @param directory the directory inside the ref, or empty for the root
     */
    public List<String> namesAt(Path repo, String ref, String directory) {
        String target = directory == null || directory.isBlank() ? ref : ref + ":" + directory;
        ProcessResult result = in(repo, null, "ls-tree", "--name-only", target);
        return result.ok()
                ? result.captured().stream().map(String::strip).filter(line -> !line.isBlank())
                        .toList()
                : List.of();
    }

    /**
     * <b>The commit one submodule path is recorded at in a ref</b>, or null when the path is not a
     * gitlink there. It is how a release tag's frontend commit is found: {@code ls-tree} prints
     * {@code 160000 commit <sha>\t<path>} for one.
     */
    public String gitlinkAt(Path repo, String ref, String path) {
        ProcessResult result = in(repo, null, "ls-tree", ref, path);
        if (!result.ok()) {
            return null;
        }
        for (String line : result.captured()) {
            String[] parts = line.strip().split("\\s+");
            if (parts.length >= 3 && "commit".equals(parts[1])) {
                return parts[2];
            }
        }
        return null;
    }

    /**
     * A second working tree of one ref, for copying somewhere the checkout itself cannot go. The
     * seed publishes several versions of a library per boot and each needs its own tree in the
     * maven container; the checkout holds one.
     * <p>
     * A worktree rather than {@code git archive} because it needs git alone — no tar on the host,
     * no binary stream through a process pipe. The {@code .git} it leaves is a text file pointing
     * at a path the container does not have, and nothing these builds run reads it: none of the
     * seed libraries carries a git-commit-id or buildnumber plugin.
     */
    public ProcessResult worktreeAdd(Path repo, String ref, Path into, Consumer<String> out) {
        return in(repo, out, "worktree", "add", "--detach", "--force", into.toString(), ref);
    }

    /** And its removal. Best effort: a leftover tree costs disk, not correctness. */
    public ProcessResult worktreeRemove(Path repo, Path tree, Consumer<String> out) {
        return in(repo, out, "worktree", "remove", "--force", tree.toString());
    }

    /**
     * Forget worktrees whose directory is gone. A run killed between the export and the copy leaves
     * git holding a registration for a path nothing occupies, and {@code worktree add} then refuses
     * the same path on the next run.
     */
    public ProcessResult worktreePrune(Path repo, Consumer<String> out) {
        return in(repo, out, "worktree", "prune");
    }

    /**
     * <b>The commit a release VERSION was cut from: its tag, or — when the tag is gone — the
     * {@code release(<version>): …} commit the release wrote.</b> A contract package is published
     * under the consumer's {@code $QITS_VERSION}, which is a tag name, so the tag is the answer
     * nearly always. Not always: measured on 2026-10-30, four pinned pact versions name no tag in
     * their consumer's repository, local or remote (qits-projects-service 2026.1028.12758 among
     * them), while the release commit is on main with the pact in it. The release commit is the
     * one the tag would have named — every surviving tag points at its {@code release(<tag>):}
     * commit — so it is the same bytes, found in the local clone. Null when neither exists.
     */
    public String releaseRef(Path repo, String version) {
        if (in(repo, null, "rev-parse", "-q", "--verify", "refs/tags/" + version + "^{commit}")
                .ok()) {
            return version;
        }
        ProcessResult log = in(repo, null, releaseCommitSearch(version).toArray(String[]::new));
        if (!log.ok()) {
            return null;
        }
        return releaseCommitIn(log.captured(), version);
    }

    /** The {@code git log} arguments {@link #releaseRef} searches with, after {@code -C <repo>}. */
    static List<String> releaseCommitSearch(String version) {
        return List.of("log", "--all", "--format=%H %s", "--fixed-strings",
                "--grep=release(" + version + "):");
    }

    /**
     * The first {@code <sha> <subject>} line whose subject BEGINS with {@code release(<version>):}
     * — the grep matches the text anywhere in the message, and a bump that quotes a release in its
     * body is not that release.
     */
    static String releaseCommitIn(List<String> lines, String version) {
        String subject = "release(" + version + "):";
        for (String line : lines) {
            String[] parts = line.strip().split(" ", 2);
            if (parts.length == 2 && parts[1].startsWith(subject)) {
                return parts[0];
            }
        }
        return null;
    }

    /**
     * {@code git archive} of one directory at one ref into a tar file — the bytes of a tree at a
     * commit, with no worktree and no checkout. A contract jar is packed from one directory of a
     * tag ({@code golden-masters/}, {@code pacts/}), so a worktree of the whole repository per pin
     * would be a full checkout for a few JSON files.
     */
    public ProcessResult archive(Path repo, String ref, String directory, Path into,
                                 Consumer<String> out) {
        return runner.run(Cmd.of(archiveCommand(repo, ref, directory, into))
                .timeout(Duration.ofMinutes(10)), out);
    }

    /** The files that name the images of a build or a release step, at any depth, less test inputs. */
    private static final List<String> IMAGE_FILES = List.of(":(glob)**/Dockerfile",
            ":(glob)**/*.Dockerfile", ":(glob)**/Dockerfile.*", ":(glob)**/*compose*.y*ml",
            ":(glob).config/qits/**", ":(exclude,glob)**/testdata/**",
            ":(exclude,glob)**/src/test/**");

    /**
     * Every line of one ref's Dockerfiles, compose files and {@code .config/qits} that matches, as
     * {@code <path>:<line>}.
     *
     * @throws IllegalStateException when git cannot read the ref
     */
    public List<String> imageLinesAt(Path repo, String ref, String extendedRegex) {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString(), "grep", "-I",
                "--no-color", "--no-line-number", "-E", "-e", extendedRegex, ref, "--"));
        command.addAll(IMAGE_FILES);
        ProcessResult result = runner.run(Cmd.of(command.toArray(String[]::new)), null);
        // 1 without a word is "no line matches".
        if (result.truncated() || !result.ok()
                && !(result.exitCode() == 1 && result.captured().isEmpty())) {
            throw new IllegalStateException("cannot read the image pins of " + repo.getFileName()
                    + " " + ref + ": " + result.tailText(3));
        }
        return result.captured().stream().map(line -> line.substring(ref.length() + 1)).toList();
    }

    /** The same as a zip, which the JDK reads. */
    public ProcessResult archiveZip(Path repo, String ref, String directory, Path into,
                                    Consumer<String> out) {
        return runner.run(Cmd.of("git", "-C", repo.toString(), "archive", "--format=zip",
                "-o", into.toString(), ref, "--", directory).timeout(Duration.ofMinutes(10)), out);
    }

    /**
     * Every {@code go.mod} of one ref, as paths, less the directories a release's Go steps pass by.
     *
     * @throws IllegalStateException when git cannot list the ref whole
     */
    public List<String> goModsAt(Path repo, String ref) {
        return filesNamed(repo, ref, "go.mod");
    }

    /** The same for every {@code package-lock.json}. */
    public List<String> packageLocksAt(Path repo, String ref) {
        return filesNamed(repo, ref, "package-lock.json");
    }

    private List<String> filesNamed(Path repo, String ref, String name) {
        ProcessResult result = runner.run(Cmd.of("git", "-C", repo.toString(), "ls-tree", "-r",
                "--name-only", ref).captureLimit(200_000), null);
        if (!result.ok() || result.truncated()) {
            throw new IllegalStateException("cannot list the files of " + repo.getFileName() + " "
                    + ref + ": " + result.tailText(3));
        }
        return result.captured().stream().map(String::strip)
                .filter(path -> path.equals(name) || path.endsWith("/" + name))
                .filter(path -> List.of(path.split("/")).stream().noneMatch(
                        List.of("node_modules", "target", "vendor", "testdata")::contains))
                .toList();
    }

    static List<String> archiveCommand(Path repo, String ref, String directory, Path into) {
        return List.of("git", "-C", repo.toString(), "archive", "--format=tar",
                "-o", into.toString(), ref, "--", directory);
    }

    /**
     * The COMMIT a ref names, peeled. An annotated tag's ref names a tag object, and a branch has
     * to point at a commit — {@code rev-list -n 1} answers the commit for either shape.
     */
    public String commitOf(Path repo, String ref) {
        ProcessResult result = in(repo, null, "rev-list", "-n", "1", ref);
        return result.ok() ? result.trimmed() : "";
    }

    /**
     * A push to the platform git host.
     *
     * @param options push options; {@code qits.token} is the bootstrap's standing exception to
     *                "release is the only door into main"
     */
    public ProcessResult push(Path repo, String url, List<String> options, String refspec,
                              String pushToken, String bearer, Consumer<String> out) {
        if (bearer == null || bearer.isBlank() || bearer.indexOf('\r') >= 0 || bearer.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("A qits-githost bearer is required");
        }
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString(), "-c",
                "http.extraHeader=Authorization: Bearer " + bearer, "push"));
        for (String option : options) {
            command.add("-o");
            command.add(option);
        }
        command.add(url);
        command.add(refspec);
        return runner.run(Cmd.of(command).timeout(Duration.ofMinutes(60)).mask(pushToken).mask(bearer), out);
    }

    /**
     * <b>One commit on top of {@code base} that adds one file, written without touching the working
     * tree or the checkout's own index</b> (qits-4061): the train's {@code bootstrap/<sha>} branch.
     * A temporary index is filled from {@code base}, the file is added, and {@code commit-tree}
     * writes the commit. Author and committer are fixed, and both dates are {@code base}'s
     * committer date, so the same base always gives the same commit and a rerun pushes nothing new.
     *
     * @return the new commit's sha
     * @throws IllegalStateException when a git step fails
     */
    public String commitAddingFile(Path repo, String base, String path, String content,
                                   String message) {
        String date = must(in(repo, null, "show", "-s", "--format=%ct %cz", base),
                "reading the date of " + base);
        String blob = must(runner.run(Cmd.of("git", "-C", repo.toString(), "hash-object", "-w",
                "--stdin").stdin(content), null), "writing " + path);
        Path scratch = null;
        try {
            scratch = java.nio.file.Files.createTempDirectory("qits-bootstrap-index-");
            String index = scratch.resolve("index").toString();
            ran(runner.run(Cmd.of("git", "-C", repo.toString(), "read-tree", base)
                    .env("GIT_INDEX_FILE", index), null), "reading the tree of " + base);
            ran(runner.run(Cmd.of("git", "-C", repo.toString(), "update-index", "--add",
                    "--cacheinfo", "100644," + blob + "," + path)
                    .env("GIT_INDEX_FILE", index), null), "adding " + path);
            String tree = must(runner.run(Cmd.of("git", "-C", repo.toString(), "write-tree")
                    .env("GIT_INDEX_FILE", index), null), "writing the tree");
            return must(runner.run(Cmd.of("git", "-C", repo.toString(), "-c",
                            "commit.gpgsign=false", "commit-tree", tree, "-p", base, "-m", message)
                    .env("GIT_AUTHOR_NAME", COMMIT_NAME).env("GIT_AUTHOR_EMAIL", COMMIT_EMAIL)
                    .env("GIT_AUTHOR_DATE", date).env("GIT_COMMITTER_NAME", COMMIT_NAME)
                    .env("GIT_COMMITTER_EMAIL", COMMIT_EMAIL).env("GIT_COMMITTER_DATE", date),
                    null), "writing the commit");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("no scratch index for the commit on " + base, e);
        } finally {
            if (scratch != null) {
                try (var files = java.nio.file.Files.walk(scratch)) {
                    files.sorted(java.util.Comparator.reverseOrder()).forEach(file ->
                            file.toFile().delete());
                } catch (java.io.IOException ignored) {
                    // A scratch directory left in the temp dir costs nothing.
                }
            }
        }
    }

    /** The author and committer of {@link #commitAddingFile}. */
    static final String COMMIT_NAME = "qits-bootstrap";
    static final String COMMIT_EMAIL = "qits-bootstrap@qits.invalid";

    private static void ran(ProcessResult result, String what) {
        if (!result.ok()) {
            throw new IllegalStateException(what + " failed (exit " + result.exitCode() + "): "
                    + String.join(" ", result.tail()));
        }
    }

    /** The output of a step that has to print something. */
    private static String must(ProcessResult result, String what) {
        if (!result.ok() || result.trimmed().isBlank()) {
            throw new IllegalStateException(what + " failed (exit " + result.exitCode() + "): "
                    + String.join(" ", result.tail()));
        }
        return result.trimmed();
    }

    public boolean available() {
        return runner.run(Cmd.of("git", "--version"), null).ok();
    }

    private ProcessResult in(Path repo, Consumer<String> out, String... args) {
        List<String> command = new ArrayList<>(List.of("git", "-C", repo.toString()));
        command.addAll(List.of(args));
        return runner.run(Cmd.of(command), out);
    }
}

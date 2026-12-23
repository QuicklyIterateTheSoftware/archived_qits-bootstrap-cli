package eu.wohlben.qits.cli.bootstrap.phases;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * <b>Whether the public copies hold a release's tag</b> (qits-4831). A bare machine clones from
 * there and not from the platform's git host, which the siblings of {@link SeedSiblingsTest} come
 * from. A repository that cannot be read without a login is named and not a failure here: the
 * {@code sources} phase stops on it by itself. When none can be read, nothing was checked, and that
 * is a failure.
 */
class PublicTags {

    /** The tags of a repository by its name, or empty when it cannot be read. */
    @FunctionalInterface
    interface Source {
        Optional<Set<String>> tags(String repository);
    }

    /** One tag somebody needs, and for what. */
    record Wanted(String repository, String tag, String why) {
    }

    /** Every wanted tag that is missing, in words. */
    static List<String> missing(List<Wanted> wanted, Source source) {
        Map<String, Optional<Set<String>>> read = new HashMap<>();
        List<String> missing = new ArrayList<>();
        for (Wanted one : wanted) {
            Optional<Set<String>> tags = read.computeIfAbsent(one.repository(), source::tags);
            if (tags.isPresent() && !tags.get().contains(one.tag())) {
                missing.add(one.repository() + " has no tag " + one.tag() + " (" + one.why() + ")");
            }
        }
        read.forEach((repository, tags) -> {
            if (tags.isEmpty()) {
                System.out.println("        not checked: " + repository
                        + " cannot be read without a login");
            }
        });
        if (read.values().stream().allMatch(Optional::isEmpty)) {
            throw new IllegalStateException("none of " + read.keySet() + " could be read");
        }
        return missing;
    }

    /** What {@code git ls-remote} answers, with no credential of this machine. */
    static Optional<Set<String>> lsRemote(String url) {
        ProcessBuilder git = new ProcessBuilder("git", "-c", "credential.helper=", "ls-remote",
                "--tags", "--refs", url).redirectError(ProcessBuilder.Redirect.DISCARD);
        git.environment().put("GIT_TERMINAL_PROMPT", "0");
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                Process process = git.start();
                String answer = new String(process.getInputStream().readAllBytes());
                if (process.waitFor() == 0) {
                    Set<String> tags = new HashSet<>();
                    answer.lines().forEach(line -> tags.add(line.replaceFirst("^.*refs/tags/", "")));
                    return Optional.of(tags);
                }
            }
            return Optional.empty();
        } catch (IOException e) {
            throw new IllegalStateException("git does not run", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

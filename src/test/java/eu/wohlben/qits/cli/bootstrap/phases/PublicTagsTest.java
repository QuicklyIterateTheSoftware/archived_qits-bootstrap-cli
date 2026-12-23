package eu.wohlben.qits.cli.bootstrap.phases;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicTagsTest {

    private static final PublicTags.Wanted EVENTS =
            new PublicTags.Wanted("events", "2026.1212.95021", "pinned by a/go.mod");
    private static final PublicTags.Wanted TOGGLES =
            new PublicTags.Wanted("toggles", "2026.1222.194610", "pinned by b/go.mod");

    @Test
    void aMissingTagIsNamedWithWhoNeedsIt() {
        assertThat(PublicTags.missing(List.of(EVENTS), r -> Optional.of(Set.of("2026.1223.61331"))))
                .containsExactly("events has no tag 2026.1212.95021 (pinned by a/go.mod)");
        assertThat(PublicTags.missing(List.of(EVENTS), r -> Optional.of(Set.of("2026.1212.95021"))))
                .isEmpty();
    }

    @Test
    void anUnreadableRepositoryIsLeftOutButNotAllOfThem() {
        Map<String, Set<String>> readable = Map.of("events", Set.of("2026.1212.95021"));

        assertThat(PublicTags.missing(List.of(EVENTS, TOGGLES),
                r -> Optional.ofNullable(readable.get(r)))).isEmpty();
        assertThatThrownBy(() -> PublicTags.missing(List.of(TOGGLES), r -> Optional.empty()))
                .hasMessageContaining("could be read");
    }

    @Test
    void gitReadsTheTagsAndRefusesWhatIsNoRepository(@TempDir Path dir) throws Exception {
        for (List<String> command : List.of(List.of("git", "init", "-q", "."),
                List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.test", "commit",
                        "-q", "--allow-empty", "-m", "x"), List.of("git", "tag", "2026.1.1"))) {
            assertThat(new ProcessBuilder(command).directory(dir.toFile()).start().waitFor())
                    .isZero();
        }

        assertThat(PublicTags.lsRemote(dir.toString())).contains(Set.of("2026.1.1"));
        assertThat(PublicTags.lsRemote(dir.resolve("none").toString())).isEmpty();
    }
}

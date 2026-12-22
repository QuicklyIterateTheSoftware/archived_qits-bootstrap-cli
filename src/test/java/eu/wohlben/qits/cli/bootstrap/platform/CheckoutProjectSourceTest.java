package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.bootstrap.graph.Coordinate;
import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import eu.wohlben.qits.bootstrap.graph.Pin;
import eu.wohlben.qits.bootstrap.graph.manifest.GitmodulesParser;
import eu.wohlben.qits.bootstrap.graph.manifest.RepositoryFiles;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * {@link CheckoutProjectSource#merge}, apart from a {@code RepositoryFiles} — the dedupe that
 * makes {@link CheckoutProjectSource#pins} robust to both qits-bootstrap-graph versions. Before the
 * release carrying qits-1914, {@code ManifestReader} never resolves a pnpm-locked npm coordinate,
 * so {@code resolved} never covers one and every lockless pin is kept (the case the other tests
 * in this package exercise through the fixture). From that release on, the library pins the same
 * coordinate itself, and this is what stops {@code lockless} from doubling it.
 */
class CheckoutProjectSourceTest {

    private static Pin npm(String name, String version, String manifestPath, String location) {
        return new Pin(new Coordinate(Ecosystem.NPM, name), version, manifestPath, location);
    }

    @Test
    void aLocklessPinAlreadyResolvedIsDropped() {
        Pin resolved = npm("@qits/angular", "2026.1103.125108", "package.json", "devDependencies");
        Pin duplicate = npm("@qits/angular", "^2026.1.0", "package.json", "devDependencies");

        assertThat(CheckoutProjectSource.merge(List.of(resolved), List.of(duplicate)))
                .as("the library's own resolution wins; the lockless range is not added beside it")
                .containsExactly(resolved);
    }

    @Test
    void aLocklessPinOfAnUnresolvedCoordinateIsKept() {
        Pin resolved = npm("@qits/angular", "2026.1103.125108", "package.json", "dependencies");
        Pin other = npm("@qits/qits-ui-components", "^2026.1.0", "package.json", "devDependencies");

        assertThat(CheckoutProjectSource.merge(List.of(resolved), List.of(other)))
                .as("today's whole-repository case: nothing resolved, so lockless covers everything")
                .containsExactly(resolved, other);
    }

    @Test
    void sameCoordinateAtADifferentManifestIsNotADuplicate() {
        Pin resolved = npm("@qits/angular", "2026.1103.125108", "package.json", "dependencies");
        Pin elsewhere = npm("@qits/angular", "^2026.1.0", "harness/package.json", "devDependencies");

        assertThat(CheckoutProjectSource.merge(List.of(resolved), List.of(elsewhere)))
                .as("manifestPath is part of the key: a pin from another manifest is its own pin")
                .containsExactly(resolved, elsewhere);
    }

    @Test
    void noLocklessPinsLeavesResolvedAsIs() {
        Pin resolved = npm("@qits/angular", "2026.1103.125108", "package.json", "dependencies");

        assertThat(CheckoutProjectSource.merge(List.of(resolved), List.of()))
                .containsExactly(resolved);
    }

    /**
     * Defense-in-depth (qits-3743): an {@code archived_} submodule entry still present in
     * {@code .gitmodules} is skipped before its checkout is read, so {@link CheckoutProjectSource},
     * {@link Estate} and {@link BootOrder} all exclude it while normal repositories stay included.
     */
    @Test
    void archivedSubmodulesAreExcludedFromProjectSourceAndEstate() {
        String gitmodules = """
                [submodule "qits-toggles-goservice"]
                	path = components/qits-toggles/qits-toggles-goservice
                	url = ../qits-toggles-goservice.git
                [submodule "archived_qits-legacy-service"]
                	path = components/qits-legacy/archived_qits-legacy-service
                	url = ../archived_qits-legacy-service.git
                [submodule "qits-observability-service"]
                	path = components/qits-observability/qits-observability-service
                	url = ../archived_qits-observability-service.git
                [submodule "archived_qits-stt-service"]
                	path = components/qits-stt/qits-stt-service
                	url = ../qits-stt-service.git
                [submodule "qits-coding-agents"]
                	path = components/qits-agents/qits-coding-agents
                	url = ../qits-coding-agents.git
                """;
        Map<String, RepositoryFiles> emptyFiles = Map.of(
                "qits-toggles-goservice", emptyRepositoryFiles(),
                "qits-coding-agents", emptyRepositoryFiles());
        CheckoutProjectSource.Checkouts checkouts = new CheckoutProjectSource.Checkouts() {
            @Override
            public String gitmodules() {
                return gitmodules;
            }

            @Override
            public RepositoryFiles files(GitmodulesParser.Submodule submodule) {
                RepositoryFiles files = emptyFiles.get(submodule.name());
                if (files == null) {
                    fail("archived submodule should never be read: " + submodule);
                }
                return files;
            }
        };

        CheckoutProjectSource source = CheckoutProjectSource.read(checkouts);
        Estate estate = Estate.derive(checkouts);

        assertThat(source.repositories()).containsExactly("qits-coding-agents", "qits-toggles-goservice");
        assertThat(estate.repos()).containsExactlyInAnyOrder("coding-agents", "toggles-goservice");
        assertThat(estate.order().pushes()).containsExactlyInAnyOrder("coding-agents", "toggles-goservice");
        assertThat(estate.order().deploys()).isEmpty();
        assertThat(estate.order().unnamed()).isEmpty();
    }

    private static RepositoryFiles emptyRepositoryFiles() {
        return new RepositoryFiles() {
            @Override
            public List<String> paths() {
                return List.of();
            }

            @Override
            public Optional<String> read(String path) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> gitlinks() {
                return Map.of();
            }
        };
    }
}

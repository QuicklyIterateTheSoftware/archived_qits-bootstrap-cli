package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>Where the run looks for one repository's sources, and who decides.</b> The wrapper's own
 * {@code .gitmodules} does; the layout a name implies is what answers when there is no wrapper to
 * ask. Getting this wrong is the boot that builds the org's last push in silence, which is why it
 * is pinned rather than reasoned about.
 */
class RunStateTest {

    @TempDir
    Path temp;

    private RunState wrapperDeclaring(String gitmodules) throws IOException {
        Files.writeString(temp.resolve(GitModules.FILE), gitmodules, StandardCharsets.UTF_8);
        RunState state = new RunState();
        state.wrapperDir = temp;
        return state;
    }

    @Test
    void theWrapperSaysWhereARepositorySits() throws IOException {
        RunState state = wrapperDeclaring("""
                [submodule "qits-toggles-goservice"]
                	path = components/qits-toggles/qits-toggles-goservice
                [submodule "qits-idp-frontend"]
                	path = components/qits-idp/qits-idp-frontend
                """);

        assertThat(state.wrapperPath("toggles-goservice")).isEqualTo("components/qits-toggles/qits-toggles-goservice");
        assertThat(state.wrapperCheckout("spa-idp"))
                .isEqualTo(temp.resolve("components/qits-idp/qits-idp-frontend"));
        assertThat(state.wrapperDeclares("toggles-goservice")).isTrue();
        assertThat(state.wrapperDeclares("stt")).isFalse();
    }

    /**
     * <b>Which repositories the platform has is the wrapper's to say</b> (qits-3): its submodules,
     * by the url's repository, in model names sorted by repository, less the read-only ones —
     * before a single checkout exists, which is when {@code sources} needs to know.
     */
    @Test
    void theWrapperSaysWhichRepositoriesThePlatformHas() throws IOException {
        RunState state = wrapperDeclaring("""
                [submodule "qits-toggles-goservice"]
                	path = components/qits-toggles/qits-toggles-goservice
                	url = ../qits-toggles-goservice.git
                [submodule "qits-bootstrap-cli"]
                	path = components/qits-bootstrap/qits-bootstrap-cli
                	url = ../qits-bootstrap-cli.git
                [submodule "renamed-entry"]
                	path = components/qits-idp/qits-idp-frontend
                	url = ../qits-idp-frontend.git
                [submodule "qits-coding-agents"]
                	path = components/qits-agents/qits-coding-agents
                	url = ../qits-coding-agents.git
                """);

        assertThat(state.platformRepos()).containsExactly("coding-agents", "spa-idp", "toggles-goservice");
        assertThat(state.sourceRepos()).containsExactly("coding-agents", "spa-idp", "toggles-goservice",
                "bootstrap-cli", "landing-app");
        RunState none = new RunState();
        none.wrapperDir = temp.resolve("no-wrapper-yet");
        assertThat(none.platformRepos()).as("a cold start before the wrapper phase").isEmpty();
    }

    /** A retired repository the wrapper still declares is skipped (qits-4264, qits-4662, qits-4628, qits-4858). */
    @Test
    void retiredRepositoriesAreExcludedFromBuildList() throws IOException {
        RunState state = wrapperDeclaring("""
                [submodule "qits-system-runner-daemon"]
                	path = components/qits-system/qits-system-runner-daemon
                	url = ../qits-system-runner-daemon.git
                [submodule "qits-runner-javalib"]
                	path = components/qits-runner/qits-runner-javalib
                	url = ../qits-runner-javalib.git
                [submodule "qits-docs-service"]
                	path = components/qits-docs/qits-docs-service
                	url = ../qits-docs-service.git
                [submodule "qits-toggles-service"]
                	path = components/qits-toggles/qits-toggles-service
                	url = ../qits-toggles-service.git
                [submodule "qits-toggles-goservice"]
                	path = components/qits-toggles/qits-toggles-goservice
                	url = ../qits-toggles-goservice.git
                """);

        assertThat(state.platformRepos()).containsExactly("toggles-goservice");
    }

    /** The old layout is read the same way, because it is read rather than derived. */
    @Test
    void anArchetypeWrapperIsFollowedJustAsLiterally() throws IOException {
        RunState state = wrapperDeclaring("""
                [submodule "qits-toggles-goservice"]
                	path = services/qits-toggles-goservice
                """);

        assertThat(state.wrapperCheckout("toggles-goservice"))
                .isEqualTo(temp.resolve("services/qits-toggles-goservice"));
    }

    /**
     * A repository the wrapper does not declare falls back to the layout its name implies — the
     * cold start's answer, where there is no wrapper on the machine at all yet.
     */
    @Test
    void anUndeclaredRepositoryFallsBackToTheNamesLayout() throws IOException {
        RunState state = wrapperDeclaring("""
                [submodule "qits-toggles-goservice"]
                	path = components/qits-toggles/qits-toggles-goservice
                """);

        assertThat(state.wrapperPath("spa-idp"))
                .isEqualTo("frontends/qits-idp-frontend");

        RunState bare = new RunState();
        bare.wrapperDir = temp.resolve("not-cloned-yet");
        assertThat(bare.wrapperPath("toggles-goservice")).isEqualTo("services/qits-toggles-goservice");
    }

    /**
     * <b>The file is re-read while there is still nothing to read.</b> A cold start asks before the
     * {@code wrapper} phase has cloned anything, and caching that answer would send the whole boot
     * to the fallback layout for a wrapper that had since arrived.
     */
    @Test
    void aWrapperThatArrivesMidRunIsPickedUp() throws IOException {
        RunState state = new RunState();
        state.wrapperDir = temp;
        assertThat(state.wrapperPath("toggles-goservice")).isEqualTo("services/qits-toggles-goservice");

        Files.writeString(temp.resolve(GitModules.FILE),
                "[submodule \"qits-toggles-goservice\"]\n"
                        + "\tpath = components/qits-toggles/qits-toggles-goservice\n",
                StandardCharsets.UTF_8);

        assertThat(state.wrapperPath("toggles-goservice")).isEqualTo("components/qits-toggles/qits-toggles-goservice");
    }

    /**
     * Defense-in-depth (qits-3743): an {@code archived_} entry still present in {@code .gitmodules}
     * is excluded from {@code platformRepos()} and {@code sourceRepos()} while normal repositories
     * stay included.
     */
    @Test
    void archivedRepositoriesInGitmodulesAreExcludedFromBuildList() throws IOException {
        RunState state = wrapperDeclaring("""
                [submodule "qits-toggles-goservice"]
                	path = components/qits-toggles/qits-toggles-goservice
                	url = ../qits-toggles-goservice.git
                [submodule "archived_qits-old-service"]
                	path = components/qits-old/archived_qits-old-service
                	url = ../archived_qits-old-service.git
                [submodule "qits-observability-service"]
                	path = components/qits-observability/qits-observability-service
                	url = ../archived_qits-observability-service.git
                [submodule "archived_qits-stt-service"]
                	path = components/qits-stt/qits-stt-service
                	url = ../qits-stt-service.git
                [submodule "qits-coding-agents"]
                	path = components/qits-agents/qits-coding-agents
                	url = ../qits-coding-agents.git
                """);

        assertThat(state.platformRepos()).containsExactly("coding-agents", "toggles-goservice");
        assertThat(state.sourceRepos()).containsExactly("coding-agents", "toggles-goservice",
                "bootstrap-cli", "landing-app");
    }

    /**
     * <b>"Has this wrapper any submodule checked out" is the line between a cold start and a
     * half-initialised checkout</b>, and it is what {@code SeedPhases.sources} refuses on.
     */
    @Test
    void aWrapperWithNoSubmoduleCheckedOutSaysSo() throws IOException {
        RunState state = wrapperDeclaring("""
                [submodule "qits-toggles-goservice"]
                	path = components/qits-toggles/qits-toggles-goservice
                """);

        assertThat(state.wrapperInitialised(path -> false)).isFalse();
        assertThat(state.wrapperInitialised(path ->
                path.equals(temp.resolve("components/qits-toggles/qits-toggles-goservice")))).isTrue();
    }
}

package eu.wohlben.qits.cli.bootstrap.api;

import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The resolver every bearer call is dialled through: the alias during a bootstrap, the public name
 * once the edge is ready, and never back.
 */
class EdgeAddressesTest {

    private static final String RELEASE = "http://prod-qits-release:8080/release";

    /**
     * The MECHANISM, with every label public — so a proved label moves. Which labels are public on
     * the real platform is {@link PlatformModel#publicLabel}'s, asserted below with the model's own
     * answer.
     */
    private final EdgeAddresses addresses =
            new EdgeAddresses(() -> Optional.of("qits-dev.eu"), label -> true);

    /** As the running program builds it: the model decides which labels are public. */
    private final EdgeAddresses platform =
            new EdgeAddresses(() -> Optional.of("qits-dev.eu"), PlatformModel::publicLabel);

    @Test
    void beforeTheEdgeIsReadyEveryServiceIsDialledAtItsAlias() {
        assertThat(addresses.edgeReady()).isFalse();
        assertThat(addresses.base("release", RELEASE)).isEqualTo(RELEASE);
        assertThat(addresses.throughEdge("release")).isFalse();
    }

    @Test
    void onceTheEdgeIsReadyAProvedServiceIsDialledAtItsPublicNameWithTheSamePath() {
        addresses.ready(List.of("release", "projects", "idp", "registry"));

        assertThat(addresses.base("release", RELEASE)).isEqualTo("https://release.qits.qits-dev.eu/release");
        assertThat(addresses.base("projects", "http://prod-qits-projects:8080"))
                .isEqualTo("https://projects.qits.qits-dev.eu");
        assertThat(addresses.base("idp", "http://prod-qits-idp-goservice:8080/idp"))
                .isEqualTo("https://idp.qits.qits-dev.eu/idp");
        assertThat(addresses.base("registry", "http://prod-qits-artifacts:8080/artifacts"))
                .isEqualTo("https://registry.qits.qits-dev.eu/artifacts");
    }

    /** A name the edge was not seen to serve stays on its alias: a guess would be a 404 or a 503. */
    @Test
    void aServiceTheEdgeDidNotProveStaysOnItsAliasAfterTheLatch() {
        addresses.ready(List.of("release"));

        assertThat(addresses.edgeReady()).isTrue();
        assertThat(addresses.base("deployments", "http://prod-qits-deployments:8080/deployments"))
                .isEqualTo("http://prod-qits-deployments:8080/deployments");
    }

    /**
     * <b>A private application stays on its alias for the whole run, proved or not</b> (qits-2811).
     * Its public name resolves to the private edge, which this run's container cannot reach, while
     * its alias answers on qits-private. Every label the run latches is private today, so the
     * latch moves none of them — and still records them as proved, which is what gates the host
     * daemon's registry pushes.
     */
    @Test
    void aPrivateApplicationStaysOnItsAliasAfterTheLatch() {
        platform.ready(List.of("release", "projects", "idp", "registry", "system"));

        assertThat(platform.edgeReady()).isTrue();
        assertThat(platform.base("release", RELEASE)).isEqualTo(RELEASE);
        assertThat(platform.base("projects", "http://prod-qits-projects:8080"))
                .isEqualTo("http://prod-qits-projects:8080");
        assertThat(platform.base("idp", "http://prod-qits-idp-goservice:8080/idp"))
                .isEqualTo("http://prod-qits-idp-goservice:8080/idp");
        assertThat(platform.base("registry", "http://prod-qits-artifacts:8080/artifacts"))
                .isEqualTo("http://prod-qits-artifacts:8080/artifacts");
        assertThat(platform.throughEdge("registry")).isFalse();
        assertThat(platform.proven("registry")).isTrue();
        assertThat(platform.proven("deployments")).isFalse();
    }

    /**
     * No seed application is public any more (qits-3273: the edge, the one that was, is retired),
     * so a proved label never moves this run off an alias.
     */
    @Test
    void noSeedApplicationMovesOntoAPublicName() {
        platform.ready(List.of("edge", "release"));

        assertThat(platform.throughEdge("edge")).isFalse();
        assertThat(platform.base("release", RELEASE)).isEqualTo(RELEASE);
    }

    /** The latch only widens: a later, narrower pass takes nothing back, and so does nothing else. */
    @Test
    void theLatchNeverGoesBackToTheAlias() {
        addresses.ready(List.of("release", "projects"));
        addresses.ready(List.of("idp"));
        addresses.ready(List.of());

        assertThat(addresses.base("release", RELEASE)).isEqualTo("https://release.qits.qits-dev.eu/release");
        assertThat(addresses.base("projects", "http://prod-qits-projects:8080"))
                .startsWith("https://projects.");
        assertThat(addresses.throughEdge("idp")).isTrue();
    }

    /** A supplier asks per call, so a client built before the latch follows it on its next call. */
    @Test
    void aRouteBuiltBeforeTheLatchFollowsItOnTheNextCall() {
        Supplier<String> route = addresses.route("release", RELEASE);
        assertThat(route.get()).isEqualTo(RELEASE);

        addresses.ready(List.of("release"));

        assertThat(route.get()).isEqualTo("https://release.qits.qits-dev.eu/release");
    }

    /** The domain is read when the latch is set, so a run with none is refused there, by name. */
    @Test
    void withoutADomainTheLatchIsRefusedNamingTheSetting() {
        EdgeAddresses none = new EdgeAddresses(Optional::empty, label -> true);

        assertThat(none.base("release", RELEASE)).isEqualTo(RELEASE);
        assertThatThrownBy(() -> none.ready(List.of("release")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QITS_DOMAIN");
        assertThat(none.edgeReady()).isFalse();
        assertThat(new EdgeAddresses(() -> Optional.of("  "), label -> true).base("release", RELEASE)).isEqualTo(RELEASE);
        assertThatThrownBy(() -> new EdgeAddresses(() -> Optional.of("  "), label -> true).ready(List.of("release")))
                .hasMessage(EdgeAddresses.missingDomain());
    }

    @Test
    void thePathOfAnAliasIsCarriedOverWithoutATrailingSlash() {
        assertThat(EdgeAddresses.path("http://a:8080")).isEmpty();
        assertThat(EdgeAddresses.path("http://a:8080/")).isEmpty();
        assertThat(EdgeAddresses.path("http://a:8080/ci/")).isEqualTo("/ci");
        assertThat(EdgeAddresses.path("http://a:8080/deployments")).isEqualTo("/deployments");
    }

    /** The project label is spelled here for the api package; it must be the model's. */
    @Test
    void theProjectLabelIsThePlatformModels() {
        assertThat(EdgeAddresses.PROJECT).isEqualTo(PlatformModel.PROJECT);
        assertThat(EdgeAddresses.host("registry", "qits-dev.eu"))
                .isEqualTo("registry.qits.qits-dev.eu");
    }

    /** A routed client really dials the moved name: the supplier is asked per request. */
    @Test
    void aRoutedClientDialsThePublicNameAfterTheLatch() {
        RecordingHttp http = new RecordingHttp();
        String alias = "http://prod-qits-projects-goservice:8080";
        ProjectsApi projects = new ProjectsApi(http, addresses.route("projects", alias), () -> "t");

        projects.health();
        addresses.ready(List.of("projects"));
        projects.health();

        assertThat(http.urls).containsExactly(alias + "/projects/q/health/ready",
                "https://projects.qits.qits-dev.eu/projects/q/health/ready");
        assertThat(http.sent).allSatisfy(headers ->
                assertThat(headers).containsExactly(Map.entry("Authorization", "Bearer t")));
    }

    private static final class RecordingHttp extends Http {
        final List<String> urls = new java.util.ArrayList<>();
        final List<Map<String, String>> sent = new java.util.ArrayList<>();

        @Override
        public Response get(String url, Map<String, String> headers) {
            urls.add(url);
            sent.add(headers);
            return new Response(200, "");
        }
    }
}

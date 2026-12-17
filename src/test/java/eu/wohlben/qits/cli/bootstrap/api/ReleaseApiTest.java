package eu.wohlben.qits.cli.bootstrap.api;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>The train's calls to qits-release and qits-maintenance</b> (qits-4061): the paths, the body,
 * and the bootstrap's bearer on every call.
 */
class ReleaseApiTest {

    private static final String BASE = "http://prod-qits-release:8080";

    private static final class Sent extends Http {
        final List<String> calls = new ArrayList<>();
        final List<Map<String, String>> headers = new ArrayList<>();

        @Override
        public Response get(String url, Map<String, String> sent) {
            calls.add("GET " + url);
            headers.add(sent);
            return new Response(200, "{}");
        }

        @Override
        public Response postJson(String url, String json, Map<String, String> sent) {
            calls.add("POST " + url + " " + json);
            headers.add(sent);
            return new Response(200, "{}");
        }
    }

    @Test
    void aRequestIsOpenedReadAndListedUnderTheRepository() {
        Sent http = new Sent();
        ReleaseApi release = new ReleaseApi(http, BASE + "/", () -> "t");

        release.open("repo-1", "bootstrap/abc");
        release.request("repo-1", "qcs-rr-1");
        release.requests("repo-1");

        assertThat(http.calls).containsExactly(
                "POST " + BASE + "/release/api/repositories/repo-1/release-requests"
                        + " {\"branch\":\"bootstrap/abc\"}",
                "GET " + BASE + "/release/api/repositories/repo-1/release-requests/qcs-rr-1",
                "GET " + BASE + "/release/api/repositories/repo-1/release-requests?state=all");
        assertThat(http.headers).allSatisfy(headers ->
                assertThat(headers).containsEntry("Authorization", "Bearer t"));
    }

    @Test
    void aPathSegmentIsEncoded() {
        Sent http = new Sent();

        new ReleaseApi(http, BASE, () -> "t").request("a b", "x/y");

        assertThat(http.calls).containsExactly(
                "GET " + BASE + "/release/api/repositories/a%20b/release-requests/x%2Fy");
    }

    @Test
    void noBearerIsNoCall() {
        Sent http = new Sent();

        assertThatThrownBy(() -> new ReleaseApi(http, BASE, () -> null).requests("r"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no bearer");
        assertThat(http.calls).isEmpty();
    }

    @Test
    void maintenanceIsAskedForOneRepositoryByName() {
        Sent http = new Sent();

        new MaintenanceApi(http, "http://prod-qits-maintenance-goservice:8080", () -> "t")
                .repository("qits-idp-service");

        assertThat(http.calls).containsExactly("GET http://prod-qits-maintenance-goservice:8080"
                + "/maintenance/api/repositories/qits-idp-service");
        assertThat(http.headers.getFirst()).containsEntry("Authorization", "Bearer t");
    }
}

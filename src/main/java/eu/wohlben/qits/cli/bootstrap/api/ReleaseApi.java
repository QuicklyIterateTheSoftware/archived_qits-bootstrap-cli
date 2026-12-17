package eu.wohlben.qits.cli.bootstrap.api;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

/**
 * qits-release: the service that turns a branch into a release request, builds it, tags it,
 * deploys it and merges it to main (qits-4061).
 * <p>
 * The bootstrap asks it three things: to open a request for one branch, to show one request, and
 * to list a repository's requests. It presents its own bearer, which holds {@code qits:system}.
 */
public class ReleaseApi {

    private final Http http;
    private final Supplier<String> base;
    private final Supplier<String> bearer;

    /** @param releaseUrl scheme, host and port with no path */
    public ReleaseApi(Http http, String releaseUrl, Supplier<String> bearer) {
        this(http, () -> releaseUrl, bearer);
    }

    /** @param releaseUrl where to dial, asked per call — see {@link EdgeAddresses#route} */
    public ReleaseApi(Http http, Supplier<String> releaseUrl, Supplier<String> bearer) {
        this.http = http;
        this.base = releaseUrl;
        this.bearer = bearer;
    }

    /** Where the next call goes. */
    public String base() {
        String url = base.get();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private Map<String, String> headers() {
        String token = bearer.get();
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("no bearer to present to qits-release — every call "
                    + "here needs the bootstrap's own machine token, and none was minted");
        }
        return Map.of("Authorization", "Bearer " + token);
    }

    private String repository(String repoId) {
        return base() + "/release/api/repositories/" + encode(repoId) + "/release-requests";
    }

    /**
     * Opens a request for {@code branch}: {@code POST .../release-requests}. The answer is
     * {@code {"request": {…}, "placement": {"outcome": …}}}. A branch already in an open request
     * answers that request with the outcome {@code PRESENT}. A 409 with the code
     * {@code NO_SHORT_SLUG} means the git host has not given the repository a short slug yet.
     */
    public Http.Response open(String repoId, String branch) {
        return http.postJson(repository(repoId), Json.object("branch", branch), headers());
    }

    /** One request, by its id or its qualified id. */
    public Http.Response request(String repoId, String requestId) {
        return http.get(repository(repoId) + "/" + encode(requestId), headers());
    }

    /** Every request of one repository, open and closed: {@code {"requests": [...]}}. */
    public Http.Response requests(String repoId) {
        return http.get(repository(repoId) + "?state=all", headers());
    }

    private static String encode(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

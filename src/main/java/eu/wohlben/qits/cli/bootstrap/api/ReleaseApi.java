package eu.wohlben.qits.cli.bootstrap.api;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

/**
 * qits-release: the service that turns a branch into a release request, builds it, tags it,
 * deploys it and merges it to main (qits-4061).
 * <p>
 * The bootstrap asks it to open a request for one branch, to show one request, to rerun a failed
 * phase of one, and to list a repository's requests; and it settles the platform's Android signing key through the four
 * signing-key doors (qits-2397). It presents its own bearer, which holds {@code qits:system}.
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

    /** The phases of a request that can run again, as qits-release names them. */
    public enum Rerun {
        /** The build and the tests of its fold. */
        QA,
        /** The release: the version, the tag and what it publishes. */
        PUBLISH,
        /** The wait for its deployment. */
        DEPLOY
    }

    /**
     * {@code rerunReleasePipelinePhase}: one phase of a request again. 200 with the request, which may still show its old state; a 409 is a phase
     * that cannot run again right now, with the reason.
     */
    public Http.Response rerun(String repoId, String requestId, Rerun phase) {
        return http.post(repository(repoId) + "/" + encode(requestId) + "/pipeline/" + phase
                + "/rerun", headers());
    }

    /** Every request of one repository, open and closed: {@code {"requests": [...]}}. */
    public Http.Response requests(String repoId) {
        return http.get(repository(repoId) + "?state=all", headers());
    }

    private String androidKey() {
        return base() + "/release/api/signing-keys/android";
    }

    /** {@code getSigningKey}: the stored key's fingerprint and source; 404 when none is stored. */
    public Http.Response signingKey() {
        return http.get(androidKey(), headers());
    }

    /** {@code createSigningKey}: make the key; 201, or 409 {@code signing-key-exists}. */
    public Http.Response createSigningKey() {
        return http.post(androidKey(), headers());
    }

    /**
     * {@code importSigningKey}: store this PKCS#12 keystore, given in base64. 201 when none was stored, 200 when the
     * same key is, 409 {@code signing-key-differs} naming both fingerprints otherwise.
     */
    public Http.Response importSigningKey(String keystoreBase64, String password) {
        return http.putJson(androidKey() + "/keystore", Json.object(
                "keystore", keystoreBase64, "password", password), headers());
    }

    /**
     * {@code exportSigningKey}: the keystore (base64), its password, alias and fingerprint.
     * {@code confirm} is the stored fingerprint; that is the confirmation.
     */
    public Http.Response exportSigningKey(String confirm) {
        return http.postJson(androidKey() + "/export", Json.object("confirm", confirm), headers());
    }

    private static String encode(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

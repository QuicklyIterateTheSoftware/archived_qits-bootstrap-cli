package eu.wohlben.qits.cli.bootstrap.api;

import java.util.Map;
import java.util.function.Supplier;

/**
 * qits-githost: the platform's git smart-HTTP host, and since the byte-plane split a service of its
 * own rather than a set of routes inside the artifacts store. It was never an artifact — it only
 * shared the blob storage — and every one of its consumers is an environment service, so it is one
 * too.
 * <p>
 * <b>The lifecycle surface is unchanged and that is deliberate</b>: the same idempotent
 * {@code PUT /git/<repoId>} with {@code {"defaultBranch": "main"}}, answering 201 when the call
 * created the repository and 200 when one was already there. Only the host and the prefix moved —
 * {@code <env>-qits-githost:8080/git} where it was {@code qits-platform-artifacts:8080/artifacts/git}.
 * <p>
 * The lifecycle endpoints are machine-only. Callers supply a short-lived bearer addressed to this
 * git host; this small HTTP facade deliberately does not mint or cache it.
 * <p>
 * <b>The repository REGISTRY is the git host's too now</b> (epic qits-3368): the
 * {@code (projectId, repoName) -> storage id} table that makes {@code /git/<projectId>/<repoName>}
 * resolve used to be qits-projects' alias table, pushed here as a copy. The deployed qits-projects
 * no longer serves its adopt and by-name routes, and the git host serves both under its own API
 * segment, {@code /githost/api}. So {@link #adoptRepository} and {@link #repositoryByName} go
 * there, with the bootstrap's own platform bearer read per call — the {@code qits:system} it
 * carries is what the adopt route asks for.
 */
public class GitHostApi {

    private final Http http;
    private final String base;
    /** {@code /githost}: the service's own segment, which carries its API and its health. */
    private final String apiBase;
    /** The bootstrap's platform bearer for the registry routes, read per call. */
    private final Supplier<String> bearer;

    /**
     * @param gitHostUrl the wire protocol's base, {@code …/git}
     * @param gitHostApiUrl the service's own segment, {@code …/githost}
     * @param bearer the bootstrap's platform token, asked per call because it is refreshed
     */
    public GitHostApi(Http http, String gitHostUrl, String gitHostApiUrl, Supplier<String> bearer) {
        this.http = http;
        this.base = gitHostUrl;
        this.apiBase = gitHostApiUrl;
        this.bearer = bearer;
    }

    public String base() {
        return base;
    }

    /**
     * Readiness at the service's own non-application root path, which is {@code /githost} and not
     * the {@code /git} the wire protocol answers on. Both prefixes are served directly by the git host, so a
     * caller reaches both; only this program has to know they are two.
     */
    public Http.Response health() {
        return http.get(apiBase + "/q/health/ready", Map.of());
    }

    /**
     * Creates a repository. Idempotent by design: 201 when this call created it, 200 when one was
     * already there — which is what makes the phase rerun-safe.
     */
    public Http.Response createRepository(String repoId, String bearer) {
        return http.putJson(base + "/" + repoId, Json.object("defaultBranch", "main"), authorization(bearer));
    }

    /**
     * <b>The INTERNAL, id-addressed url</b> — {@code /git/<storage id>}, the address of the store
     * and not of a repository anyone may hold.
     * <p>
     * It stays because ONE caller legitimately has nothing else: the lifecycle {@code PUT} above,
     * which creates the bare a name is then registered as an alias for. That is the bootstrap's own
     * window and it is a few seconds wide — the pairing is handed over immediately, and every PUSH
     * this run makes addresses {@link #gitUrl(String, String)} instead. The deployed git host closes
     * this scheme to everything but qits-projects' own client
     * ({@code qits.githost.storage-client}).
     */
    public String gitUrl(String repoId) {
        return base + "/" + repoId;
    }

    /**
     * <b>The PUBLIC clone and push url</b> — {@code /git/<projectId>/<repoName>}, as reached from
     * qits-net. The one address CI, the daemons, a deploy push and a person ever hold.
     * <p>
     * The git host keeps {@code (projectId, repoName) -> repository} in its own registry, so this
     * url answers as soon as {@link #adoptRepository} has registered the repository.
     * {@code projectId} is qits-projects' project id, a minted uuid.
     */
    public String gitUrl(String projectId, String repoName) {
        return base + "/" + projectId + "/" + repoName;
    }

    /**
     * Registers a bare this run created as a repository of {@code projectId}, under {@code name}.
     * Idempotent on the storage id: an id the git host already holds answers 200 with the row it
     * found, so a rerun costs one request per repository and changes nothing.
     * <p>
     * <b>No backup url is sent, on purpose.</b> The git host refuses an absolute backup url while
     * it holds no wrapper row with a backup url of its own to check it against
     * ({@code 400 backup-url-refused}), and on a fresh seed it holds none. Its own wrapper
     * reconcile derives each repository's backup target from {@code ../<name>.git} later and says
     * so with {@code SYNC_TARGET_UPDATED}, which is the same value this run would have written.
     *
     * @param projectId qits-projects' project id, a minted uuid
     * @param repositoryId the storage id — what {@code PUT /git/<id>} created
     * @param name the public coordinate, the {@code <repoName>} half of the clone url
     */
    public Http.Response adoptRepository(String projectId, String repositoryId, String name) {
        return http.postJson(apiBase + "/api/projects/" + projectId + "/repositories/adopt",
                Json.object("repositoryId", repositoryId, "name", name),
                authorization(bearer.get()));
    }

    /**
     * What a name resolves to, asked of the git host's own registry — the table every
     * {@code /git/<project>/<repoName>} is resolved through — so a 200 here is proof that the
     * public url serves, rather than an inference from a row this run wrote. Answers
     * {@code {"repositoryId": …, "repository": {…}}}, or 404 for a name nothing holds.
     * <p>
     * Addressed by the project's SLUG: that is the spelling the route resolves, the same one the
     * public clone url carries.
     */
    public Http.Response repositoryByName(String projectSlug, String name) {
        return http.get(apiBase + "/api/projects/" + projectSlug + "/repositories/" + name,
                authorization(bearer.get()));
    }

    private static Map<String, String> authorization(String bearer) {
        if (bearer == null || bearer.isBlank() || bearer.indexOf('\r') >= 0 || bearer.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("A qits-githost bearer is required");
        }
        return Map.of("Authorization", "Bearer " + bearer);
    }
}

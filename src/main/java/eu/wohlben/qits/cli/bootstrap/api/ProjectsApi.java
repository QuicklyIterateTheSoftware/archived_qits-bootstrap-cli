package eu.wohlben.qits.cli.bootstrap.api;

import java.util.Map;
import java.util.function.Supplier;

/**
 * qits-projects: the service that holds the platform's projects.
 * <p>
 * <b>This run asks it three things</b>: whether it is ready, which projects it holds
 * ({@link #projects()}) — the {@code qits} project's id and slug, which every platform
 * repository is registered under — and, on a fresh platform, to create that project
 * ({@link #createProject}). The repositories themselves are no longer this service's: the
 * registry that makes {@code /git/<projectId>/<repoName>} resolve is the git host's (epic
 * qits-3368), and the adopt and by-name calls go there ({@link GitHostApi}).
 * <p>
 * <b>The identity is the bootstrap's own bearer</b> and nothing else — the way this program talks
 * to the deployer's and ci's own authorized APIs. Owner ruling 2026-10-18: no forwarded
 * {@code X-Qits-User}/{@code X-Qits-Roles} pair beside it, and no pair as a fallback when there is
 * no bearer to present — the call fails closed instead. Because it carries nothing the edge strips,
 * it goes where every other bearer call goes: the service's alias during a bootstrap, and
 * {@code https://projects.qits.<domain>} once the edge is ready ({@link EdgeAddresses}).
 */
public class ProjectsApi {

    private final Http http;
    /** Asked per call: the alias, or a PUBLIC application's name once the edge proved it — {@link EdgeAddresses}. */
    private final Supplier<String> base;
    /** The bootstrap's own bearer, read per call — see {@link #headers()}. */
    private final Supplier<String> bearer;

    /**
     * @param projectsUrl scheme, host and port with no path
     * @param bearer the bootstrap's own machine token, minted against the platform-wide audience
     */
    public ProjectsApi(Http http, String projectsUrl, Supplier<String> bearer) {
        this(http, () -> projectsUrl, bearer);
    }

    /** @param projectsUrl where to dial, asked per call — see {@link EdgeAddresses#route} */
    public ProjectsApi(Http http, Supplier<String> projectsUrl, Supplier<String> bearer) {
        this.http = http;
        this.base = projectsUrl;
        this.bearer = bearer;
    }

    /** Where the next call goes: asked fresh, so the edge latch takes effect on it. */
    public String base() {
        String url = base.get();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /**
     * What every call here presents: the bootstrap's own bearer.
     *
     * @throws IllegalStateException when there is none to present
     */
    private Map<String, String> headers() {
        String token = bearer.get();
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("no bearer to present to qits-projects — every call "
                    + "here needs the bootstrap's own machine token, and none was minted");
        }
        return Map.of("Authorization", "Bearer " + token);
    }

    /**
     * Readiness at this service's own non-application root path — {@code /projects/q}, not the bare
     * {@code /q} a prefix-routing edge could never reach.
     */
    public Http.Response health() {
        return http.get(base() + "/projects/q/health/ready", headers());
    }

    /** Every project this service holds. The bootstrap wants exactly one of them, by name. */
    public Http.Response projects() {
        return http.get(base() + "/projects/api/projects", headers());
    }

    /**
     * Creates a project, {@code POST /projects/api/projects}. The service creates the project's
     * wrapper repository ({@code <slug>-<slug>}) at the git host in the same call and announces
     * {@code ProjectCreated}. It answers {@code {"project": {…}, "wrapper": {…}}}.
     * <p>
     * The service requires a dns record for every new project: the domain the project resolves
     * through, its type ({@code A}, {@code AAAA} or {@code CNAME}) and its value.
     */
    public Http.Response createProject(String name, String slug, String description,
            String dnsDomain, String dnsType, String dnsValue) {
        String dns = Json.object("domain", dnsDomain, "type", dnsType, "value", dnsValue);
        return http.postJson(base() + "/projects/api/projects",
                Json.object("name", name, "slug", slug, "description", description,
                        "dns", Json.verbatim(dns)),
                headers());
    }
}

package eu.wohlben.qits.cli.bootstrap.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * qits-deployments: the environments it owns and the deployment rows it records. One
 * component now — the merge-back of qits-cd and qits-serviceregistry — so an environment write is
 * a row here rather than a proxied call to a second service.
 * <p>
 * Every route sits under {@code /deployments/api}, which is what the edge projects verbatim; the
 * base this is built with carries the segment and nothing repeats it. It was
 * {@code /platform-deployments/api} until the platform tier the word named was retired; the
 * service still reroutes that spelling internally, with a WARN per hit, but the base below is the
 * only place it would have to be said and there is no reason for it to say the old one.
 */
public class PdApi {

    private final Http http;
    /** Asked per call: the alias, or a PUBLIC application's name once the edge proved it — {@link EdgeAddresses}. */
    private final Supplier<String> base;
    /** The bootstrap's own bearer, read per call — see {@link #headers()}. */
    private final Supplier<String> bearer;

    /**
     * @param bearer the bootstrap's own machine token, minted against the platform-wide audience.
     *               Owner ruling 2026-10-18: every call here presents it alone — no forwarded
     *               identity pair, and no pair as a fallback when there is none to present.
     */
    public PdApi(Http http, String platformDeploymentsUrl, Supplier<String> bearer) {
        this(http, () -> platformDeploymentsUrl, bearer);
    }

    /** @param platformDeploymentsUrl where to dial, asked per call — see {@link EdgeAddresses#route} */
    public PdApi(Http http, Supplier<String> platformDeploymentsUrl, Supplier<String> bearer) {
        this.http = http;
        this.base = platformDeploymentsUrl;
        this.bearer = bearer;
    }

    /** Where this call goes: asked fresh, so the edge latch takes effect on the next one. */
    private String base() {
        return base.get();
    }

    /**
     * What every call here presents: the bootstrap's own bearer.
     *
     * @throws IllegalStateException when there is none to present
     */
    private Map<String, String> headers() {
        String token = bearer.get();
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("no bearer to present to qits-deployments — every "
                    + "call here needs the bootstrap's own machine token, and none was minted");
        }
        return Map.of("Authorization", "Bearer " + token);
    }

    public Http.Response health() {
        return http.get(base() + "/q/health/ready", headers());
    }

    public boolean ready() {
        return health().ok();
    }

    /**
     * Whether there is an environment with this name. The name is all a caller needs: the deployer
     * takes it wherever it takes an environment's id (from 2026.1222.185525 on).
     */
    public boolean hasEnvironment(String name) {
        return environments().stream()
                .anyMatch(environment -> name.equals(Json.text(environment, "name")));
    }

    /**
     * The environment the platform plane deploys from, if one is designated. Exactly one row
     * carries the flag — the deployer holds that, by moving it rather than setting it.
     * <p>
     * The bootstrap asks so it can REFUSE rather than rename. A platform whose environment is
     * called something else is not this one under a new name: every running container holds
     * {@code <old>-qits-*} aliases and the recorded idp secrets are keyed by the old name, so a
     * rename would leave the platform answering to two at once.
     */
    public Optional<JsonNode> platformEnvironment() {
        return environments().stream()
                .filter(environment -> environment.path("platform").asBoolean(false))
                .findFirst();
    }

    /**
     * Every environment.
     *
     * @throws IllegalStateException when the deployer does not list them, or lists one without a
     *     name: read as "there is none", either would have the caller create one
     */
    private List<JsonNode> environments() {
        List<JsonNode> environments = listed(http.get(base() + "/api/environments", headers()),
                "environments");
        if (environments.stream().anyMatch(row -> Json.text(row, "name").isBlank())) {
            throw new IllegalStateException("the deployer listed an environment without a name");
        }
        return environments;
    }

    /** The rows of a listing's answer; an answer that holds no such list is an error, not "none". */
    private static List<JsonNode> listed(Http.Response response, String field) {
        JsonNode rows = Json.parse(response.body()).path(field);
        if (!response.ok() || !rows.isArray()) {
            throw new IllegalStateException("the deployer did not list its " + field + ": "
                    + response.describe());
        }
        List<JsonNode> list = new ArrayList<>();
        rows.forEach(list::add);
        return list;
    }

    /**
     * The standing environment, created as THE PLATFORM ENVIRONMENT. That flag is the whole of what
     * makes it deploy anything: the deployer's entry tier is the one row carrying it, and an
     * environment created without it is a row nothing is ever deployed into.
     * <p>
     * <b>It carries no branch, and one must never be sent again.</b> The column is gone —
     * {@code pd_environment} lost it, and the create and update requests lost the field with it —
     * because a deployment is entered by a {@code SoftwareRelease} rather than matched against a
     * ref. An older sender's {@code branch} is ignored by the deserializer rather than refused,
     * which is exactly why sending one would be invisible: the boot would look green and the value
     * would mean nothing.
     */
    public Http.Response createEnvironment(String name, String network) {
        return http.postJson(base() + "/api/environments",
                Json.object("name", name, "network", network,
                        "platform", Json.verbatim("true")),
                headers());
    }

    /**
     * RECONCILE, NEVER RECREATE. A DELETE tears down every container of the environment, which
     * here is the whole platform, the deployer included.
     */
    public Http.Response patchEnvironment(String environment, String json) {
        return http.patchJson(base() + "/api/environments/" + environment, json, headers());
    }

    /**
     * <b>{@code POST /deployments/api/events/software-released}: the manual door.</b> One released
     * version of one application, entered exactly as the deployer's bus subscriber enters a
     * {@code SoftwareRelease} — except that this door is not collapsed to the newest version, so
     * naming a version that already has a request is a second deployment of it rather than
     * nothing. That is what makes it the door for putting a SEED image live under its release tag,
     * and again for replacing it with the release run's own image of the same version.
     * <p>
     * {@code projectSlug} and {@code repoName} are the repository's public address: with both, the
     * deployer reads the spec name-addressed at the tag. The field is called {@code projectId} and
     * takes the slug, as a {@code SoftwareRelease} carries it. {@code qits:system} and a machine token —
     * the bootstrap's own client holds that role. 202 whether or not anything deploys.
     */
    public Http.Response softwareReleased(String repoId, String projectSlug, String repoName,
                                          String application, String version) {
        List<String> fields = new ArrayList<>(List.of("repoId", repoId));
        if (projectSlug != null && !projectSlug.isBlank()) {
            fields.addAll(List.of("projectId", projectSlug));
        }
        fields.addAll(List.of("repoName", repoName, "application", application,
                "version", version));
        return http.postJson(base() + "/api/events/software-released",
                Json.object(fields.toArray(new String[0])), headers());
    }

    /**
     * <b>{@code PUT /deployments/api/settings/{application}/{environment}/{key}}: one row of the
     * settings store</b>, which is where every deployment takes its environment from. An upsert,
     * so a rerun writes the same row again and changes nothing. {@code qits:admin} or
     * {@code qits:system} — the bootstrap's own client holds the second. The answer echoes the row
     * with a secret's value null; nothing here reads it.
     */
    public Http.Response putSetting(String application, String environment, String key,
                                    String value, boolean secret) {
        return http.putJson(base() + "/api/settings/" + application + "/" + environment + "/" + key,
                Json.object("value", value, "secret", Json.verbatim(String.valueOf(secret))),
                headers());
    }

    /**
     * One plain row's value, or empty when there is no such row. A secret's value is never answered.
     *
     * @throws IllegalStateException when the deployer does not list the rows
     */
    public Optional<String> setting(String application, String environment, String key) {
        Http.Response response = http.get(base() + "/api/settings?application=" + application
                + "&environment=" + environment, headers());
        if (!response.ok()) {
            throw new IllegalStateException("the deployer did not list the settings of "
                    + application + ": " + response.describe());
        }
        for (JsonNode row : Json.parse(response.body()).path("settings")) {
            if (key.equals(Json.text(row, "key"))) {
                return Optional.of(Json.text(row, "value"));
            }
        }
        return Optional.empty();
    }

    /** Removes one row: the next deployment of the application starts without it. */
    public Http.Response deleteSetting(String application, String environment, String key) {
        return http.delete(base() + "/api/settings/" + application + "/" + environment + "/" + key,
                headers());
    }

    /**
     * The newest deployment row of an application in an environment, which is asked for by its name.
     *
     * @throws IllegalStateException when the deployer does not list the deployments
     */
    public Optional<JsonNode> newestDeployment(String environment, String applicationName) {
        return deployment(environment, applicationName, null);
    }

    /**
     * The row that is live, which an attempt that failed after it leaves ACTIVE.
     *
     * @throws IllegalStateException when the deployer does not list the deployments
     */
    public Optional<JsonNode> activeDeployment(String environment, String applicationName) {
        return deployment(environment, applicationName, "ACTIVE");
    }

    /** The newest row in {@code status}, or in any when that is null. The listing is newest first. */
    private Optional<JsonNode> deployment(String environment, String applicationName,
                                          String status) {
        for (JsonNode deployment : listed(http.get(base() + "/api/deployments?environmentId="
                + environment, headers()), "deployments")) {
            if (applicationName.equals(Json.text(deployment, "applicationName"))
                    && (status == null || status.equals(Json.text(deployment, "status")))) {
                return Optional.of(deployment);
            }
        }
        return Optional.empty();
    }
}

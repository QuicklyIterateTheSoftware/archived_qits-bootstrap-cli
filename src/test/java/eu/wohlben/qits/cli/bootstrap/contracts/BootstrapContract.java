package eu.wohlben.qits.cli.bootstrap.contracts;

import au.com.dius.pact.consumer.dsl.DslPart;
import au.com.dius.pact.consumer.dsl.Matchers;
import au.com.dius.pact.consumer.dsl.PactDslJsonArray;
import au.com.dius.pact.consumer.dsl.PactDslJsonBody;
import au.com.dius.pact.consumer.dsl.PactBuilder;
import au.com.dius.pact.core.model.PactSpecVersion;
import au.com.dius.pact.core.model.V4Pact;
import au.com.dius.pact.core.support.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.cli.bootstrap.api.ArtifactsApi;
import eu.wohlben.qits.cli.bootstrap.api.BootstrapPublishCredential;
import eu.wohlben.qits.cli.bootstrap.api.CertificatesApi;
import eu.wohlben.qits.cli.bootstrap.api.EventsApi;
import eu.wohlben.qits.cli.bootstrap.api.GitHostApi;
import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.api.IdpApi;
import eu.wohlben.qits.cli.bootstrap.api.MaintenanceApi;
import eu.wohlben.qits.cli.bootstrap.api.PdApi;
import eu.wohlben.qits.cli.bootstrap.api.ProjectsApi;
import eu.wohlben.qits.cli.bootstrap.api.ReleaseApi;
import eu.wohlben.qits.cli.bootstrap.api.ServiceClientsApi;
import eu.wohlben.qits.cli.bootstrap.api.SystemApi;
import eu.wohlben.qits.cli.bootstrap.phases.PhaseReads;
import eu.wohlben.qits.cli.bootstrap.ui.EventFeedReads;
import eu.wohlben.qits.cli.bootstrap.workstation.TokenClient;
import eu.wohlben.qits.cli.bootstrap.workstation.WorkstationCredential;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>Every REST call the bootstrap makes to a qits service, and what it reads from each answer</b>
 * (qits-1149) — the one table {@code BootstrapConsumerPactTest} (each row against a pact mock
 * server) and {@code BootstrapPactFileTest} (the committed {@code pacts/qits-bootstrap-cli_*.json})
 * are built from. {@code BootstrapCallGuardTest} holds the table to the code: every request an API
 * class can make is a row here, or a named exclusion there.
 * <p>
 * <b>One row per (trigger, call).</b> A row names the provider state its answer comes from, the
 * request the bootstrap sends, the status it expects and the JSON paths its code reads. The answer
 * itself is never written here: it is the provider's recording of that state, cut down to the read
 * paths by {@link ReadBody}. A row that reads nothing is status-only.
 * <p>
 * <b>The request is the bootstrap's, and it must be the one the provider recorded.</b> A pact
 * matches a request body exactly, so a row is live only when its method, path, query and body are
 * what the provider's recording of that state was sent, every {@code {param}} filled from the
 * state's frozen params. A value the bootstrap takes as input (a runner's slots, a network name)
 * is passed the recorded one; a value it fixes itself (a field it always sends, a page size) has to
 * be what was recorded.
 * <p>
 * <b>The one header compared is {@code Authorization}, and only where the recording carries
 * one.</b> A door that judges its caller (qits-idp's, all of them) is recorded with the state's
 * caller credential as {@code {authorization}}; a row against it sends that header as a
 * provider-state generator, so the provider's verification presents the credential its state
 * honours, and the row's own call is configured with the pair the state's header encodes — what
 * the bootstrap puts on the wire is then exactly what the state answers. A request sent without it
 * is an honest 401, never the recorded answer, so a missing header is a difference like any other
 * and keeps the row out of the pact. A literal is the bootstrap's own fixed value — the auth-plane
 * probes' junk bearer — and is sent as itself. Where the recording carries none, the identity a
 * provider's own test runs as is the provider's business.
 * <p>
 * <b>A row the provider has not recorded is PENDING</b>, not dropped — no such (state, operation)
 * yet, or one recorded with another request. Its request, state and reads are written down, it is
 * left out of the pact file, and its test is skipped naming what it needs: the row's {@code needs},
 * and for a recorded-but-different request, the difference. The moment the provider's golden
 * masters on the class path record it, the row becomes part of the pact — and the committed file,
 * compared byte for byte, has to be rewritten on purpose ({@code -Dgolden.update=true}).
 */
final class BootstrapContract {

    /** The consumer, as every pact names it: the repository. */
    static final String CONSUMER = "qits-bootstrap-cli";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A provider: its repository (what a pact is named by) and its application (the index's). */
    record Provider(String repository, String application) {
        GoldenMasters recordings() {
            return GoldenMasters.of(application);
        }
    }

    static final Provider PROJECTS = new Provider("qits-projects-goservice", "qits-projects");
    static final Provider EVENTS = new Provider("qits-events-service", "qits-events");
    static final Provider RELEASE = new Provider("qits-release-service", "qits-release");
    static final Provider MAINTENANCE =
            new Provider("qits-maintenance-service", "qits-maintenance");
    static final Provider DEPLOYMENTS = new Provider("qits-deployments-goservice", "qits-deployments");
    static final Provider IDP = new Provider("qits-idp-service", "qits-idp");
    static final Provider GITHOST = new Provider("qits-githost-goservice", "qits-githost");
    static final Provider ARTIFACTS = new Provider("qits-artifacts-goservice", "qits-artifacts");
    static final Provider SYSTEM = new Provider("qits-system-goservice", "qits-system");

    static final Provider CERTIFICATES =
            new Provider("qits-certificates-service", "qits-certificates");

    static final List<Provider> PROVIDERS = List.of(PROJECTS, EVENTS, RELEASE, MAINTENANCE, DEPLOYMENTS, IDP,
            GITHOST, ARTIFACTS, SYSTEM, CERTIFICATES);

    /**
     * What a row against a door that judges its caller sends: the credential the provider's state
     * names as its {@code authorization} param, as a provider-state generator.
     */
    static final Map<String, String> CALLER = Map.of("Authorization", "{authorization}");

    /** The fingerprint qits-release's signing-key states record (qits-2397). */
    static final String SIGNING_KEY_SHA256 = "02:FE:EF:64:91:37:29:1D:6A:12:4C:FD:8D:1A:0E:D9:FC:00"
            + ":0D:B8:C6:13:61:04:07:A3:20:37:F3:77:59:18";

    /** What the auth-plane probes in {@code seed-health} present: a bearer no idp issued. */
    static final Map<String, String> JUNK_BEARER = PhaseReads.PROBE_BEARER;

    /** The {@code qits-trigger} reference: the command, and the phase of it that makes the call. */
    record Trigger(String command) {
        static Trigger phase(String phase) {
            return new Trigger("qits-bootstrap bootstrap: " + phase);
        }

        Map<String, String> reference() {
            Map<String, String> ref = new LinkedHashMap<>();
            ref.put("kind", "command");
            ref.put("app", CONSUMER);
            ref.put("command", command);
            return ref;
        }
    }

    /**
     * What the bootstrap sends. {@code path}, query values and {@code body} may name a state param
     * as {@code {name}}. {@code body} is a JSON text when {@code contentType} is JSON, any other
     * text otherwise, and null for a body-less request; {@code recordedBody} says the body is DATA
     * the bootstrap passes along — a binary, a properties file — and is the recording's own.
     */
    record Request(String method, String path, Map<String, String> query,
                   Map<String, String> headers, String body, String contentType,
                   boolean recordedBody) {

        static final String JSON = "application/json";

        static Request get(String path, String... query) {
            return new Request("GET", path, pairs(query), Map.of(), null, null, false);
        }

        static Request head(String path) {
            return new Request("HEAD", path, Map.of(), Map.of(), null, null, false);
        }

        static Request delete(String path) {
            return new Request("DELETE", path, Map.of(), Map.of(), null, null, false);
        }

        /** A POST with no body at all — {@code Http.post}. */
        static Request post(String path) {
            return new Request("POST", path, Map.of(), Map.of(), null, null, false);
        }

        static Request json(String method, String path, String body) {
            return new Request(method, path, Map.of(), Map.of(), body, JSON, false);
        }

        static Request text(String method, String path, String body, String contentType,
                            String... query) {
            return new Request(method, path, pairs(query), Map.of(), body, contentType, false);
        }

        /** A request whose body is data the bootstrap carries: the recording's, byte for byte. */
        static Request data(String method, String path, String contentType, String... query) {
            return new Request(method, path, pairs(query), Map.of(), null, contentType, true);
        }

        Request with(Map<String, String> headers) {
            return new Request(method, path, query, headers, body, contentType, recordedBody);
        }

        /** This request under the state's caller credential, {@code Authorization: {authorization}}. */
        Request asCaller() {
            return with(CALLER);
        }

        /** The {@code Authorization} this request sends, or null. */
        String authorization() {
            return headers.entrySet().stream()
                    .filter(e -> "authorization".equalsIgnoreCase(e.getKey()))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
        }

        private static Map<String, String> pairs(String... keysAndValues) {
            Map<String, String> map = new LinkedHashMap<>();
            for (int i = 0; i + 1 < keysAndValues.length; i += 2) {
                map.put(keysAndValues[i], keysAndValues[i + 1]);
            }
            return map;
        }
    }

    /**
     * The bootstrap's own code against the mock server, asserting what it made of the answer.
     * {@code op} is the recording the row is bound to, for a row that sends its body.
     */
    @FunctionalInterface
    interface Call {
        void run(String baseUrl, Map<String, String> params, JsonNode recorded,
                 GoldenMasters.Operation op) throws Exception;
    }

    /**
     * One row.
     *
     * @param reads the JSON paths the bootstrap reads from the answer; empty is status-only
     * @param needs what the provider's recording of {@code state} must hold — said for every row,
     *     because a row that is live today goes pending the day the recording moves
     */
    record Case(Provider provider, Trigger trigger, String state, String operationId,
                Request request, int status, List<String> reads, Call call, String needs) {

        String description() {
            return trigger.command() + ": " + operationId;
        }

        /** Whether the provider's golden masters record this row's request and answer. */
        boolean recorded() {
            return provider.recordings().holds(state, operationId) && difference() == null;
        }

        /**
         * How the row's request differs from the one the provider recorded in {@code state}, or
         * null when they are the same request. Only for a recorded (state, operation).
         */
        String difference() {
            GoldenMasters recordings = provider.recordings();
            GoldenMasters.Operation op = recordings.operation(state, operationId);
            Map<String, String> params = recordings.params(state);
            List<String> differences = new ArrayList<>();
            if (op.status() != status) {
                differences.add("status " + op.status() + ", not " + status);
            }
            if (!op.method().equals(request.method())) {
                differences.add("method " + op.method() + ", not " + request.method());
            }
            if (!op.path().equals(request.path())) {
                differences.add("path " + op.path() + ", not " + request.path());
            }
            Map<String, List<String>> recordedQuery = new TreeMap<>();
            op.query().forEach((k, v) -> recordedQuery.put(k,
                    v.stream().map(value -> fill(value, params)).toList()));
            Map<String, List<String>> sentQuery = new TreeMap<>();
            request.query().forEach((k, v) -> sentQuery.put(k, List.of(fill(v, params))));
            if (!recordedQuery.equals(sentQuery)) {
                differences.add("query " + recordedQuery + ", not " + sentQuery);
            }
            String body = bodyDifference(op, params);
            if (body != null) {
                differences.add(body);
            }
            String authorization = authorizationDifference(op);
            if (authorization != null) {
                differences.add(authorization);
            }
            return differences.isEmpty() ? null : String.join("; ", differences);
        }

        /**
         * Whether the row sends the {@code Authorization} the recording was sent: none where it was
         * sent none, the same {@code {param}} where it names one, and any literal of the
         * bootstrap's own (a probe's junk bearer) against a recorded one.
         */
        private String authorizationDifference(GoldenMasters.Operation op) {
            String recorded = op.authorization();
            String sent = request.authorization();
            if (recorded == null) {
                return sent == null ? null : "no Authorization header, not " + sent;
            }
            if (sent == null) {
                return "header Authorization " + recorded + ", not none";
            }
            boolean templated = PARAM.matcher(recorded).find();
            boolean sentTemplated = PARAM.matcher(sent).find();
            return !sentTemplated || (templated && recorded.equals(sent)) ? null
                    : "header Authorization " + recorded + ", not " + sent;
        }

        private String bodyDifference(GoldenMasters.Operation op, Map<String, String> params) {
            JsonNode recorded = op.body();
            if (request.recordedBody()) {
                return recorded != null && recorded.isTextual()
                        && sameType(op.contentType(), request.contentType()) ? null
                        : "body " + recorded + " (" + op.contentType() + "), not data of "
                                + request.contentType();
            }
            if (recorded == null) {
                return request.body() == null ? null
                        : "no body, not " + fill(request.body(), params);
            }
            if (request.body() == null) {
                return "body " + recorded + ", not none";
            }
            if (recorded.isTextual()) {
                String expected = fill(recorded.asText(), params);
                String sent = fill(request.body(), params);
                boolean same = isForm(request.contentType())
                        ? form(expected).equals(form(sent)) : expected.equals(sent);
                return same && sameType(op.contentType(), request.contentType()) ? null
                        : "body '" + expected + "' (" + op.contentType() + "), not '" + sent
                                + "' (" + request.contentType() + ")";
            }
            try {
                JsonNode expected = MAPPER.readTree(fill(MAPPER.writeValueAsString(recorded),
                        params));
                JsonNode sent = Request.JSON.equals(request.contentType())
                        ? MAPPER.readTree(fill(request.body(), params)) : null;
                return expected.equals(sent) ? null
                        : "body " + expected + ", not " + (sent == null ? request.body() : sent);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** Why this row is not in the pact yet. */
        String pendingReason() {
            String why = provider.recordings().holds(state, operationId)
                    ? provider.application() + " recorded " + operationId + " in '" + state
                            + "' with " + difference()
                    : provider.repository() + " records no " + operationId + " in '" + state + "'";
            return why + " — needs: " + needs;
        }
    }

    // --- the rows ---------------------------------------------------------------------------------

    private static final String MANIFEST = "/v2/{name}/manifests/{tag}";

    private static final String MAVEN_JAR =
            "/artifacts/maven/maven/{groupPath}/{artifact}/{version}/{artifact}-{version}.jar";

    static final List<Case> CASES = List.of(
            // qits-projects ---------------------------------------------------------------------
            new Case(PROJECTS, Trigger.phase("qits-project"), "a project exists", "listProjects",
                    Request.get("/projects/api/projects"), 200,
                    List.of("$.entries[*].project.id", "$.entries[*].project.name",
                            "$.entries[*].project.slug"),
                    (base, params, recorded, op) -> {
                        Http.Response listing = projects(base).projects();
                        assertThat(listing.ok()).isTrue();
                        JsonNode project = recorded.path("entries").path(0).path("project");
                        boolean qits = "qits".equals(project.path("name").asText())
                                || "qits".equals(project.path("slug").asText());
                        assertThat(PhaseReads.qitsProjectId(listing))
                                .isEqualTo(qits ? Optional.of(project.path("id").asText())
                                        : Optional.empty());
                    }, "a listing of entries[*].project with id, name and slug"),
            // THE GO SERVICE HAS NO SELF-SEED (qits-3398): on a fresh platform qits-project
            // creates the qits project, its dns record a CNAME of the project's domain to the node.
            new Case(PROJECTS, Trigger.phase("qits-project"), "no qits project exists",
                    "createProject",
                    Request.json("POST", "/projects/api/projects",
                            "{\"name\":\"qits\",\"slug\":\"qits\",\"description\":\""
                                    + PhaseReads.projectCreate("example.test")[0] + "\","
                                    + "\"dns\":{\"domain\":\"{dnsDomain}\",\"type\":\"CNAME\","
                                    + "\"value\":\"{dnsValue}\"}}"),
                    200, List.of("$.project.id", "$.project.slug"),
                    (base, params, recorded, op) -> {
                        String[] create = PhaseReads.projectCreate("example.test");
                        assertThat(create[2]).isEqualTo(params.get("dnsDomain"));
                        assertThat(create[3]).isEqualTo(params.get("dnsValue"));
                        Http.Response created = projects(base).createProject("qits", "qits",
                                create[0], params.get("dnsDomain"), create[1],
                                params.get("dnsValue"));
                        assertThat(created.status()).isEqualTo(200);
                        assertThat(PhaseReads.createdProject(created)).hasValueSatisfying(
                                project -> assertThat(project).containsExactly(
                                        recorded.path("project").path("id").asText(),
                                        recorded.path("project").path("slug").asText()));
                    },
                    "params dnsDomain and dnsValue; the create answers 200 with"
                            + " {project: {id, slug}}"),
            new Case(PROJECTS, Trigger.phase("environment"), "a project exists", "listProjects",
                    Request.get("/projects/api/projects"), 200,
                    List.of("$.entries[*].project.slug"), projectSlugs(),
                    "a listing of entries[*].project.slug"),
            new Case(PROJECTS, Trigger.phase("summary"), "a project exists", "listProjects",
                    Request.get("/projects/api/projects"), 200,
                    List.of("$.entries[*].project.slug"), projectSlugs(),
                    "a listing of entries[*].project.slug"),

            // qits-events -----------------------------------------------------------------------
            new Case(EVENTS, Trigger.phase("event feed, the head"), "the newest event",
                    "listEvents", Request.get("/events/api/events", "order", "desc", "limit", "1"),
                    200, List.of("$.events[*].id", "$.events[*].occurredAt"),
                    (base, params, recorded, op) -> {
                        JsonNode page = new EventsApi(new Http(), base + "/events")
                                .page(null, false, 1).orElseThrow();
                        assertThat(EventFeedReads.lastCursor(page)).contains(",");
                    }, "order=desc&limit=1 answering one event with id and occurredAt"),
            new Case(EVENTS, Trigger.phase("event feed"), "events to catch up on, fifty at a time",
                    "listEvents",
                    Request.get("/events/api/events", "order", "asc", "limit", "50",
                            "cursor", "{cursor}"),
                    200, List.of("$.events[*].id", "$.events[*].occurredAt", "$.events[*].name",
                            "$.events[*].payload", "$.events[*].description"),
                    (base, params, recorded, op) -> {
                        JsonNode page = new EventsApi(new Http(), base + "/events")
                                .page(params.get("cursor"), true, 50).orElseThrow();
                        assertThat(page.path("events")).isNotEmpty();
                        page.path("events").forEach(event ->
                                assertThat(EventFeedReads.line(event))
                                        .contains(event.path("name").asText()));
                        assertThat(EventFeedReads.lastCursor(page)).contains(",");
                    },
                    "the catch-up page at the feed's page size, order=asc&limit=50&cursor=…,"
                            + " answering events with id, occurredAt, name, payload, description"),

            // qits-release (qits-4061) ---------------------------------------------------------
            new Case(RELEASE, Trigger.phase("release-<repository>, deploy-<application>"),
                    "a repository with a branch to release", "createReleaseRequest",
                    Request.json("POST", "/release/api/repositories/{repoId}/release-requests",
                            "{\"branch\":\"ticket/qits-12\"}"),
                    200, List.of("$.request.id", "$.request.qualifiedId", "$.request.state",
                            "$.placement.outcome", "$.placement.detail"),
                    (base, params, recorded, op) -> {
                        Http.Response answer = release(base).open(params.get("repoId"),
                                "ticket/qits-12");
                        assertThat(answer.status()).isEqualTo(200);
                        JsonNode body = MAPPER.readTree(answer.body());
                        assertThat(body.path("request").path("id").asText()).isNotBlank();
                        assertThat(body.path("placement").path("outcome").asText())
                                .isEqualTo(recorded.path("placement").path("outcome").asText());
                    },
                    "param repoId; {\"branch\":\"ticket/qits-12\"} answers the request opened"
                            + " and its placement outcome"),
            new Case(RELEASE, Trigger.phase("release-<repository>, deploy-<application> (no short slug yet)"),
                    "a repository without a short slug", "createReleaseRequest",
                    Request.json("POST", "/release/api/repositories/{repoId}/release-requests",
                            "{\"branch\":\"ticket/qits-12\"}"),
                    409, List.of("$.code"),
                    (base, params, recorded, op) -> {
                        Http.Response answer = release(base).open(params.get("repoId"),
                                "ticket/qits-12");
                        assertThat(answer.status()).isEqualTo(409);
                        assertThat(MAPPER.readTree(answer.body()).path("code").asText())
                                .isEqualTo("NO_SHORT_SLUG");
                    },
                    "param repoId; a repository with no short slug answers 409 code NO_SHORT_SLUG"),
            new Case(RELEASE, Trigger.phase("release-<repository>, deploy-<application> (a rerun)"),
                    "a project with a finalized release request", "listRepositoryReleaseRequests",
                    Request.get("/release/api/repositories/{repoId}/release-requests",
                            "state", "all"),
                    200, List.of("$.requests[*].state", "$.requests[*].sources[*].name"),
                    (base, params, recorded, op) -> {
                        JsonNode requests = MAPPER.readTree(release(base)
                                .requests(params.get("repoId")).body()).path("requests");
                        // The mock answers one request merged from the recorded ones.
                        assertThat(requests).isNotEmpty().allMatch(r ->
                                !r.path("state").asText().isBlank()
                                        && PhaseReads.carries(r, "main"));
                    },
                    "param repoId, state=all; a FINALIZED request whose sources name main"),
            new Case(RELEASE, Trigger.phase("release-<repository>, deploy-<application> (the wait)"),
                    "a released request whose deploy is held for a ticket", "getReleaseRequest",
                    Request.get("/release/api/repositories/{repoId}/release-requests/{requestId}"),
                    200, List.of("$.request.state", "$.request.qualifiedId", "$.request.retryable",
                            "$.request.deployHold", "$.request.deployHoldBy",
                            "$.request.deployHoldReason"),
                    (base, params, recorded, op) -> {
                        String[] verdict = PhaseReads.requestVerdict(release(base)
                                .request(params.get("repoId"), params.get("requestId")));
                        assertThat(verdict[0]).isNull();
                        assertThat(verdict[1]).contains("deploy is held by");
                    },
                    "params repoId, requestId; a RELEASED request with deployHold, its holder and"
                            + " reason"),
            new Case(RELEASE, Trigger.phase("release-<repository>, deploy-<application> (the wait, a stop)"),
                    "a mirrored release request whose build failed", "getReleaseRequest",
                    Request.get("/release/api/repositories/{repoId}/release-requests/{requestId}"),
                    200, List.of("$.request.state", "$.request.qualifiedId", "$.request.detail"),
                    (base, params, recorded, op) -> {
                        String[] verdict = PhaseReads.requestVerdict(release(base)
                                .request(params.get("repoId"), params.get("requestId")));
                        assertThat(verdict[1]).contains(" is REJECTED: ");
                    },
                    "params repoId, requestId; a REJECTED request with its detail"),

            // Rerun once when an earlier run left the request failed (qits-4849).
            new Case(RELEASE, Trigger.phase("release-<repository>, deploy-<application> (a failed request found)"),
                    "a mirrored release request whose build failed", "rerunReleasePipelinePhase",
                    Request.post("/release/api/repositories/{repoId}/release-requests/{requestId}"
                            + "/pipeline/QA/rerun"),
                    200, List.of("$.request.state", "$.request.updatedAt",
                            "$.request.buildVerdict.updatedAt", "$.request.buildVerdict.stepRunId"),
                    (base, params, recorded, op) -> {
                        Http.Response answer = release(base).rerun(params.get("repoId"),
                                params.get("requestId"), ReleaseApi.Rerun.QA);
                        assertThat(answer.status()).isEqualTo(200);
                        // The old rejection still stands in the answer: the phase waits it out.
                        assertThat(PhaseReads.rerunPhase(answer)).isEqualTo(ReleaseApi.Rerun.QA);
                    },
                    "params repoId, requestId; a QA rerun of a REJECTED request answers 200 with it"),
            new Case(RELEASE, Trigger.phase("release-<repository>, deploy-<application> (a rerun refused)"),
                    "a folded release request with two branches", "rerunReleasePipelinePhase",
                    Request.post("/release/api/repositories/{repoId}/release-requests/{requestId}"
                            + "/pipeline/PUBLISH/rerun"),
                    409, List.of(),
                    (base, params, recorded, op) -> assertThat(release(base).rerun(
                            params.get("repoId"), params.get("requestId"), ReleaseApi.Rerun.PUBLISH).status())
                            .isEqualTo(409),
                    "params repoId, requestId; a phase that cannot run again now answers 409"),

            // qits-release, the Android signing key (qits-2397) -----------------------------------
            new Case(RELEASE, Trigger.phase("android-signing-key (new, a key is stored)"),
                    "a generated android signing key", "getSigningKey",
                    Request.get("/release/api/signing-keys/android"),
                    200, List.of("$.certificateSha256"),
                    (base, params, recorded, op) -> {
                        Http.Response answer = release(base).signingKey();
                        assertThat(answer.status()).isEqualTo(200);
                        assertThat(MAPPER.readTree(answer.body()).path("certificateSha256")
                                .asText()).contains(":");
                    },
                    "a stored key answers 200 with its certificateSha256"),
            new Case(RELEASE, Trigger.phase("android-signing-key (new, none stored)"),
                    "no signing key", "getSigningKey",
                    Request.get("/release/api/signing-keys/android"),
                    404, List.of(),
                    (base, params, recorded, op) -> assertThat(release(base).signingKey().status())
                            .isEqualTo(404),
                    "no stored key answers 404"),
            new Case(RELEASE, Trigger.phase("android-signing-key (new, none stored)"),
                    "no signing key", "createSigningKey",
                    Request.post("/release/api/signing-keys/android"),
                    201, List.of("$.certificateSha256"),
                    (base, params, recorded, op) -> {
                        Http.Response answer = release(base).createSigningKey();
                        assertThat(answer.status()).isEqualTo(201);
                        assertThat(MAPPER.readTree(answer.body()).path("certificateSha256")
                                .asText()).contains(":");
                    },
                    "the body-less POST answers 201 with the made key's certificateSha256"),
            new Case(RELEASE, Trigger.phase("android-signing-key (new, made meanwhile)"),
                    "a generated android signing key", "createSigningKey",
                    Request.post("/release/api/signing-keys/android"),
                    409, List.of(),
                    (base, params, recorded, op) -> assertThat(release(base).createSigningKey()
                            .status()).isEqualTo(409),
                    "a stored key answers the body-less POST 409 signing-key-exists"),
            new Case(RELEASE, Trigger.phase("android-signing-key (new, the export)"),
                    "a generated android signing key", "exportSigningKey",
                    Request.json("POST", "/release/api/signing-keys/android/export",
                            "{\"confirm\":\"" + SIGNING_KEY_SHA256 + "\"}"),
                    200, List.of("$.keystore", "$.password"),
                    (base, params, recorded, op) -> {
                        Http.Response answer = release(base).exportSigningKey(SIGNING_KEY_SHA256);
                        assertThat(answer.status()).isEqualTo(200);
                        JsonNode body = MAPPER.readTree(answer.body());
                        assertThat(java.util.Base64.getDecoder().decode(
                                body.path("keystore").asText())).isNotEmpty();
                        assertThat(body.path("password").asText()).isNotBlank();
                    },
                    "{\"confirm\": <the stored certificateSha256>} answers the keystore (base64)"
                            + " and its password"),
            new Case(RELEASE, Trigger.phase("android-signing-key (a keystore path)"),
                    "no signing key", "importSigningKey",
                    Request.json("PUT", "/release/api/signing-keys/android/keystore",
                            recordedJson(RELEASE, "no signing key", "importSigningKey")),
                    201, List.of("$.certificateSha256"),
                    (base, params, recorded, op) -> {
                        Http.Response answer = release(base).importSigningKey(
                                op.body().path("keystore").asText(),
                                op.body().path("password").asText());
                        assertThat(answer.status()).isEqualTo(201);
                        assertThat(MAPPER.readTree(answer.body()).path("certificateSha256")
                                .asText()).contains(":");
                    },
                    "{keystore (base64), password} of a PKCS#12 keystore answers 201 with its"
                            + " certificateSha256"),

            // qits-maintenance (qits-4061) -----------------------------------------------------
            new Case(MAINTENANCE, Trigger.phase("release-<repository>, deploy-<application> (the maintenance wait)"),
                    "a repository with pins and bumps", "getRepository",
                    Request.get("/maintenance/api/repositories/{repoName}"),
                    200, List.of("$.pins[*].ecosystem", "$.pins[*].name", "$.pins[*].latest"),
                    (base, params, recorded, op) -> {
                        // The mock answers one pin, valued from the first recorded one.
                        Http.Response answer = maintenance(base).repository(params.get("repoName"));
                        JsonNode pin = MAPPER.readTree(answer.body()).path("pins").path(0);
                        String latest = pin.path("latest").asText("");
                        assertThat(PhaseReads.maintenanceLatest(answer,
                                pin.path("ecosystem").asText().toUpperCase(java.util.Locale.ROOT),
                                pin.path("name").asText()))
                                .isEqualTo(latest.isBlank() ? null : latest);
                        assertThat(PhaseReads.maintenanceLatest(answer, "MAVEN",
                                "eu.wohlben.qits:not-pinned")).isNull();
                    },
                    "param repoName; pins with ecosystem, name and latest, one of them"
                            + " eu.wohlben.qits:qits-eventstream at latest 2026.821.3"),
            new Case(MAINTENANCE, Trigger.phase("release-<repository>, deploy-<application> (the maintenance wait, not scanned yet)"),
                    "no such repository", "getRepository",
                    Request.get("/maintenance/api/repositories/{repoName}"), 404, List.of(),
                    (base, params, recorded, op) -> assertThat(maintenance(base)
                            .repository(params.get("repoName")).status()).isEqualTo(404),
                    "param repoName; a repository not in the inventory answers 404"),

            // qits-certificates -----------------------------------------------------------------
            new Case(CERTIFICATES, Trigger.phase("certificate-ready"),
                    "a public certificate is held", "getPublicCertificateStatus",
                    Request.get("/certificates/api/public-certificate/status").asCaller(), 200,
                    List.of("$.serial", "$.names[*]", "$.notAfter", "$.staging", "$.temporary"),
                    (base, params, recorded, op) -> {
                        JsonNode held = MAPPER.readTree(new CertificatesApi(new Http(),
                                base + "/certificates",
                                () -> params.get("authorization").substring("Bearer ".length()))
                                .publicCertificateStatus().body());
                        assertThat(PhaseReads.certificateLacks(held,
                                List.of(held.path("names").path(0).asText()))).isNull();
                        assertThat(PhaseReads.certificateLacks(held, List.of("x.other.test")))
                                .contains("x.other.test");
                    },
                    "param authorization; a trusted certificate with its names and its end"),

            // qits-deployments ------------------------------------------------------------------
            new Case(DEPLOYMENTS, Trigger.phase("seed-health"), "the machine gate is on",
                    "softwareReleased",
                    Request.json("POST", "/deployments/api/events/software-released", "{}")
                            .with(JUNK_BEARER),
                    401, List.of(),
                    (base, params, recorded, op) -> assertThat(new Http().postJson(
                            base + "/deployments/api/events/software-released", "{}",
                            JUNK_BEARER).status()).isEqualTo(401),
                    "the OIDC gate on, so {} under a bearer no idp issued answers 401"),
            new Case(DEPLOYMENTS, Trigger.phase("environment"), "the platform environment exists",
                    "listEnvironments", Request.get("/deployments/api/environments"), 200,
                    List.of("$.environments[*].name", "$.environments[*].platform"),
                    (base, params, recorded, op) -> {
                        PdApi pd = pd(base);
                        assertThat(pd.hasEnvironment(params.get("environmentName"))).isTrue();
                        assertThat(pd.platformEnvironment()).isPresent();
                    },
                    "param environmentName; one environment, platform true"),
            new Case(DEPLOYMENTS, Trigger.phase("environment"), "no environment of the name",
                    "createEnvironment",
                    Request.json("POST", "/deployments/api/environments",
                            "{\"name\":\"{environmentName}\",\"network\":\"{network}\","
                                    + "\"platform\":true}"),
                    201, List.of(),
                    (base, params, recorded, op) -> assertThat(pd(base).createEnvironment(
                            params.get("environmentName"), params.get("network")).status())
                            .isEqualTo(201),
                    "params environmentName and network; the create answers 201"),
            new Case(DEPLOYMENTS, Trigger.phase("environment"),
                    "an environment asked for by its name", "updateEnvironment",
                    Request.json("PATCH", "/deployments/api/environments/{environmentName}",
                            "{\"platform\":true}"),
                    200, List.of(),
                    (base, params, recorded, op) -> assertThat(pd(base).patchEnvironment(
                            params.get("environmentName"), "{\"platform\":true}").ok()).isTrue(),
                    "param environmentName; the PATCH {platform: true} answers 200"),
            new Case(DEPLOYMENTS, Trigger.phase("seed-deploy-<application>"),
                    "a released version of a deployable repository", "softwareReleased",
                    Request.json("POST", "/deployments/api/events/software-released",
                            "{\"repoId\":\"{repoId}\",\"projectId\":\"{projectId}\","
                                    + "\"repoName\":\"{repoName}\",\"application\":\"{application}\","
                                    + "\"version\":\"{version}\"}"),
                    202, List.of(),
                    (base, params, recorded, op) -> assertThat(pd(base).softwareReleased(
                            params.get("repoId"), params.get("projectId"), params.get("repoName"),
                            params.get("application"), params.get("version")).status())
                            .isEqualTo(202),
                    "the software-released door answers 202"),
            // The door is an upsert, so the recorded overwrite of an existing key is the same
            // request the bootstrap sends for a new one. The value is the provider's example.
            new Case(DEPLOYMENTS, Trigger.phase("deployment-settings"),
                    "an application with settings in an environment", "putSetting",
                    Request.json("PUT",
                            "/deployments/api/settings/{application}/{environment}/{key}",
                            "{\"value\":\"debug\",\"secret\":false}"),
                    200, List.of(),
                    (base, params, recorded, op) -> assertThat(pd(base).putSetting(
                            params.get("application"), params.get("environment"),
                            params.get("key"), "debug", false).ok()).isTrue(),
                    "params application, environment and key; the upsert of a plain setting"
                            + " answers 200"),
            new Case(DEPLOYMENTS, Trigger.phase("deployment-settings, bumps-on"),
                    "an application with settings in an environment", "listSettings",
                    Request.get("/deployments/api/settings", "application", "{application}",
                            "environment", "{environment}"),
                    200, List.of("$.settings[*].key", "$.settings[*].value"),
                    (base, params, recorded, op) -> assertThat(pd(base).setting(
                            params.get("application"), params.get("environment"),
                            "API_TOKEN")).isPresent(),
                    "params application and environment; the listing's first row is the secret"
                            + " API_TOKEN"),
            new Case(DEPLOYMENTS, Trigger.phase("bumps-on"),
                    "an application with settings in an environment", "deleteSetting",
                    Request.delete("/deployments/api/settings/{application}/{environment}/{key}"),
                    204, List.of(),
                    (base, params, recorded, op) -> assertThat(pd(base).deleteSetting(
                            params.get("application"), params.get("environment"),
                            params.get("key")).status()).isEqualTo(204),
                    "params application, environment and key; the delete answers 204"),
            new Case(DEPLOYMENTS, Trigger.phase("deploy-<application>, seed-deploy-<application>"),
                    "the deployments of an environment asked for by its name", "listDeployments",
                    Request.get("/deployments/api/deployments", "environmentId",
                            "{environmentName}"),
                    200, List.of("$.deployments[*].id", "$.deployments[*].applicationName",
                            "$.deployments[*].status", "$.deployments[*].version",
                            "$.deployments[*].containerName", "$.deployments[*].detail"),
                    (base, params, recorded, op) -> assertThat(pd(base).newestDeployment(
                            params.get("environmentName"), params.get("applicationName")))
                            .isPresent(),
                    "params environmentName and applicationName; a deployment row of it with its"
                            + " status, version, containerName and detail"),

            // qits-idp --------------------------------------------------------------------------
            new Case(IDP, Trigger.phase("every phase that presents a machine token"),
                    "a service client calling its peers", "issueToken",
                    Request.text("POST", "/idp/token",
                            "grant_type=client_credentials&audience={audience}",
                            "application/x-www-form-urlencoded").asCaller(),
                    200, List.of("$.access_token", "$.expires_in"),
                    (base, params, recorded, op) -> {
                        String[] pair = callerPair(params);
                        assertThat(new IdpApi(new Http(), base + "/idp")
                                .minted(pair[0], pair[1], params.get("audience")).value())
                                .isNotBlank();
                    },
                    "the caller's Basic pair as param authorization; a client-credentials mint"
                            + " answering access_token and expires_in"),
            new Case(IDP, Trigger.phase("register-token"), "a service client with the system role",
                    "mintRegisterToken", Request.post("/idp/api/register-tokens").asCaller(),
                    201, List.of("$.token"),
                    (base, params, recorded, op) -> {
                        assertCallerIs(params, params.get("callerClientId"),
                                params.get("clientSecret"));
                        assertThat(eu.wohlben.qits.cli.bootstrap.api.Json.text(
                                eu.wohlben.qits.cli.bootstrap.api.Json.parse(
                                        new IdpApi(new Http(), base + "/idp").mintRegisterToken(
                                                params.get("callerClientId"),
                                                params.get("clientSecret")).body()), "token"))
                                .isNotBlank();
                    },
                    "params callerClientId and clientSecret, their Basic pair as authorization;"
                            + " the body-less mint answers 201 with {token}"),
            new Case(IDP, Trigger.phase("idp-clients"), "no service client with the given id",
                    "createServiceClient",
                    Request.json("POST", "/idp/api/service-clients", "{\"clientId\":\"{clientId}\"}")
                            .asCaller(),
                    201, List.of("$.secret"),
                    (base, params, recorded, op) -> assertThat(serviceClients(base, params)
                            .create(params.get("clientId")).ok()).isTrue(),
                    "param clientId, the caller's Basic pair as authorization; the create answers"
                            + " 201 with {secret}"),
            new Case(IDP, Trigger.phase("idp-clients"), "a database service client",
                    "createServiceClient",
                    Request.json("POST", "/idp/api/service-clients", "{\"clientId\":\"{clientId}\"}")
                            .asCaller(),
                    409, List.of(),
                    (base, params, recorded, op) -> assertThat(serviceClients(base, params)
                            .create(params.get("clientId")).conflict()).isTrue(),
                    "param clientId of an existing row, the caller's Basic pair as authorization;"
                            + " the create answers 409"),
            new Case(IDP, Trigger.phase("idp-clients"), "a database service client",
                    "rotateServiceClientSecret",
                    Request.post("/idp/api/service-clients/{clientId}/secret").asCaller(),
                    200, List.of("$.secret"),
                    (base, params, recorded, op) -> assertThat(serviceClients(base, params)
                            .rotate(params.get("clientId")).ok()).isTrue(),
                    "param clientId, the caller's Basic pair as authorization; the body-less"
                            + " rotation answers 200 with {secret}"),
            new Case(IDP, Trigger.phase("images-publish, daemon-publish (the publishing credential)"),
                    "a service client with the system role", "commissionClient",
                    Request.json("POST", "/idp/api/clients", "{\"contextKind\":\""
                            + BootstrapPublishCredential.CONTEXT_KIND
                            + "\",\"contextId\":\"dev\",\"gitRefs\":[]}").asCaller(),
                    201, List.of("$.clientId", "$.secret"),
                    (base, params, recorded, op) -> {
                        assertCallerIs(params, params.get("callerClientId"),
                                params.get("clientSecret"));
                        BootstrapPublishCredential credential = new BootstrapPublishCredential(
                                new Http(), new IdpApi(new Http(), base + "/idp"), base + "/idp",
                                params.get("callerClientId"), params.get("clientSecret"), "dev",
                                "qits-platform");
                        assertThat(credential.pair().clientId()).isNotBlank();
                    },
                    "the commission recorded for the bootstrap's own kind — {contextKind:"
                            + " bootstrap-publish, contextId: dev, gitRefs: []} — under params"
                            + " callerClientId and clientSecret, their Basic pair as authorization,"
                            + " answering 201 with clientId and secret"),
            // The DELETE is made as the commissioned credential ITSELF (BootstrapPublishCredential
            // .delete), so the state's caller must be that client's own pair — not the system-role
            // caller 'a commissioned client' is recorded under.
            new Case(IDP, Trigger.phase("publish-credential-release"),
                    "a commissioned client handing itself back", "decommissionClient",
                    Request.delete("/idp/api/clients/{clientId}").asCaller(),
                    204, List.of(),
                    (base, params, recorded, op) -> {
                        assertCallerIs(params, params.get("clientId"), params.get("clientSecret"));
                        assertThat(new Http().delete(
                                base + "/idp/api/clients/" + params.get("clientId"),
                                Map.of("Authorization", Http.basic(params.get("clientId"),
                                        params.get("clientSecret")))).ok()).isTrue();
                    },
                    "params clientId and clientSecret of a commissioned client, and authorization"
                            + " the Basic of THAT pair — the client's own, holding no platform role;"
                            + " the DELETE answers 204"),
            new Case(IDP, new Trigger("qits-bootstrap login"),
                    "an authorization code issued to the git client", "issueToken",
                    Request.text("POST", "/idp/token",
                            "grant_type=authorization_code&client_id={clientId}&code={code}"
                                    + "&redirect_uri={redirectUri}&code_verifier={codeVerifier}",
                            "application/x-www-form-urlencoded"),
                    200, List.of("$.access_token", "$.refresh_token"),
                    (base, params, recorded, op) -> {
                        assertThat(params.get("clientId")).isEqualTo(TokenClient.CLIENT_ID);
                        assertThat(new TokenClient().exchange(base + "/idp", params.get("code"),
                                params.get("redirectUri"), params.get("codeVerifier"))
                                .accessToken()).isNotBlank();
                    },
                    "a PKCE code for qits-git-workstation; the token answers access_token and"
                            + " refresh_token"),
            new Case(IDP, new Trigger("qits-bootstrap git-credential"), "a git session to refresh",
                    "issueToken",
                    Request.text("POST", "/idp/token",
                            "grant_type=refresh_token&client_id={clientId}"
                                    + "&refresh_token={refreshToken}&audience={audience}",
                            "application/x-www-form-urlencoded"),
                    200, List.of("$.access_token", "$.refresh_token"),
                    (base, params, recorded, op) -> {
                        assertThat(params.get("clientId")).isEqualTo(TokenClient.CLIENT_ID);
                        assertThat(new TokenClient().refresh(new WorkstationCredential(
                                base + "/idp", params.get("audience"), null,
                                params.get("refreshToken"))).accessToken()).isNotBlank();
                    },
                    "a qits-git-workstation refresh token; the token answers access_token and"
                            + " refresh_token"),

            // qits-githost ----------------------------------------------------------------------
            new Case(GITHOST, Trigger.phase("git-repos"), "no repository with the given id",
                    "createRepository",
                    Request.json("PUT", "/git/{repositoryId}", "{\"defaultBranch\":\"main\"}"),
                    201, List.of(),
                    (base, params, recorded, op) -> assertThat(githost(base).createRepository(
                            params.get("repositoryId"), "pact-bearer").status()).isEqualTo(201),
                    "param repositoryId; the lifecycle PUT creates the bare (201)"),
            new Case(GITHOST, Trigger.phase("git-repos"), "a repository exists", "createRepository",
                    Request.json("PUT", "/git/{repositoryId}", "{\"defaultBranch\":\"main\"}"),
                    200, List.of(),
                    (base, params, recorded, op) -> assertThat(githost(base).createRepository(
                            params.get("repositoryId"), "pact-bearer").status()).isEqualTo(200),
                    "param repositoryId; the lifecycle PUT finds the bare (200)"),
            // The registry is the git host's (epic qits-3368): the adopt carries no backup url — the
            // git host refuses an absolute one on a fresh seed and derives it in its own wrapper
            // reconcile. The bootstrap names the project by its slug in both. The adopt is recorded
            // with the state's project id, which the same parameter takes, so its row sends that
            // until the provider records it with the slug.
            new Case(GITHOST, Trigger.phase("git-repos"), "a project with a wrapper repository",
                    "adoptProjectRepository",
                    Request.json("POST", "/githost/api/projects/{projectId}/repositories/adopt",
                            "{\"repositoryId\":\"{adoptRepositoryId}\","
                                    + "\"name\":\"contract-adopted\"}"),
                    200, List.of(),
                    (base, params, recorded, op) -> assertThat(githost(base).adoptRepository(
                            params.get("projectId"), params.get("adoptRepositoryId"),
                            "contract-adopted").ok()).isTrue(),
                    "params projectId and adoptRepositoryId; the adopt {repositoryId, name} with no"
                            + " backup url answers 200"),
            new Case(GITHOST, Trigger.phase("git-repos"), "a project with repository rows",
                    "resolveRepositoryRecordName",
                    Request.get("/githost/api/projects/{projectSlug}/repositories/{repoName}"),
                    200, List.of("$.repository.id", "$.repository.name",
                            "$.repository.projectSlug"),
                    (base, params, recorded, op) -> assertThat(PhaseReads.registeredStorageId(
                            githost(base).repositoryByName(
                                    params.get("projectSlug"), params.get("repoName")),
                            params.get("projectSlug"), params.get("repoName")))
                            .contains(recorded.path("repository").path("id").asText()),
                    "params projectSlug and repoName; the by-name read answers the row under"
                            + " repository, with its id, name and projectSlug"),

            // qits-artifacts --------------------------------------------------------------------
            new Case(ARTIFACTS, Trigger.phase("daemon-publish"), "a daemon nothing has published",
                    "headDaemon", Request.head("/artifacts/daemons/{daemon}/{version}"), 404,
                    List.of(),
                    (base, params, recorded, op) -> assertThat(artifacts(base).daemonPublished(
                            params.get("daemon"), params.get("version"))).isFalse(),
                    "params daemon and version of a version the store does not hold (404)"),
            new Case(ARTIFACTS, Trigger.phase("daemon-publish"), "a daemon nothing has published",
                    "putDaemon",
                    Request.data("PUT", "/artifacts/daemons/{daemon}/{version}",
                            "application/octet-stream"),
                    201, List.of(),
                    (base, params, recorded, op) -> {
                        Path binary = Files.createTempFile("qits-ci-daemon", "");
                        Files.writeString(binary, op.body().asText());
                        assertThat(artifacts(base).publishDaemon(params.get("daemon"),
                                params.get("version"), binary, "Bearer pact").status())
                                .isEqualTo(201);
                    },
                    "params daemon and version; a qits:ci-run publish answers 201"),
            new Case(ARTIFACTS, Trigger.phase("images-publish"), "an image pushed under a tag",
                    "getImageManifest", Request.get(MANIFEST), 200, List.of(),
                    (base, params, recorded, op) -> assertThat(artifacts(base).imagePublished(
                            params.get("name"), params.get("tag"))).isTrue(),
                    "params name and tag of an image the store holds; the manifest GET answers"
                            + " 200"),
            new Case(ARTIFACTS, Trigger.phase("seed-images-publish"), "no image with the given name",
                    "getImageManifest", Request.get(MANIFEST), 404, List.of(),
                    (base, params, recorded, op) -> assertThat(artifacts(base).image(
                            params.get("name"), params.get("tag")).status()).isEqualTo(404),
                    "params name and tag of an image the store does not hold; the manifest GET"
                            + " answers 404 and nothing else"),
            new Case(ARTIFACTS, Trigger.phase("target-localhost"),
                    "an image pushed under a tag", "getImageManifest", Request.get(MANIFEST), 200,
                    List.of(),
                    (base, params, recorded, op) -> assertThat(artifacts(base).imagePublished(
                            params.get("name"), params.get("tag"))).isTrue(),
                    "params name and tag of an image the store holds; the manifest GET answers"
                            + " 200"),
            new Case(ARTIFACTS, Trigger.phase("release-<repository> (the packages held)"),
                    "an image pushed under a tag", "getImageManifest", Request.get(MANIFEST), 200,
                    List.of(),
                    (base, params, recorded, op) -> assertThat(artifacts(base).imagePublished(
                            params.get("name"), params.get("tag"))).isTrue(),
                    "params name and tag of an image the store holds; the manifest GET answers"
                            + " 200"),
            new Case(ARTIFACTS, Trigger.phase("release-<repository> (the packages held)"),
                    "an npm package published at a version", "headNpmTarball",
                    Request.head("/artifacts/npm/npm/{package}/-/{tarball}"), 200, List.of(),
                    (base, params, recorded, op) -> assertThat(artifacts(base).npmPublished(
                            params.get("package"), params.get("version"))).isTrue(),
                    "params package and version, tarball <package>-<version>.tgz; the HEAD"
                            + " answers 200"),
            new Case(ARTIFACTS, Trigger.phase("release-<repository> (the packages held)"),
                    "a maven jar published at a version", "getMavenFile",
                    Request.get(MAVEN_JAR), 200, List.of(),
                    (base, params, recorded, op) -> assertThat(artifacts(base).mavenPublished(
                            params.get("groupPath"), params.get("artifact"), params.get("version"),
                            "jar")).isTrue(),
                    "the JAR at the version — the bootstrap asks for .jar, never .pom — answering"
                            + " 200"),
            new Case(ARTIFACTS, Trigger.phase("publish-<artifact>"),
                    "no maven jar published at the version", "getMavenFile",
                    Request.get(MAVEN_JAR), 404, List.of(),
                    (base, params, recorded, op) -> assertThat(artifacts(base).mavenPublished(
                            params.get("groupPath"), params.get("artifact"), params.get("version"),
                            "jar")).isFalse(),
                    "the JAR at a version the store does not hold — .jar, never .pom — answering"
                            + " 404"),

            // qits-system ---------------------------------------------------------------------
            // The targets doors (qits-1535), which replaced qits-workspaces' runner doors.
            // The create sends the provider's recorded example values: the request's shape is the
            // contract, and the phase picks its own name, description and reservations.
            new Case(SYSTEM, Trigger.phase("target-localhost"), "no target", "createTarget",
                    Request.json("POST", "/system/api/targets",
                            "{\"name\":\"lab\",\"description\":\"the lab box\","
                                    + "\"reservations\":{\"workspace\":2,\"desk\":1}}"),
                    201, List.of("$.target.id", "$.registrationToken", "$.installLine"),
                    (base, params, recorded, op) -> {
                        JsonNode answer = eu.wohlben.qits.cli.bootstrap.api.Json.parse(
                                system(base).createTarget("lab", "the lab box", 2, 1).body());
                        assertThat(SystemApi.targetOf(answer).path("id").asText()).isNotBlank();
                        assertThat(SystemApi.registrationToken(answer)).isPresent();
                        assertThat(SystemApi.runnerUrl(answer.path("installLine").asText()))
                                .isPresent();
                    },
                    "a create answering 201 with {target: {id}, registrationToken, installLine}"
                            + " and the line names QITS_SYSTEM_RUNNER_URL"),
            new Case(SYSTEM, Trigger.phase("target-localhost"), "a declared target",
                    "listTargets", Request.get("/system/api/targets"), 200,
                    List.of("$[*].id", "$[*].name", "$[*].registered", "$[*].connected",
                            "$[*].lastSeenAt"),
                    (base, params, recorded, op) -> {
                        Http.Response listing = system(base).targets();
                        List<String> ids = new ArrayList<>();
                        SystemApi.targetsIn(listing).forEach(t -> ids.add(t.path("id").asText()));
                        List<String> expected = new ArrayList<>();
                        recorded.forEach(t -> expected.add(t.path("id").asText()));
                        assertThat(ids).containsExactlyElementsOf(expected);
                        assertThat(PhaseReads.targetClaim(listing)).isNotBlank();
                    },
                    "a bare array of targets with id, name, registered, connected and"
                            + " lastSeenAt"),
            new Case(SYSTEM, Trigger.phase("target-localhost"), "an unregistered runner",
                    "rotateTargetRegistrationToken",
                    Request.post("/system/api/targets/{runnerId}/registration-token"),
                    200, List.of("$.registrationToken", "$.installLine"),
                    (base, params, recorded, op) -> assertThat(SystemApi.registrationToken(
                            eu.wohlben.qits.cli.bootstrap.api.Json.parse(system(base)
                                    .rotateRegistrationToken(params.get("runnerId")).body())))
                            .isPresent(),
                    "param runnerId; the body-less rotation answers 200 with registrationToken"
                            + " and installLine"),
            // The provider records this patch on a target that offers some already; the phase
            // sends its own figure to one that offers none.
            new Case(SYSTEM, Trigger.phase("target-localhost"), "a target with a release lease",
                    "patchTarget",
                    Request.json("PATCH", "/system/api/targets/{targetId}",
                            "{\"releaseMemory\":9000}"),
                    200, List.of("$.releaseMemory.total"),
                    (base, params, recorded, op) -> assertThat(
                            system(base).offerReleaseMemory(params.get("targetId"), 9000).ok())
                            .isTrue(),
                    "param targetId; {releaseMemory} in MB answers 200"),
            new Case(SYSTEM, Trigger.phase("target-mirrors"), "a connected target",
                    "requestTargetHealthCheck",
                    Request.post("/system/api/targets/{targetId}/healthcheck"),
                    202, List.of("$.requestId"),
                    (base, params, recorded, op) -> assertThat(
                            system(base).requestHealthCheck(params.get("targetId")).body())
                            .contains("requestId"),
                    "param targetId; the body-less request answers 202 with a requestId"),
            new Case(SYSTEM, Trigger.phase("target-mirrors"), "a declared target",
                    "getTargetHealth", Request.get("/system/api/targets/{targetId}/health"), 200,
                    List.of("$.checks[*].name"),
                    (base, params, recorded, op) -> assertThat(PhaseReads.nodeMirror(
                            system(base).targetHealth(params.get("targetId")))).isNotBlank(),
                    "param targetId; the last health check, its checks by name"),
            // The recorded listing of a connected target; its leases do not matter to this read.
            new Case(SYSTEM, Trigger.phase("target-connected"), "a connected target with leases",
                    "listTargets", Request.get("/system/api/targets"), 200,
                    List.of("$[*].id", "$[*].name", "$[*].registered", "$[*].connected",
                            "$[*].quarantined", "$[*].quarantineReason"),
                    (base, params, recorded, op) -> {
                        // The provider's example target is named "lab", not the phase's
                        // localhost, so the row reads the fields the phase reads, by id.
                        List<JsonNode> rows = new ArrayList<>();
                        SystemApi.targetsIn(system(base).targets()).forEach(rows::add);
                        JsonNode target = rows.stream()
                                .filter(t -> params.get("targetId").equals(t.path("id").asText()))
                                .findFirst().orElseThrow();
                        assertThat(target.path("registered").asBoolean(false)).isTrue();
                        assertThat(target.path("connected").asBoolean(false)).isTrue();
                        assertThat(target.has("quarantined")).isTrue();
                    },
                    "param targetId; that target registered and connected, with its quarantine"
                            + " fields"),
            new Case(SYSTEM, Trigger.phase("target-connected"), "a declared target",
                    "greenlightTarget",
                    Request.post("/system/api/targets/{targetId}/greenlight"),
                    200, List.of(),
                    (base, params, recorded, op) -> assertThat(
                            system(base).greenlight(params.get("targetId")).ok()).isTrue(),
                    "param targetId; the body-less greenlight answers 200"));

    /** {@code environment} and {@code summary}: the slugs of a listing, as the phase reads them. */
    private static Call projectSlugs() {
        return (base, params, recorded, op) -> {
            List<String> slugs = PhaseReads.projectSlugs(projects(base).projects());
            List<String> expected = new ArrayList<>();
            recorded.path("entries").forEach(e -> expected.add(e.path("project").path("slug").asText()));
            assertThat(slugs).containsExactlyElementsOf(expected);
        };
    }

    // --- the clients, at the paths the rows spell -------------------------------------------------
    // One address per client, relative to a mock server's root, shared with BootstrapCallGuardTest
    // so that what the guard records is in the rows' own coordinates.

    /**
     * The JSON body a provider recorded for one (state, operation), for a row whose body is data
     * the bootstrap reads from a file — a keystore — and so cannot be spelled here. Until the
     * provider records it, a body no recording has, which keeps the row pending.
     */
    static String recordedJson(Provider provider, String state, String operationId) {
        GoldenMasters recordings = provider.recordings();
        if (!recordings.holds(state, operationId)) {
            return "{\"keystore\":\"\",\"password\":\"\"}";
        }
        JsonNode body = recordings.operation(state, operationId).body();
        return body == null ? "{}" : body.toString();
    }

    static ReleaseApi release(String base) {
        return new ReleaseApi(new Http(), () -> base, () -> "Bearer pact");
    }

    static MaintenanceApi maintenance(String base) {
        return new MaintenanceApi(new Http(), () -> base, () -> "Bearer pact");
    }

    static CertificatesApi certificates(String base) {
        return new CertificatesApi(new Http(), base + "/certificates", () -> "Bearer pact");
    }

    static PdApi pd(String base) {
        return new PdApi(new Http(), base + "/deployments", () -> "Bearer pact");
    }

    static ProjectsApi projects(String base) {
        return new ProjectsApi(new Http(), base, () -> "Bearer pact");
    }

    static GitHostApi githost(String base) {
        return new GitHostApi(new Http(), base + "/git", base + "/githost", () -> "pact-bearer");
    }

    static ArtifactsApi artifacts(String base) {
        return new ArtifactsApi(new Http(), base + "/artifacts", () -> "Bearer pact");
    }

    static SystemApi system(String base) {
        return new SystemApi(new Http(), base + "/system", () -> "Bearer pact");
    }

    static ServiceClientsApi serviceClients(String base) {
        return new ServiceClientsApi(new Http(), base + "/idp", "qits-bootstrap", "pact-secret");
    }

    /** The client, holding the pair the state's {@code authorization} encodes. */
    static ServiceClientsApi serviceClients(String base, Map<String, String> params) {
        String[] pair = callerPair(params);
        return new ServiceClientsApi(new Http(), base + "/idp", pair[0], pair[1]);
    }

    /** The client id and secret the state's {@code Basic} {@code authorization} param encodes. */
    static String[] callerPair(Map<String, String> params) {
        String header = params.get("authorization");
        assertThat(header).as("the state's authorization param").startsWith("Basic ");
        String decoded = new String(java.util.Base64.getDecoder().decode(
                header.substring("Basic ".length())), StandardCharsets.UTF_8);
        return decoded.split(":", 2);
    }

    /** The state's caller is the pair the row's call presents, so the header sent is the one bound. */
    private static void assertCallerIs(Map<String, String> params, String clientId,
                                       String secret) {
        assertThat(Http.basic(clientId, secret)).as("the pair the call presents")
                .isEqualTo(params.get("authorization"));
    }

    private BootstrapContract() {
    }

    // --- the pact ---------------------------------------------------------------------------------

    /** The rows a provider's recordings hold, in table order. */
    static List<Case> recorded(Provider provider) {
        return CASES.stream().filter(c -> c.provider().equals(provider) && c.recorded()).toList();
    }

    /** The pact of one provider's recorded rows. */
    static V4Pact pact(Provider provider) {
        return pact(provider, recorded(provider));
    }

    /** A pact holding only {@code cases}, all of one provider. */
    static V4Pact pact(Provider provider, List<Case> cases) {
        PactBuilder builder = new PactBuilder(CONSUMER, provider.repository(), PactSpecVersion.V4);
        for (Case c : cases) {
            if (!c.provider().equals(provider)) {
                throw new IllegalArgumentException(c.description() + " is not " + provider + "'s");
            }
            interaction(builder, c);
        }
        return builder.toPact();
    }

    private static final Pattern PARAM = Pattern.compile("\\{([A-Za-z0-9_]+)}");

    private static void interaction(PactBuilder builder, Case c) {
        GoldenMasters recordings = c.provider().recordings();
        GoldenMasters.Operation op = recordings.operation(c.state(), c.operationId());
        String difference = c.difference();
        if (difference != null) {
            throw new IllegalStateException(c.description() + ": " + c.provider().application()
                    + " recorded " + difference);
        }
        Map<String, String> params = recordings.params(c.state());
        DslPart body = c.reads().isEmpty() ? null
                : ReadBody.of(recordings.json(c.state(), c.operationId()), c.reads(), op);
        Map<String, Object> references = new LinkedHashMap<>();
        Map<String, String> call = new LinkedHashMap<>();
        call.put("app", c.provider().repository());
        call.put("operationId", c.operationId());
        references.put("qits-call", call);
        references.put("qits-trigger", c.trigger().reference());
        Request r = c.request();
        builder.expectsToReceiveHttpInteraction(c.description(), http -> {
            http.state(c.state(), new LinkedHashMap<String, Object>(params));
            http.withRequest(request -> {
                request.method(r.method());
                Object path = value(r.path(), params, c);
                if (path instanceof au.com.dius.pact.consumer.dsl.Matcher matcher) {
                    request.path(matcher);
                } else {
                    request.path((String) path);
                }
                r.query().forEach((k, v) -> request.queryParameter(k, value(v, params, c)));
                r.headers().forEach((k, v) -> request.header(k, value(v, params, c)));
                if (r.recordedBody()) {
                    request.body(op.body().asText(), r.contentType());
                } else if (r.body() != null && Request.JSON.equals(r.contentType())
                        && PARAM.matcher(r.body()).find()) {
                    request.body(jsonBody(r.body(), params, c));
                } else if (r.body() != null) {
                    request.body(filled(r.body(), params, c), r.contentType());
                }
                return request;
            });
            http.willRespondWith(response -> {
                response.status(op.status());
                if (body != null) {
                    response.header("Content-Type",
                            Matchers.regexp("application/json.*", "application/json"));
                    response.body(body);
                }
                return response;
            });
            // pact-jvm 4.6's DSL has no setter for an arbitrary comment group, but the V4 model's
            // comments map is mutable and written verbatim.
            http.getInteraction().getComments().put("references", Json.toJson(references));
            return http;
        });
    }

    /**
     * A path or query value: literal when it names no param, else a provider-state expression with
     * the state's frozen example. Never a generator for a constant — pact-jvm reads an expression
     * with no {@code ${…}} as a context key, and would send {@code null}.
     */
    private static Object value(String template, Map<String, String> params, Case c) {
        if (!PARAM.matcher(template).find()) {
            return template;
        }
        return Matchers.fromProviderState(template.replace("{", "${"),
                filled(template, params, c));
    }

    /**
     * A JSON request body whose {@code {param}} strings are provider-state expressions, the way a
     * path is: a provider's state may mint its ids afresh on every run (qits-idp's {@code a
     * database service client} does), and a body frozen at the recording's example then names a
     * row the provider never made. Everything else is the template's literal value.
     */
    private static DslPart jsonBody(String template, Map<String, String> params, Case c) {
        JsonNode body;
        try {
            body = MAPPER.readTree(template);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (!body.isObject()) {
            throw new IllegalStateException(c.description() + ": only an object body takes params");
        }
        PactDslJsonBody root = new PactDslJsonBody();
        jsonObject(root, body, params, c);
        return root;
    }

    private static void jsonObject(PactDslJsonBody target, JsonNode body,
                                   Map<String, String> params, Case c) {
        body.fields().forEachRemaining(field -> {
            String name = field.getKey();
            JsonNode value = field.getValue();
            if (value.isObject()) {
                PactDslJsonBody nested = target.object(name);
                jsonObject(nested, value, params, c);
                nested.closeObject();
            } else if (value.isArray()) {
                PactDslJsonArray nested = target.array(name);
                for (JsonNode element : value) {
                    if (element.isTextual() && PARAM.matcher(element.asText()).find()) {
                        nested.valueFromProviderState(element.asText().replace("{", "${"),
                                filled(element.asText(), params, c));
                    } else if (element.isTextual()) {
                        nested.stringValue(element.asText());
                    } else if (element.isNumber()) {
                        nested.numberValue(element.numberValue());
                    } else if (element.isBoolean()) {
                        nested.booleanValue(element.asBoolean());
                    } else {
                        throw new IllegalStateException(c.description() + ": " + name
                                + " holds an element a request body here never sends");
                    }
                }
                nested.closeArray();
            } else if (value.isNull()) {
                target.nullValue(name);
            } else if (value.isTextual() && PARAM.matcher(value.asText()).find()) {
                target.valueFromProviderState(name, value.asText().replace("{", "${"),
                        filled(value.asText(), params, c));
            } else if (value.isTextual()) {
                target.stringValue(name, value.asText());
            } else if (value.isNumber()) {
                target.numberValue(name, value.numberValue());
            } else if (value.isBoolean()) {
                target.booleanValue(name, value.asBoolean());
            }
        });
    }

    /** {@code template} with every {@code {param}} the state's frozen value; a missing one fails. */
    private static String filled(String template, Map<String, String> params, Case c) {
        Matcher m = PARAM.matcher(template);
        while (m.find()) {
            if (!params.containsKey(m.group(1))) {
                throw new IllegalStateException(c.description() + ": " + template + " names {"
                        + m.group(1) + "}, which state '" + c.state() + "' does not hold");
            }
        }
        return fill(template, params);
    }

    /** {@code template} with every {@code {param}} the state holds filled; any other kept as is. */
    static String fill(String template, Map<String, String> params) {
        Matcher m = PARAM.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = params.get(m.group(1));
            m.appendReplacement(out, Matcher.quoteReplacement(value == null ? m.group() : value));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static boolean isForm(String contentType) {
        return contentType != null && contentType.startsWith("application/x-www-form-urlencoded");
    }

    /** A form body as its pairs: the order a client writes them in is not part of the request. */
    private static Map<String, String> form(String body) {
        Map<String, String> pairs = new TreeMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            pairs.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return pairs;
    }

    /** The recording's content type and the row's, compared without parameters. */
    private static boolean sameType(String recorded, String sent) {
        String a = recorded == null ? "" : recorded.split(";")[0].trim();
        String b = sent == null ? "" : sent.split(";")[0].trim();
        return a.isEmpty() || a.equalsIgnoreCase(b);
    }
}

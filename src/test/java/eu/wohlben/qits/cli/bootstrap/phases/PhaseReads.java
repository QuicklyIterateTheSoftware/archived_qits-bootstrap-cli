package eu.wohlben.qits.cli.bootstrap.phases;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.cli.bootstrap.api.Http;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The phases' own readers of a platform answer, opened to the consumer pacts in
 * {@code eu.wohlben.qits.cli.bootstrap.contracts}. Test code only: the readers stay package-private
 * in the phases, and a pact row asserts what the phase itself would make of an answer rather than
 * a copy of that logic.
 */
public final class PhaseReads {

    /** The bearer {@code seed-health}'s auth-plane probes present: one no idp issued. */
    public static final Map<String, String> PROBE_BEARER = PipelinePhases.PROBE_BEARER;

    private PhaseReads() {
    }

    /** {@code release-*}: what the train makes of one read of a release request. */
    public static String[] requestVerdict(Http.Response answer) {
        PipelinePhases.RequestVerdict verdict =
                PipelinePhases.requestVerdict(
                        eu.wohlben.qits.cli.bootstrap.api.Json.parse(answer.body()).path("request"));
        return new String[] {verdict.version(), verdict.stop(), verdict.waiting()};
    }

    /** {@code release-*}: the phase the train reruns of a request found failed, or null. */
    public static eu.wohlben.qits.cli.bootstrap.api.ReleaseApi.Rerun rerunPhase(Http.Response answer) {
        return PipelinePhases.rerunPhase(
                eu.wohlben.qits.cli.bootstrap.api.Json.parse(answer.body()).path("request"));
    }

    /** {@code release-*}: whether a listed request carries the branch. */
    public static boolean carries(JsonNode request, String branch) {
        return PipelinePhases.carries(request, branch);
    }

    /** {@code release-*}: the {@code latest} qits-maintenance lists for a pin, as a calver. */
    public static String maintenanceLatest(Http.Response answer, String ecosystem, String name) {
        return PipelinePhases.latestOf(eu.wohlben.qits.cli.bootstrap.api.Json.parse(answer.body()),
                new eu.wohlben.qits.bootstrap.graph.Coordinate(
                        eu.wohlben.qits.bootstrap.graph.Ecosystem.valueOf(ecosystem), name));
    }

    /** {@code qits-project}: the {@code qits} project's id in a listing. */
    public static Optional<String> qitsProjectId(Http.Response listing) {
        return PipelinePhases.qitsProjectId(listing);
    }

    /** {@code environment} and {@code summary}: every project slug in a listing. */
    /** The id and slug of the project a create answer names (qits-3398). */
    public static Optional<String[]> createdProject(Http.Response answer) {
        return PipelinePhases.createdProject(answer)
                .map(project -> new String[] {project.id(), project.slug()});
    }

    /** The project the bootstrap creates: description, dns type, domain and value for a domain. */
    public static String[] projectCreate(String domain) {
        return new String[] {PipelinePhases.PROJECT_DESCRIPTION, PipelinePhases.PROJECT_DNS_TYPE,
                PipelinePhases.projectDnsDomain(domain), PipelinePhases.projectDnsValue(domain)};
    }

    public static List<String> projectSlugs(Http.Response listing) {
        return PipelinePhases.projectSlugs(listing);
    }

    /** {@code git-repos}: the storage id of the repository a by-name answer holds, if it holds one. */
    public static Optional<String> registeredStorageId(Http.Response answer, String projectSlug,
                                                       String repo) {
        return PipelinePhases.registeredStorageId(answer, projectSlug, repo);
    }

    /** {@code target-connected}: the same for qits-system's target listing. */
    public static JsonNode targetConnected(Http.Response listing, String id) {
        return PipelinePhases.targetConnection(listing, id).value();
    }

    /** {@code certificate-ready}: what the certificate held lacks, or null; a recording's never ends. */
    public static String certificateLacks(JsonNode status, List<String> names) {
        return PipelinePhases.certificateLacks(status, names, java.time.Instant.EPOCH);
    }

    /** {@code target-mirrors}: what a target's last health check says of its node mirror. */
    public static String nodeMirror(Http.Response health) {
        return PipelinePhases.nodeMirror(health, java.util.Set.of()).observed();
    }

    /** {@code target-localhost}: the decision a listing makes, with nothing recorded. */
    public static String targetClaim(Http.Response listing) {
        return PipelinePhases.targetDecision(
                eu.wohlben.qits.cli.bootstrap.api.SystemApi.targetsIn(listing), Optional.empty(),
                () -> "platform-host").claim().name();
    }
}

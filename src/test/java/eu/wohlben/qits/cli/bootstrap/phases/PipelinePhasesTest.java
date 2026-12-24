package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.api.ReleaseApi.Rerun;
import eu.wohlben.qits.cli.bootstrap.api.HetznerZone;
import eu.wohlben.qits.cli.bootstrap.api.Json;
import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.config.Acme;
import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.engine.Phase;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseContext;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseSkipped;
import eu.wohlben.qits.cli.bootstrap.engine.Waiter;
import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;
import eu.wohlben.qits.cli.bootstrap.platform.ComposeTemplate;
import eu.wohlben.qits.cli.bootstrap.platform.Docker;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner;
import eu.wohlben.qits.bootstrap.graph.Coordinate;
import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The two sentences these phases read machine output by. The phases that shell docker and git are
 * not unit-tested, but "is this container serving" and "did this push move anything" are pure
 * functions — and each of them decided a boot wrongly once.
 */
class PipelinePhasesTest {

    /** What the platform is made of, as the estate fixture declares it (qits-3). */
    private static final eu.wohlben.qits.cli.bootstrap.platform.Estate ESTATE =
            eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.estate();

    @Test
    void healthyServes() {
        assertThat(PipelinePhases.serving("Up 3 minutes (healthy)")).isTrue();
    }

    @Test
    void startingDoesNotServeYet() {
        assertThat(PipelinePhases.serving("Up 6 seconds (health: starting)")).isFalse();
    }

    @Test
    void unhealthyDoesNotServe() {
        assertThat(PipelinePhases.serving("Up 2 minutes (unhealthy)")).isFalse();
    }

    /** The one that reported qits-idp live while the deployer was failing it. */
    @Test
    void restartingDoesNotServe() {
        assertThat(PipelinePhases.serving("Restarting (1) 4 seconds ago")).isFalse();
    }

    /** No healthcheck, no verdict: being up is the whole test. */
    @Test
    void upWithoutAHealthcheckServes() {
        assertThat(PipelinePhases.serving("Up 11 seconds")).isTrue();
    }

    @Test
    void anythingNotUpDoesNotServe() {
        assertThat(PipelinePhases.serving("Exited (137) 2 seconds ago")).isFalse();
        assertThat(PipelinePhases.serving("Created")).isFalse();
        assertThat(PipelinePhases.serving("Dead")).isFalse();
    }

    /** git's own spelling — hyphens. The one the tenth proving run found unmatched. */
    @Test
    void gitsHyphenatedSpellingIsUpToDate() {
        assertThat(PipelinePhases.upToDate(push("Everything up-to-date"))).isTrue();
    }

    @Test
    void theSpacedSpellingIsUpToDateToo() {
        assertThat(PipelinePhases.upToDate(push("everything up to date"))).isTrue();
    }

    /** A push that moved a ref announced something, and both callers act on that. */
    @Test
    void aPushThatMovedARefIsNotUpToDate() {
        assertThat(PipelinePhases.upToDate(push(
                "To http://prod-qits-githost:8080/git/qits-eventstream",
                " * [new tag]   2026.812.101500 -> 2026.812.101500"))).isFalse();
    }

    /** git says it LAST, so a push whose captured head is full is read from the tail. */
    @Test
    void theTailIsReadAsWellAsTheHead() {
        ProcessResult tailOnly = new ProcessResult(0, List.of("counting objects"),
                List.of("Everything up-to-date"), false, true);
        assertThat(PipelinePhases.upToDate(tailOnly)).isTrue();
    }

    private static ProcessResult push(String... lines) {
        return new ProcessResult(0, List.of(lines), List.of(lines), false, false);
    }

    // --- what a deployment row says ----------------------------------------------------------------
    //
    // The wait itself needs a deployer, a ci and a docker, so what is tested is the sentence it
    // reads a row by: ACTIVE ends the wait as a success, every terminal word ends it as a warning,
    // and anything else keeps it going. The outcome's SHAPE is the warning — the wait notes an
    // outcome starting with ACTIVE and warns about the rest — so these assertions read it that way.

    @Test
    void anActiveRowEndsTheWaitWithItsContainer() {
        assertThat(PipelinePhases.deploymentVerdict("ACTIVE", "qits-pd-qits-ci-f325ef80", ""))
                .isEqualTo("ACTIVE qits-pd-qits-ci-f325ef80");
    }

    @Test
    void aFailedRowEndsTheWaitAsAWarning() {
        assertThat(PipelinePhases.deploymentVerdict("FAILED", "", "the container never got healthy"))
                .isEqualTo("DEPLOY FAILED: the container never got healthy")
                .doesNotStartWith("ACTIVE");
    }

    /**
     * The deployer's refined words, and the reason this list leads rather than follows: a status
     * this program does not know reads as "still working" and costs the wait its whole timeout.
     * A rolled-back deployment left the SERVICE serving, but not this commit — same warning.
     */
    @Test
    void theRefinedTerminalWordsEndTheWaitTheSameWay() {
        assertThat(PipelinePhases.deploymentVerdict("ROLLED_BACK", "", "restored the predecessor"))
                .isEqualTo("DEPLOY ROLLED_BACK: restored the predecessor")
                .doesNotStartWith("ACTIVE");
        assertThat(PipelinePhases.deploymentVerdict("SUPERSEDED", "", "a newer deployment took over"))
                .isEqualTo("DEPLOY SUPERSEDED: a newer deployment took over")
                .doesNotStartWith("ACTIVE");
        assertThat(PipelinePhases.deploymentVerdict("GONE", "", "no container answers for this row"))
                .isEqualTo("DEPLOY GONE: no container answers for this row")
                .doesNotStartWith("ACTIVE");
    }

    /** A terminal row with nothing to say still says something. */
    @Test
    void aTerminalRowWithoutADetailStillReads() {
        assertThat(PipelinePhases.deploymentVerdict("IMAGE_MISSING", "", ""))
                .isEqualTo("DEPLOY IMAGE_MISSING: no detail");
    }

    /** Everything the deployer is still working on keeps the wait waiting. */
    @Test
    void anUnfinishedRowIsNoVerdict() {
        assertThat(PipelinePhases.deploymentVerdict("PENDING", "", "")).isNull();
        assertThat(PipelinePhases.deploymentVerdict("DEPLOYING", "", "")).isNull();
        assertThat(PipelinePhases.deploymentVerdict("", "", "")).isNull();
    }

    // --- the train's release requests (qits-4061) ---------------------------------------------

    private static com.fasterxml.jackson.databind.JsonNode json(String body) {
        return eu.wohlben.qits.cli.bootstrap.api.Json.parse(body);
    }

    /** FINALIZED is done, and the version is what later consumers wait for. */
    @Test
    void aFinalizedRequestIsDoneWithItsVersion() {
        PipelinePhases.RequestVerdict verdict = PipelinePhases.requestVerdict(json(
                "{\"qualifiedId\":\"qits-rr-1\",\"state\":\"FINALIZED\",\"version\":\"2026.1217.1\","
                        + "\"approvalRequired\":true,\"approvalState\":\"APPROVED\"}"));

        assertThat(verdict.version()).isEqualTo("2026.1217.1");
        assertThat(verdict.stop()).isNull();
    }

    /** Every state that waits for a person stops the boot with the request's own words. */
    @Test
    void aRequestThatNeedsAPersonStopsWithItsOwnWords() {
        for (String state : List.of("REJECTED", "CONFLICTED", "SOURCE_MISSING", "WITHDRAWN",
                "OBSOLETE")) {
            PipelinePhases.RequestVerdict verdict = PipelinePhases.requestVerdict(json(
                    "{\"qualifiedId\":\"qits-rr-2\",\"state\":\"" + state + "\","
                            + "\"detail\":\"the build failed in qa\"}"));
            assertThat(verdict.stop()).as(state)
                    .isEqualTo("qits-rr-2 is " + state + ": the build failed in qa.");
            assertThat(verdict.version()).isNull();
        }
    }

    private static com.fasterxml.jackson.databind.JsonNode requestIn(String state, String extra) {
        return json("{\"qualifiedId\":\"r\",\"state\":\"" + state + "\"" + extra + "}");
    }

    /**
     * <b>A release that qits-release repeats by itself is waited for</b> (qits-4849), and no other
     * failure is: once it has its version, {@code retryable} is a failed deploy, which waits for a
     * person's rerun.
     */
    @Test
    void onlyAReleaseThatIsRepeatedByItselfIsWaitedFor() {
        PipelinePhases.RequestVerdict repeated = PipelinePhases.requestVerdict(requestIn("FAILED",
                ",\"detail\":\"tag refused\",\"retryable\":true,\"version\":null"));
        assertThat(repeated.stop()).isNull();
        assertThat(repeated.waiting()).startsWith("r is FAILED: tag refused").contains("by itself");

        for (String extra : List.of(",\"retryable\":false",
                ",\"retryable\":true,\"version\":\"2026.1217.1\"")) {
            assertThat(PipelinePhases.requestVerdict(requestIn("FAILED", extra)).stop()).as(extra)
                    .startsWith("r is FAILED.").contains("not retried by itself");
        }
    }

    /** Which phase a failed request goes on with, and who needs a person instead. */
    @Test
    void aRerunIsThePhaseThatFailedAndNoneWhereAPersonDecides() {
        String version = ",\"version\":\"2026.1217.1\"";
        assertThat(PipelinePhases.rerunPhase(requestIn("REJECTED", ""))).isEqualTo(Rerun.QA);
        assertThat(PipelinePhases.rerunPhase(requestIn("FAILED", ""))).isEqualTo(Rerun.PUBLISH);
        assertThat(PipelinePhases.rerunPhase(requestIn("FAILED", version
                + ",\"release\":{\"publishState\":\"FAILED\",\"deployState\":\"PENDING\"}")))
                .isEqualTo(Rerun.PUBLISH);
        for (String deploy : List.of(",\"retryable\":true",
                ",\"release\":{\"publishState\":\"PASSED\",\"deployState\":\"FAILED\"}")) {
            for (String state : List.of("FAILED", "RELEASED")) {
                assertThat(PipelinePhases.rerunPhase(requestIn(state, version + deploy)))
                        .as(state + deploy).isEqualTo(Rerun.DEPLOY);
            }
        }
        assertThat(PipelinePhases.rerunPhase(requestIn("FAILED", ",\"retryable\":true"))).isNull();
        assertThat(PipelinePhases.rerunPhase(requestIn("REJECTED",
                ",\"approvalState\":\"DECLINED\""))).isNull();
        assertThat(PipelinePhases.rerunPhase(requestIn("RELEASED", version
                + ",\"retryable\":true,\"deployHold\":true"))).isNull();
        for (String state : List.of("CONFLICTED", "SOURCE_MISSING", "WITHDRAWN", "OBSOLETE",
                "PENDING", "FOLDED", "READY", "RELEASED", "FINALIZED")) {
            assertThat(PipelinePhases.rerunPhase(requestIn(state, ""))).as(state).isNull();
        }
    }

    /**
     * <b>What a stopped request leaves a person with</b> (qits-4849): commands for this server, each
     * with the bootstrap's own client out of the state file, and no secret in any of them.
     */
    @Test
    void aStoppedRequestNamesCommandsThatNeedNoWebApp() {
        String url = "http://prod-qits-release:8080/release/api/repositories/s-1/release-requests/rr-1";
        String rejected = help(requestIn("REJECTED", ",\"buildVerdict\":{\"stepRunId\":104}"), url);

        assertThat(rejected).contains("sed -n 's/^IDP_SECRET_")
                .contains("  /srv/qits/.qits-bootstrap.env \\")
                .contains("--network qits-private curlimages/curl -sS -K - \\\n                 "
                        + url + "\n")
                .contains(url + "/steps/104/log \\\n                 | sed 's/\\\\n/\\n/g'")
                .contains("-X POST " + url + "/pipeline/QA/rerun")
                .contains("start the bootstrap again").doesNotContain("/steps\n");
        // No failed step is named: the list of them comes first.
        assertThat(help(requestIn("FAILED", ""), url)).contains(url + "/steps\n")
                .contains(url + "/steps/<id>/log").contains("/pipeline/PUBLISH/rerun");
        // A DEPLOY rerun alone deploys nothing, so only the bootstrap's is offered.
        assertThat(help(requestIn("FAILED", ",\"retryable\":true,\"version\":\"1\""), url))
                .contains("reruns the DEPLOY phase").doesNotContain("-X POST");
        assertThat(help(requestIn("CONFLICTED", ""), url)).contains("-X POST " + url + "/withdraw");
        assertThat(help(requestIn("OBSOLETE", ""), url)).contains("it opens a new request")
                .doesNotContain("-X POST");
        assertThat(help(requestIn("FOLDED", ",\"approvalRequired\":true"), url))
                .contains("qits release-request approve --project=qits --request=r")
                .contains("IDP_REGISTER_TOKEN").doesNotContain("-X POST");
    }

    private static String help(com.fasterxml.jackson.databind.JsonNode request, String url) {
        return PipelinePhases.requestHelp(request, url, "prod", "/srv/qits/.qits-bootstrap.env");
    }

    /** What an earlier run released and did not finish is taken up; a finished one goes first. */
    @Test
    void theRequestThatReleasedABranchIsFound() {
        String sources = "\"sources\":[{\"name\":\"b\"}]";
        String rows = "{\"id\":\"1\",\"state\":\"OBSOLETE\",\"version\":\"1\"," + sources + "},"
                + "{\"id\":\"2\",\"state\":\"FAILED\",\"version\":null," + sources + "},"
                + "{\"id\":\"3\",\"state\":\"FAILED\",\"version\":\"2\",\"sources\":[]}";
        assertThat(PipelinePhases.releasedIn(json("[" + rows + "]"), "b")).isEmpty();
        for (String state : List.of("FAILED", "RELEASED")) {
            String released = rows + ",{\"id\":\"4\",\"state\":\"" + state
                    + "\",\"version\":\"3\"," + sources + "}";
            assertThat(PipelinePhases.releasedIn(json("[" + released + "]"), "b").orElseThrow()
                    .path("id").asText()).isEqualTo("4");
            assertThat(PipelinePhases.releasedIn(json("[" + released
                    + ",{\"id\":\"5\",\"state\":\"FINALIZED\"," + sources + "}]"), "b")
                    .orElseThrow().path("id").asText()).isEqualTo("5");
        }
    }

    /** A failed deploy leaves the request RELEASED and retryable: that is a stop too. */
    @Test
    void aReleasedRequestWhoseDeployFailedStops() {
        assertThat(PipelinePhases.requestVerdict(json("{\"qualifiedId\":\"r\",\"state\":\"RELEASED\","
                + "\"detail\":\"deployment FAILED\",\"retryable\":true}")).stop())
                .contains("deploy failed: deployment FAILED").contains("not retried by itself");
        assertThat(PipelinePhases.requestVerdict(json("{\"qualifiedId\":\"r\","
                + "\"state\":\"RELEASED\",\"deployHold\":true,\"deployHoldBy\":\"ada\","
                + "\"deployHoldReason\":\"qits-12\"}")).stop())
                .isEqualTo("r's deploy is held by ada: qits-12");
    }

    /** An approval wait stops the boot and names each requirement that is not satisfied. */
    @Test
    void anApprovalWaitStopsNamingTheRequirement() {
        PipelinePhases.RequestVerdict verdict = PipelinePhases.requestVerdict(json("""
                {"qualifiedId":"qits-rr-3","state":"FOLDED","approvalRequired":true,
                 "approvalState":"WAITING","approvalRequirements":[
                   {"id":"pact-change","reason":"a pact changed","detail":["pacts/a.json"],
                    "satisfied":false},
                   {"id":"owner","reason":"done","detail":[],"satisfied":true}]}"""));

        assertThat(verdict.stop()).isEqualTo("qits-rr-3 waits for approval (WAITING): "
                + "pact-change (a pact changed; pacts/a.json). A person approves it, then rerun");
        assertThat(PipelinePhases.requestVerdict(json("{\"qualifiedId\":\"r\","
                + "\"state\":\"READY\",\"approvalRequired\":true,\"approvalState\":\"APPROVED\"}"))
                .stop()).isNull();
    }

    /** Anything else moves on by itself: the wait goes on, saying where the request stands. */
    @Test
    void aMovingRequestIsWaitedFor() {
        PipelinePhases.RequestVerdict verdict = PipelinePhases.requestVerdict(json(
                "{\"qualifiedId\":\"qits-rr-4\",\"state\":\"PENDING\",\"approvalRequired\":false,"
                        + "\"queue\":{\"reason\":\"behind qits-rr-3\"}}"));

        assertThat(verdict.stop()).isNull();
        assertThat(verdict.version()).isNull();
        assertThat(verdict.waiting()).isEqualTo("qits-rr-4 PENDING — behind qits-rr-3");
    }

    /** The branch is named after main's commit, so a rerun finds its request again. */
    @Test
    void theBootstrapBranchIsNamedAfterMain() {
        assertThat(PipelinePhases.bootstrapBranch("abc123")).isEqualTo("bootstrap/abc123");
        assertThat(PipelinePhases.carries(json("{\"sources\":[{\"name\":\"main\"},"
                + "{\"name\":\"bootstrap/abc123\"}]}"), "bootstrap/abc123")).isTrue();
        assertThat(PipelinePhases.carries(json("{\"sources\":[{\"name\":\"main\"}]}"),
                "bootstrap/abc123")).isFalse();
        // The file it adds is no build input and nothing under .config/qits.
        assertThat(PipelinePhases.BOOTSTRAP_FILE).isEqualTo("BOOTSTRAP.md");
        assertThat(PipelinePhases.bootstrapNote("abc123")).contains("abc123").endsWith("\n");
    }

    private static final Coordinate EVENTSTREAM =
            new Coordinate(Ecosystem.MAVEN, "eu.wohlben.qits:qits-eventstream");
    private static final Coordinate GOLIB =
            new Coordinate(Ecosystem.GO, "qits-eventstream-golib");

    /** A consumer owes each release-version pin whose producer released earlier in the train. */
    @Test
    void aConsumerOwesThePinsItsProducersReleasedInTheTrain() {
        List<eu.wohlben.qits.bootstrap.graph.Pin> pins = List.of(
                new eu.wohlben.qits.bootstrap.graph.Pin(EVENTSTREAM, "2026.811.1", "pom.xml", "x"),
                new eu.wohlben.qits.bootstrap.graph.Pin(GOLIB, "2026.1216.123852", "go.mod", "x"),
                // Not at a release version: nothing bumps it to one.
                new eu.wohlben.qits.bootstrap.graph.Pin(new Coordinate(Ecosystem.NPM,
                        "@qits/angular"), "^1.2.0", "package.json", "x"),
                // Its producer released nothing in this train.
                new eu.wohlben.qits.bootstrap.graph.Pin(new Coordinate(Ecosystem.MAVEN,
                        "eu.wohlben.qits:other"), "2026.1.1", "pom.xml", "x"));
        Map<Coordinate, String> released = Map.of(EVENTSTREAM, "2026.1217.5", GOLIB,
                "2026.1217.6", new Coordinate(Ecosystem.NPM, "@qits/angular"), "2026.1217.7");

        assertThat(PipelinePhases.owed(pins, released))
                .containsExactlyInAnyOrderEntriesOf(Map.of(EVENTSTREAM, "2026.1217.5",
                        GOLIB, "2026.1217.6"));
    }

    /**
     * The maintenance wait ends once every owed pin's {@code latest} has reached the version the
     * train released. A Go pin is named by its module path and versioned {@code v0.…} there.
     */
    @Test
    void theMaintenanceWaitEndsWhenLatestReachesTheReleasedVersion() {
        Map<Coordinate, String> owed = Map.of(EVENTSTREAM, "2026.1217.5", GOLIB, "2026.1217.60000");
        String behind = """
                {"pins":[
                  {"ecosystem":"maven","name":"eu.wohlben.qits:qits-eventstream","latest":"2026.1216.9"},
                  {"ecosystem":"go","name":"qits.wohlben.eu/qits-eventstream-golib","latest":null}]}""";
        String caughtUp = """
                {"pins":[
                  {"ecosystem":"maven","name":"eu.wohlben.qits:qits-eventstream","latest":"2026.1217.5"},
                  {"ecosystem":"go","name":"qits.wohlben.eu/qits-eventstream-golib",
                   "latest":"v0.20261217.60000"}]}""";

        assertThat(PipelinePhases.maintenanceMissing(json(behind), owed)).containsExactlyInAnyOrder(
                "eu.wohlben.qits:qits-eventstream 2026.1217.5 (latest 2026.1216.9)",
                "qits-eventstream-golib 2026.1217.60000");
        assertThat(PipelinePhases.maintenanceMissing(json(caughtUp), owed)).isEmpty();
    }

    /** Release versions compare as numbers, part by part. */
    @Test
    void releaseVersionsCompareAsNumbers() {
        assertThat(PipelinePhases.compareRelease("2026.1217.5", "2026.917.9")).isPositive();
        assertThat(PipelinePhases.compareRelease("2026.1217.5", "2026.1217.5")).isZero();
        assertThat(PipelinePhases.newerRelease("2026.1217.5", "2026.1216.1")).isTrue();
        assertThat(PipelinePhases.newerRelease("", "2026.1216.1")).isFalse();
        assertThat(PipelinePhases.newerRelease("2026.1216.1", "2026.1216.1")).isFalse();
    }

    /** A main push refused because the git host is ahead is told apart from any other failure. */
    @Test
    void aMainTheGitHostHasMovedOnIsNotPushedOver() {
        eu.wohlben.qits.cli.bootstrap.proc.ProcessResult ahead =
                new eu.wohlben.qits.cli.bootstrap.proc.ProcessResult(1, List.of(), List.of(
                        " ! [rejected]        main -> main (fetch first)"), false, false);
        eu.wohlben.qits.cli.bootstrap.proc.ProcessResult refused =
                new eu.wohlben.qits.cli.bootstrap.proc.ProcessResult(1, List.of(), List.of(
                        "remote: 403 forbidden"), false, false);

        assertThat(PipelinePhases.behind(ahead)).isTrue();
        assertThat(PipelinePhases.behind(refused)).isFalse();
    }

    /**
     * <b>One request per repository, in dependency order</b>: every publisher another repository
     * pins, then every deployable in deploy order. Old pinned versions get no phase of their own.
     */
    @Test
    void theTrainOpensOneRequestPerRepositoryInDependencyOrder() {
        List<String> ids = new ArrayList<>();
        ESTATE.order().replays().forEach(name -> ids.add("release-" + name));
        ESTATE.order().deploys().forEach(name -> ids.add("deploy-" + name));

        assertThat(ids).doesNotHaveDuplicates();
        assertThat(ids).containsSubsequence("release-integrations-quarkus", "deploy-idp");
        assertThat(ids.getLast()).isEqualTo("deploy-deployments-goservice");
    }

    // --- what a rerun deploys ----------------------------------------------------------------------

    private static final String ENV = "prod";

    private static String alias(String app) {
        return PlatformModel.wireAlias(app, ENV);
    }

    /** A cold machine: nothing is running, so the whole seed is this run's to deploy. */
    @Test
    void withNothingDeployedTheWholeSeedIsDeployed() {
        PipelinePhases.SeedPlan plan = PipelinePhases.seedPlan(List.of(), List.of(), ENV);

        assertThat(plan.deploy()).containsExactlyElementsOf(
                PlatformModel.SEED_STACK.stream()
                        .map(PipelinePhasesTest::alias).toList());
        // The private postgres included (qits-3210): the first private seed deploy provisions on
        // it, and the deployer finds it through this stack service.
        assertThat(plan.deploy()).contains(ENV + "-qits-oci-postgresql-private");
        assertThat(plan.managed()).isEmpty();
        assertThat(plan.stale()).isEmpty();
    }

    /**
     * <b>The private postgres follows every seed service's rule</b> (qits-3210): once the
     * deployer runs it as a service under its alias, the stack leaves it alone and its seed twin
     * goes. No public server is in the plan at all (qits-4323).
     */
    @Test
    void aDeployedPrivatePostgresIsLeftToTheDeployerAndItsSeedTwinRemoved() {
        PipelinePhases.SeedPlan plan = PipelinePhases.seedPlan(List.of(),
                List.of(ENV + "-qits-oci-postgresql-private",
                        "qits_" + ENV + "-qits-oci-postgresql-private",
                        "qits_" + ENV + "-qits-oci-postgresql"), ENV);

        assertThat(plan.managed()).containsExactly(ENV + "-qits-oci-postgresql-private");
        assertThat(plan.stale()).containsExactly("qits_" + ENV + "-qits-oci-postgresql-private");
        assertThat(plan.deploy()).doesNotContain(alias("oci-postgresql"))
                .doesNotContain(ENV + "-qits-oci-postgresql-private");
    }

    /** A deployed private postgres container is the deployer's, and the stack leaves it alone. */
    @Test
    void aDeployedPrivatePostgresContainerIsLeftToTheDeployer() {
        PipelinePhases.SeedPlan plan = PipelinePhases.seedPlan(
                List.of("qits-pd-" + ENV + "-qits-oci-postgresql-private-a1b2c3d4"), List.of(), ENV);

        assertThat(plan.managed()).containsExactly(ENV + "-qits-oci-postgresql-private");
        assertThat(plan.deploy()).doesNotContain(alias("oci-postgresql"));
    }

    /** The rule the stack file has no depends_on for: never a seed service beside a deployment. */
    @Test
    void anApplicationWithADeployedContainerIsLeftAlone() {
        PipelinePhases.SeedPlan plan = PipelinePhases.seedPlan(
                List.of("qits-pd-prod-qits-system-go-a1b2c3d4"), List.of(), ENV);

        assertThat(plan.managed()).containsExactly(alias("system"));
        assertThat(plan.deploy()).doesNotContain(alias("system")).contains(alias(PlatformModel.EVENTS));
    }

    /**
     * And the seed SERVICE of that application goes, which is the half swarm added: a compose
     * sibling stayed down once the deployer removed its container, while a service's task is
     * restarted within seconds.
     */
    @Test
    void thePredecessorServiceOfADeployedApplicationIsRemoved() {
        PipelinePhases.SeedPlan plan = PipelinePhases.seedPlan(
                List.of("qits-pd-prod-qits-system-go-a1b2c3d4"),
                List.of("qits_prod-qits-system-go", "qits_qits-events"), ENV);

        assertThat(plan.stale()).containsExactly("qits_prod-qits-system-go");
    }

    /**
     * <b>The deployer is a platform service since 2026-08-17, and every name this rule matches on
     * moved with it.</b> Its seed service is the bare {@code qits-deployments} and its deployed
     * container carries no tier segment — so a copy of either spelling left behind would have this
     * run start a seed deployer beside the one that already manages the application.
     */
    @Test
    void theDeployerIsRecognisedUnderItsDeployedName() {
        PipelinePhases.SeedPlan plan = PipelinePhases.seedPlan(
                List.of("qits-pd-" + ENV + "-qits-deployments-goservice-a1b2c3d4"),
                List.of("qits_" + ENV + "-qits-deployments-goservice"), ENV);

        assertThat(plan.managed()).contains(ENV + "-qits-deployments-goservice");
        assertThat(plan.deploy()).doesNotContain(ENV + "-qits-deployments-goservice");
        assertThat(plan.stale()).containsExactly("qits_" + ENV + "-qits-deployments-goservice");
    }

    /**
     * Every container carries the tier segment, and the prefix has to match that.
     *
     * <p>One did not, once: a platform service DROPPED the segment rather than filling it, so
     * qits-pd-qits-idp- was the prefix and the sweep had to know which kind it was looking at. The
     * plane is gone and so is the second prefix shape.
     */
    @Test
    void aDeployedContainerIsRecognisedByItsTierQualifiedPrefix() {
        PipelinePhases.SeedPlan plan = PipelinePhases.seedPlan(
                List.of("qits-pd-" + ENV + "-qits-idp-f325ef80"), List.of(ENV + "-qits-idp-goservice"), ENV);

        assertThat(plan.managed()).containsExactly(ENV + "-qits-idp-goservice");
        // The bare-alias service is the DEPLOYER'S OWN — the swarm driver deploys under the wire
        // alias — so it is never swept. Only the qits_-qualified twin is a seed leftover.
        assertThat(plan.stale()).isEmpty();
        assertThat(plan.deploy()).doesNotContain("qits-idp-goservice");
    }

    /**
     * The swarm driver's shape: the deployed application is a SERVICE under the bare wire alias,
     * and its task containers carry swarm's own names — no qits-pd- container anywhere. The
     * container test alone would call this application undeployed and stack a seed twin over it,
     * which then holds the alias and the host ports against the next deployment.
     */
    @Test
    void aSwarmDeployedApplicationIsManagedByItsServiceName() {
        PipelinePhases.SeedPlan plan = PipelinePhases.seedPlan(
                List.of("prod-qits-system-go.1.x8x1yz"),
                List.of("prod-qits-system-go", "qits_prod-qits-system-go"), ENV);

        assertThat(plan.managed()).contains(alias("system"));
        assertThat(plan.deploy()).doesNotContain(alias("system"));
        // And the seed twin left beside it from an interrupted boot is still reaped.
        assertThat(plan.stale()).containsExactly("qits_prod-qits-system-go");
    }

    // --- the register token in the closing report --------------------------------------------------

    private static final String STATE = "/home/me/code/qits-qits/.qits-bootstrap.env";

    private static String register(String minted, boolean recorded) {
        return String.join("\n", PipelinePhases.registerLines(
                "https://idp.qits.qits-dev.eu/idp/register", "https://qits.qits-dev.eu",
                "https://public.qits.qits-dev.eu/onboarding", "203.0.113.7", minted, recorded,
                STATE, PipelinePhases.deviceTokenLines("http://prod-qits-idp-goservice:8080/idp",
                        "http://prod-qits-onboarding:8080/onboarding", "prod", STATE),
                PipelinePhases.mintLines("http://prod-qits-idp-goservice:8080/idp", "prod",
                        STATE)));
    }

    /**
     * <b>Every run ends with the whole way in</b> (qits-4837): the login page is private, so the
     * address and a token alone lead nowhere. A run that minted nothing says so and how to mint.
     */
    @Test
    void everyReportSaysHowTheFirstPersonReachesTheLoginPage() {
        for (String report : List.of(register("rt-0123456789", false), register(null, true),
                register("", false))) {
            assertThat(report).contains("ssh -N -D 1080 <user>@203.0.113.7")
                    .contains("--proxy-server=socks5://127.0.0.1:1080")
                    .contains("https://idp.qits.qits-dev.eu/idp/register")
                    // The landing app's page is not deployed (qits-4841): the token comes from a
                    // command and is redeemed on the public host.
                    .doesNotContain("https://qits.qits-dev.eu/onboarding")
                    .contains("http://prod-qits-idp-goservice:8080/idp/api/user-subjects")
                    .contains("http://prod-qits-onboarding:8080/onboarding/api/tokens")
                    .contains("curl -fsSL https://public.qits.qits-dev.eu/onboarding | sh")
                    .contains("http://prod-qits-idp-goservice:8080/idp/api/register-tokens");
        }
        assertThat(register("", false)).contains("NO token");
    }

    @Test
    void theRunThatMintedTheTokenPrintsIt() {
        assertThat(register("rt-0123456789", false))
                .contains("rt-0123456789").contains("ONE-TIME").contains(STATE);
    }

    /**
     * <b>A rerun points at the file instead of reprinting the credential.</b> A token on every
     * screen and in every run log for the life of the platform is worse than one line saying where
     * it is — and the run that made it already printed it once.
     */
    @Test
    void aRerunPointsAtTheStateFileRatherThanReprintingTheToken() {
        assertThat(register(null, true)).contains("IDP_REGISTER_TOKEN in " + STATE);
    }

    /** The printed command, run by a real shell: it reads the secret the state file really holds. */
    @Test
    void theMintCommandHandsCurlTheBootstrapsOwnClient(@TempDir Path dir) throws Exception {
        BootstrapState state = new BootstrapState(dir.resolve(BootstrapState.FILE_NAME));
        state.write("prod-qits-bootstrap", "0123abcd");
        String command = String.join("\n", PipelinePhases.mintLines("http://idp/idp", "prod",
                state.file().toString()));

        Process shell = new ProcessBuilder("sh", "-c",
                "docker() { cat; }\n" + command).redirectErrorStream(true).start();

        assertThat(new String(shell.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .isEqualTo("user = \"prod-qits-bootstrap:0123abcd\"\n");
    }

    /** The two printed commands of step 4, run by a real shell: what docker's curl is handed. */
    @Test
    void theDeviceTokenCommandsAskAsTheBootstrapAndNameTheUser(@TempDir Path dir) throws Exception {
        BootstrapState state = new BootstrapState(dir.resolve(BootstrapState.FILE_NAME));
        state.write("prod-qits-bootstrap", "0123abcd");
        // The one line between the commands is for the person, so the shell skips it.
        String commands = String.join("\n", PipelinePhases.deviceTokenLines("http://idp/idp",
                "http://onboarding/onboarding", "prod", state.file().toString()))
                .replace("Then, with", "# Then, with");

        Process shell = new ProcessBuilder("sh", "-c",
                "docker() { cat; printf '%s\\n' \"$@\"; }\n" + commands)
                .redirectErrorStream(true).start();

        String curl = """
                user = "prod-qits-bootstrap:0123abcd"
                run
                -i
                --rm
                --network
                qits-private
                curlimages/curl
                -sS
                -K
                -
                """;
        assertThat(new String(shell.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .isEqualTo(curl + "http://idp/idp/api/user-subjects\n" + curl + """
                        -H
                        Content-Type: application/json
                        -d
                        {"kind":"DEVICE","label":"first","ownerUserId":"<subject>"}
                        http://onboarding/onboarding/api/tokens
                        """);
    }

    // --- the domain in the closing report ---------------------------------------------------------

    private static String domainReport(Acme.Mode mode, String certificate) {
        return domainReport(mode, certificate, List.of(), List.of());
    }

    private static String domainReport(Acme.Mode mode, String certificate,
            List<String> projectSlugs, List<String> extraSans) {
        return String.join("\n", PipelinePhases.domainLines("qits-dev.eu", ENV, mode,
                "hostmaster@qits-dev.eu", certificate, projectSlugs, extraSans,
                dnsReport(ZONE_PUBLIC, ZONE_PRIVATE, List.of(
                        new PipelinePhases.Lookup("node.qits-dev.eu", List.of("203.0.113.7"), null),
                        new PipelinePhases.Lookup("idp.qits.qits-dev.eu", List.of("203.0.113.7"),
                                null)))));
    }

    private static List<String> dnsReport(HetznerZone.Listing publics,
            HetznerZone.Listing privates, List<PipelinePhases.Lookup> lookups) {
        return PipelinePhases.dnsLines("qits-dev.eu", "203.0.113.7", publics, privates, lookups);
    }

    private static final HetznerZone.Listing ZONE_PUBLIC = new HetznerZone.Listing(List.of(
            new HetznerZone.RrSet("node", "A", List.of("203.0.113.7")),
            new HetznerZone.RrSet("@", "A", List.of("203.0.113.7")),
            new HetznerZone.RrSet("registry.qits", "CNAME", List.of("node.qits-dev.eu."))), null);

    private static final HetznerZone.Listing ZONE_PRIVATE = new HetznerZone.Listing(List.of(
            new HetznerZone.RrSet("ci.qits", "A", List.of("100.96.0.1"))), null);

    /**
     * <b>The dns: lines read the zone back, one line per exposure</b> (qits-2293): the RRSets the
     * edge labelled public and private, counted and named, and the two lookups beside them, each
     * held against the given address.
     */
    @Test
    void theDnsLinesCountAndNameEachExposureAndCheckTheTwoNames() {
        String report = domainReport(Acme.Mode.PRODUCTION, "production");

        assertThat(report).contains("dns:       qits-dns writes node.qits-dev.eu (A 203.0.113.7), the apex and a "
                        + "CNAME per host; no wildcard.")
                .contains("public  3 RRSets labelled qits-exposure=public:")
                .contains("@ A, node A, registry.qits CNAME")
                .contains("private 1 RRSets labelled qits-exposure=private:")
                .contains("ci.qits A")
                .containsPattern("node\\.qits-dev\\.eu +resolves to 203\\.0\\.113\\.7 — the given "
                        + "address")
                .containsPattern("idp\\.qits\\.qits-dev\\.eu +resolves to 203\\.0\\.113\\.7 — the "
                        + "given address");
    }

    /**
     * <b>Nothing in the report asks for a wildcard or a record typed in by hand.</b> The edge
     * writes exact records only, and a wildcard beside them is the mixed zone behind the
     * qits-2273 and qits-2280 outages.
     */
    @Test
    void theReportAsksForNoWildcardAndNoRecordByHand() {
        for (Acme.Mode mode : Acme.Mode.values()) {
            String report = domainReport(mode, null);

            assertThat(report).as("mode %s", mode).doesNotContain("*.*")
                    .doesNotContain("provider").doesNotContain("RIGHT TO LEFT")
                    .contains("no wildcard");
        }
    }

    /**
     * <b>A failed read, a failed lookup or a foreign address is a LINE, not a failed boot.</b> The
     * platform is up by the time the report prints; this is evidence for the reader.
     */
    @Test
    void aFailedReadOrLookupOrAForeignAddressIsALine() {
        String report = String.join("\n", dnsReport(
                new HetznerZone.Listing(List.of(), "zones/qits-dev.eu/rrsets answered 401"),
                null, List.of(
                        new PipelinePhases.Lookup("node.qits-dev.eu", List.of("198.51.100.9"),
                                null),
                        new PipelinePhases.Lookup("idp.qits.qits-dev.eu", List.of(),
                                "java.net.UnknownHostException: idp.qits.qits-dev.eu"))));

        assertThat(report).contains("public  not read: zones/qits-dev.eu/rrsets answered 401")
                .contains("private not read: no QITS_DNS_HETZNER_TOKEN in this run")
                .contains("resolves to 198.51.100.9 — NOT the given address 203.0.113.7")
                .contains("does NOT resolve here: java.net.UnknownHostException");
    }

    /**
     * <b>dns-records writes what no one else writes before qits-dns runs</b> (qits-3273): on an
     * empty zone, node A first and then the registry's CNAME to it.
     */
    @Test
    void anEmptyZoneGetsTheNodeRecordAndThenTheRegistryName() {
        List<HetznerZone.RrSet> create = PipelinePhases.recordsToCreate(
                new HetznerZone.Listing(List.of(), null), "qits-dev.eu", "203.0.113.7");

        assertThat(create).containsExactly(
                new HetznerZone.RrSet("node", "A", List.of("203.0.113.7")),
                new HetznerZone.RrSet("registry.qits", "CNAME", List.of("node.qits-dev.eu.")));
    }

    /**
     * <b>A record that exists is never written over</b>, whatever it holds: a node record with
     * another address is someone's, and the wait names it rather than this run changing it.
     */
    @Test
    void aListedRecordIsNotWrittenAgainEvenWithAnotherValue() {
        HetznerZone.Listing foreign = new HetznerZone.Listing(List.of(
                new HetznerZone.RrSet("node", "A", List.of("198.51.100.9")),
                new HetznerZone.RrSet("registry.qits", "CNAME", List.of("elsewhere.example."))),
                null);

        assertThat(PipelinePhases.recordsToCreate(foreign, "qits-dev.eu", "203.0.113.7")).isEmpty();
        assertThat(PipelinePhases.recordsToCreate(ZONE_PUBLIC, "qits-dev.eu", "203.0.113.7"))
                .isEmpty();
        assertThat(PipelinePhases.recordsMissing(foreign, "qits-dev.eu", "203.0.113.7"))
                .containsExactly("node A holds [198.51.100.9], not 203.0.113.7",
                        "registry.qits CNAME holds [elsewhere.example.], not node.qits-dev.eu.");
    }

    /** A long zone wraps its names rather than printing one line of hundreds of characters. */
    @Test
    void aLongZoneWrapsItsNames() {
        List<HetznerZone.RrSet> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            many.add(new HetznerZone.RrSet("app" + i + ".qits", "CNAME",
                    List.of("node.qits-dev.eu.")));
        }
        List<String> lines = dnsReport(new HetznerZone.Listing(many, null), ZONE_PRIVATE,
                List.of());

        assertThat(lines).filteredOn(line -> line.startsWith("               "))
                .hasSizeGreaterThan(1)
                .allSatisfy(line -> assertThat(line.length()).isLessThanOrEqualTo(100));
        assertThat(String.join("\n", lines)).contains("40 RRSets").contains("app39.qits CNAME");
    }

    /**
     * <b>Nothing here claims this run wrote a record, or that a delegation is wanted.</b> There is
     * no nameserver to delegate to any more, and an instruction to point one at this host would send
     * the reader to set up something that does not exist.
     */
    @Test
    void theRetiredNameserverIsNotMentioned() {
        for (Acme.Mode mode : Acme.Mode.values()) {
            String report = domainReport(mode, null);

            assertThat(report).as("mode %s", mode)
                    .doesNotContain("ns1")
                    .doesNotContain("GLUE")
                    .doesNotContain("registrar")
                    .doesNotContain("cannot know");
        }
    }

    /**
     * A staging certificate is a success that a browser still refuses, so the line says both — and
     * says the flip is a rerun rather than a redeploy, because that is the thing worth knowing.
     */
    @Test
    void aStagingCertificateIsStatedAsIssuedAndAsNotYetTrusted() {
        String report = domainReport(Acme.Mode.STAGING, "staging");

        assertThat(report).contains("ISSUED").contains("STAGING")
                .contains("QITS_ACME_MODE=production").contains("NO redeploy by hand");
        // Nothing to retry: the order went through.
        assertThat(report).doesNotContain("NOT ISSUED");
    }

    @Test
    void aProductionCertificateIsStatedAsTheLiveOne() {
        String report = domainReport(Acme.Mode.PRODUCTION, "production");

        assertThat(report).contains("ISSUED").contains("qits-dev.eu")
                .contains("Browsers accept it");
        assertThat(report).doesNotContain("NOT ISSUED").doesNotContain("TEMPORARY");
    }

    /**
     * <b>A failed order is a report line, not a failed boot.</b> qits-certificates retries by
     * itself (qits-3273), so the line names where to look, with the mode and the contact filled
     * in, and the likeliest cause — the records, which nothing here can hurry.
     */
    @Test
    void anOrderThatDidNotGoThroughPrintsTheRetryWithEverythingFilledIn() {
        String report = domainReport(Acme.Mode.STAGING, null);

        assertThat(report).contains("NOT ISSUED").contains("TEMPORARY")
                .contains("dns: lines")
                // DNS-01: no HTTP-01 and no port that must reach the host.
                .contains("DNS-01").contains("QITS_DNS_HETZNER_TOKEN")
                .doesNotContain("HTTP-01").doesNotContain("Port 80 has to")
                .contains("docker service logs " + ENV + "-qits-certificates")
                .contains("hostmaster@qits-dev.eu, staging")
                .doesNotContain("management-url").doesNotContain("qits-edge");
    }

    /** Issuance off is a choice, so it reads as one rather than as a failure. */
    @Test
    void issuanceOffSaysSoAndDoesNotReadAsAFailure() {
        String report = domainReport(Acme.Mode.OFF, null);

        assertThat(report).contains("ISSUANCE OFF").contains("QITS_ACME_MODE")
                .contains("TEMPORARY");
        assertThat(report).doesNotContain("NOT ISSUED");
    }

    /** A production order that failed offers the production retry, not a staging one. */
    @Test
    void theRetryCommandFollowsTheModeThatWasAskedFor() {
        assertThat(domainReport(Acme.Mode.PRODUCTION, null)).contains("hostmaster@qits-dev.eu, production")
                .doesNotContain("staging");
    }

    // --- an environment may not be called after a project -----------------------------------------

    /**
     * <b>An environment name and a project slug no longer collide in the ROUTING, and the refusal
     * stands anyway.</b> The edge reads a host positionally — {@code <app>[.<env>].<project>.<domain>}
     * — so neither name can take the other's place. What is left is a pair of names no person can
     * tell apart, and this is the one moment either of them can still be changed.
     */
    @Test
    void anEnvironmentNamedAfterAProjectIsRefusedAndTheMessageSaysWhy() {
        assertThat(PipelinePhases.environmentNameRefusal("acme", List.of("qits", "acme")))
                .get(org.assertj.core.api.InstanceOfAssertFactories.STRING)
                .contains("acme")
                .contains("ci.acme.acme.<domain>")
                .contains("--platform-env");
    }

    /** Case is not a difference: a DNS label is compared lowercase wherever it is read. */
    @Test
    void theComparisonIsNotCaseSensitive() {
        assertThat(PipelinePhases.environmentNameRefusal(" Acme ", List.of("acme"))).isPresent();
    }

    /** Every other name passes, including one that merely contains a slug. */
    @Test
    void aNameNoProjectHoldsIsFine() {
        assertThat(PipelinePhases.environmentNameRefusal("prod", List.of("qits", "acme")))
                .isEmpty();
        assertThat(PipelinePhases.environmentNameRefusal("acme-staging", List.of("acme")))
                .isEmpty();
        // No project list is no refusal: the check is evidence, not a gate.
        assertThat(PipelinePhases.environmentNameRefusal("acme", List.of())).isEmpty();
    }

    // --- the project tier, beside the records ------------------------------------------------------

    /**
     * <b>Both halves of a project's names are answered without an operator.</b> The edge writes a
     * project's records itself, and it derives the per-project wildcard certificate names from
     * qits-projects' events, so the certificate needs no step either. The
     * report says so, and no longer lists a host per project.
     */
    @Test
    void theReportSaysProjectsAreCoveredByTheirEvents() {
        String report = domainReport(Acme.Mode.PRODUCTION, "production",
                List.of("qits", "acme"), List.of());

        assertThat(report).contains("ProjectCreated").doesNotContain("editor");
    }

    /**
     * <b>The covered / NOT-covered column is gone, and its instruction with it.</b> Every project
     * is covered by construction now, so a per-project verdict would be a column that always says
     * one thing — and the old advice, "add QITS_ACME_EXTRA_SANS=<app>.<slug> and rerun", would
     * send a person to spend a SAN on a name that is derived already.
     */
    @Test
    void noProjectIsPrintedAsMissingFromTheCertificateAnyMore() {
        String report = domainReport(Acme.Mode.PRODUCTION, "production",
                List.of("qits", "acme"), List.of());

        assertThat(report).doesNotContain("NOT on the certificate")
                .doesNotContain("on the certificate")
                .doesNotContain("and rerun");
    }

    /**
     * <b>A project created later needs nothing done to it, and the report says which act covers
     * it</b>: the creation event triggers the next order. It is not a rerun of this boot and
     * not a restart, which is exactly what the retired advice used to ask for.
     */
    @Test
    void theReportSaysANewProjectIsCoveredByItsOwnCreationEvent() {
        String report = domainReport(Acme.Mode.PRODUCTION, "production", List.of("acme"),
                List.of());

        assertThat(report).contains("COVERED TOO")
                .contains("triggers the next order")
                .doesNotContain("renewal or a restart, not a deploy")
                .doesNotContain("browser refuses");
    }

    /**
     * The listing is a courtesy read and may not answer. The block then says so and says that
     * nothing turns on it — the certificate follows the events, not this report — and no boot fails
     * over a report.
     */
    @Test
    void withNoProjectListTheReportSaysNothingTurnsOnIt() {
        String report = domainReport(Acme.Mode.PRODUCTION, "production");

        assertThat(report).contains("No project list was read")
                .contains("follows the events");
    }

    /**
     * <b>The 100-name cap is the live set's cost, and the report is where an operator meets it.</b>
     * The derived set grows with the projects — {@code 2 + E + P + P*E + extras} — so the arithmetic
     * is printed beside the count, because the arithmetic is what says which term moves.
     */
    @Test
    void theSanBudgetIsPrintedWithTheArithmeticAndTheCount() {
        String report = domainReport(Acme.Mode.PRODUCTION, "production",
                List.of("qits", "acme"), List.of("status.support.qits-dev.eu"));

        assertThat(report).contains("2 + P + P*E + extras").contains("100");
        // The apex and *.<domain>, 2 projects, 2 project-environments, 1 extra — and "at most",
        // because a project that supports no environments pays none of the P*E term and which
        // ones do is a live read this report does not make.
        assertThat(report).contains("E=1 and P=2 with 1 extra, so at most 7 of 100");
        assertThat(report).contains("status.support.qits-dev.eu");
    }

    /** No extras is the ordinary platform, and the knob says what it is FOR rather than nothing. */
    @Test
    void theExtraSansKnobIsPrintedAsAdHocNamesOnly() {
        String report = domainReport(Acme.Mode.PRODUCTION, "production", List.of("qits"),
                List.of());

        assertThat(report).contains("AD-HOC NAMES ONLY").contains("This run resolved: nothing");
    }

    /** The slug, not the name: the slug is the label that reaches DNS. */
    @Test
    void theProjectSlugsAreReadOutOfTheListingInOrder() {
        String listing = """
                {"entries":[
                  {"project":{"id":"p-other","name":"Check Out","slug":"checkout"}},
                  {"project":{"id":"p-qits","name":"qits","slug":"qits"}}
                ]}""";

        assertThat(PipelinePhases.projectSlugs(new eu.wohlben.qits.cli.bootstrap.api.Http.Response(
                200, listing))).containsExactly("checkout", "qits");
        // An answer that is not one is not read as an empty platform: the report then prints the
        // shape rather than claiming this platform holds no project.
        assertThat(PipelinePhases.projectSlugs(new eu.wohlben.qits.cli.bootstrap.api.Http.Response(
                503, ""))).isEmpty();
    }

    /** Everything deployed: there is nothing left for this phase to start. */
    @Test
    void aFullyDeployedPlatformDeploysNothing() {
        List<String> running = PlatformModel.SEED_STACK.stream()
                .map(app -> PlatformModel.pdNamePrefix(app, ENV) + "abcd1234")
                .toList();

        assertThat(PipelinePhases.seedPlan(running, List.of(), ENV).deploy()).isEmpty();
    }

    @TempDir
    Path temp;

    /**
     * <b>The settings go to the deployer's PUT door, one row each, under the bootstrap's own
     * bearer — and no value reaches the screen.</b> The deployer takes every deployment's
     * environment from these rows, so a phase that wrote them anywhere else, or printed a secret
     * while doing it, would be the two failures this phase exists to avoid.
     */
    @Test
    void theSettingsArePutOneRowEachAndNoValueIsPrinted() throws Exception {
        CannedHttp http = commissioning(new CannedHttp());
        Boot boot = runnerBoot(new ScriptedRunner(command -> ScriptedRunner.ok()), http, Map.of("QITS_DOMAIN", "qits-dev.eu",
                "QITS_PUBLIC_IP", "203.0.113.7"));
        boot.state.pgSuperuserPassword = "pg-superuser-secret";
        String base = boot.config.platformDeploymentsUrl() + "/api/settings/";
        // No QITS_ACME_MODE is set, so this run keeps the config's own default, staging: that is
        // the mode qits-certificates is told. It is the writer from the start, and no edge is
        // deployed, so no edge row is written (qits-3273).
        for (String row : List.of("qits-deployments-goservice/prod/QITS_DOMAIN",
                "qits-deployments-goservice/prod/QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD",
                "qits-deployments-goservice/prod/QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH",
                "qits-certificates-goservice/prod/QITS_CERTIFICATES_ACME_WRITER",
                "qits-certificates-goservice/prod/QITS_CERTIFICATES_ACME_MODE",
                "qits-certificates-goservice/prod/QITS_CERTIFICATES_ACME_EMAIL",
                // The Go registry copies nothing from the Java one (qits-3560).
                "qits-artifacts-goservice/prod/QITS_ARTIFACTS_JAVA_ORIGIN",
                "qits-githost-goservice/prod/QITS_REPOSITORIES_GIT_PUSH_TOKEN",
                // The Go qits-projects owns its work and names its events plainly (qits-3398).
                "qits-projects-goservice/prod/QITS_PROJECTS_DESKS_OWNED",
                "qits-projects-goservice/prod/QITS_PROJECTS_DISPATCH_OWNED",
                "qits-projects-goservice/prod/QITS_EVENTSTREAM_NAME_PREFIX",
                // qits-release waits for a step's start (qits-4061).
                "qits-release/prod/QITS_RELEASE_STEP_START_TIMEOUT",
                "qits-release/prod/QITS_RELEASE_DEPLOYMENTS_URL",
                // The sealing key, made on this first run and recorded (qits-2397).
                "qits-release/prod/QITS_RELEASE_SEALING_KEY",
                // qits-dns writes the zone (qits-3256, D6).
                "qits-dns/prod/QITS_DNS_ZONE_MODE",
                // No bump request of its own during the train (qits-4838).
                "qits-maintenance-goservice/prod/" + PipelinePhases.BUMP_QUIET_HOURS,
                // No clean-up during the train (qits-4849).
                "qits-orchestrator-goservice/prod/" + PipelinePhases.CLEANUP_ENABLED)) {
            http.answer("PUT " + base + row, 200, "{}");
        }
        for (String held : List.of("qits-maintenance-goservice", "qits-orchestrator-goservice")) {
            http.answer("GET " + base.substring(0, base.length() - 1) + "?application=" + held
                    + "&environment=prod", 200, "{\"settings\":[]}");
        }
        Ctx ctx = new Ctx();

        new PipelinePhases(boot).deploymentSettings().action().run(ctx);

        List<String> puts = http.calls.stream().filter(call -> call.startsWith("PUT ")).toList();
        assertThat(puts).hasSize(17).allMatch(call -> call.startsWith("PUT " + base));
        BootstrapState recorded = new BootstrapState(temp.resolve(BootstrapState.FILE_NAME));
        recorded.read();
        String sealingKey = recorded.value(BootstrapState.RELEASE_SEALING_KEY).orElseThrow();
        assertThat(http.bodies.get("PUT " + base + "qits-release/prod/QITS_RELEASE_SEALING_KEY"))
                .isEqualTo("{\"value\":\"" + sealingKey + "\",\"secret\":true}");
        assertThat(http.bodies.get("PUT " + base + "qits-release/prod/QITS_RELEASE_STEP_START_TIMEOUT"))
                .isEqualTo("{\"value\":\"1800s\",\"secret\":false}");
        assertThat(http.bodies.get("PUT " + base
                + "qits-projects-goservice/prod/QITS_EVENTSTREAM_NAME_PREFIX"))
                .isEqualTo("{\"value\":\" \",\"secret\":false}");
        assertThat(http.bodies.get("PUT " + base
                + "qits-artifacts-goservice/prod/QITS_ARTIFACTS_JAVA_ORIGIN"))
                .isEqualTo("{\"value\":\"off\",\"secret\":false}");
        assertThat(http.bodies.get("PUT " + base
                + "qits-certificates-goservice/prod/QITS_CERTIFICATES_ACME_WRITER"))
                .isEqualTo("{\"value\":\"true\",\"secret\":false}");
        assertThat(http.bodies.get("PUT " + base
                + "qits-certificates-goservice/prod/QITS_CERTIFICATES_ACME_MODE"))
                .isEqualTo("{\"value\":\"staging\",\"secret\":false}");
        assertThat(http.bodies.get("PUT " + base + "qits-dns/prod/QITS_DNS_ZONE_MODE"))
                .isEqualTo("{\"value\":\"write\",\"secret\":false}");
        assertThat(puts).noneMatch(call -> call.contains("/qits-edge/"));
        assertThat(http.bodies.get("PUT " + base
                + "qits-deployments-goservice/prod/QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD"))
                .isEqualTo("{\"value\":\"pg-superuser-secret\",\"secret\":true}");
        assertThat(http.bodies.get("PUT " + base + "qits-maintenance-goservice/prod/"
                + PipelinePhases.BUMP_QUIET_HOURS))
                .isEqualTo("{\"value\":\"00:00-12:00,12:00-00:00\",\"secret\":false}");
        assertThat(http.bodies.get("PUT " + base + "qits-orchestrator-goservice/prod/"
                + PipelinePhases.CLEANUP_ENABLED))
                .isEqualTo("{\"value\":\"F\",\"secret\":false}");
        // No row for the postgres server itself: the deployer injects its password (qits-4323).
        assertThat(puts).noneMatch(call -> call.contains("/qits-oci-postgresql"));
        assertThat(http.bodies.get("PUT " + base + "qits-deployments-goservice/prod/QITS_DOMAIN"))
                .isEqualTo("{\"value\":\"qits-dev.eu\",\"secret\":false}");
        assertThat(http.headers.get("PUT " + base + "qits-deployments-goservice/prod/QITS_DOMAIN"))
                .containsEntry("Authorization", "Bearer publish-token");
        assertThat(String.join("\n", ctx.lines)).doesNotContain("pg-superuser-secret")
                .doesNotContain(boot.config.pushToken())
                .doesNotContain(sealingKey)
                .contains("qits-deployments-goservice QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD (secret)");
        assertThat(ctx.note).isEqualTo("15 settings");

        // A rerun writes the same sealing key: a different one would leave the sealed signing
        // key unreadable. What a stopped run held back is held still: its row is there, and it is
        // not written again.
        for (String held : List.of("qits-maintenance-goservice|" + PipelinePhases.BUMP_QUIET_HOURS,
                "qits-orchestrator-goservice|" + PipelinePhases.CLEANUP_ENABLED)) {
            String[] row = held.split("\\|");
            http.answer("GET " + base.substring(0, base.length() - 1) + "?application=" + row[0]
                    + "&environment=prod", 200, "{\"settings\":[{\"key\":\"" + row[1]
                    + "\",\"value\":\"x\",\"secret\":false}]}");
        }
        http.calls.clear();
        new PipelinePhases(boot).deploymentSettings().action().run(new Ctx());
        assertThat(http.calls.stream().filter(call -> call.startsWith("PUT "))).hasSize(15);
        assertThat(http.bodies.get("PUT " + base + "qits-release/prod/QITS_RELEASE_SEALING_KEY"))
                .contains(sealingKey);

        // Both services deployed: the platform is through its train, and nothing is held.
        http.calls.clear();
        Boot whole = runnerBoot(deployDocker(List.of()), http, Map.of("QITS_DOMAIN", "qits-dev.eu",
                "QITS_PUBLIC_IP", "203.0.113.7"));
        whole.state.pgSuperuserPassword = "pg-superuser-secret";
        for (String held : List.of("qits-maintenance-goservice", "qits-orchestrator-goservice")) {
            http.answer("GET " + base.substring(0, base.length() - 1) + "?application=" + held
                    + "&environment=prod", 200, "{\"settings\":[]}");
        }
        new PipelinePhases(whole).deploymentSettings().action().run(new Ctx());
        assertThat(http.calls.stream().filter(call -> call.startsWith("PUT "))).hasSize(15);
    }

    /**
     * <b>docker-anchor writes the platform CA where the host's docker daemon reads it for the
     * registry host</b> (qits-3273): through a file beside it and a move, and with the PEM as a
     * quoted here-document, so nothing in it expands.
     */
    @Test
    void theDockerAnchorIsWrittenForTheRegistryHostAlone() {
        String pem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n";

        List<String> command = PipelinePhases.dockerAnchorCommand("registry.qits.wohlben.eu", pem);

        assertThat(PipelinePhases.dockerAnchorPath("registry.qits.wohlben.eu"))
                .isEqualTo("/etc/docker/certs.d/registry.qits.wohlben.eu/ca.crt");
        assertThat(command).contains("nsenter");
        String script = command.getLast();
        assertThat(script).contains("<<'QITS_PLATFORM_CA'\n" + pem.strip() + "\nQITS_PLATFORM_CA\n")
                .contains("mv '/etc/docker/certs.d/registry.qits.wohlben.eu/ca.crt.new' "
                        + "'/etc/docker/certs.d/registry.qits.wohlben.eu/ca.crt'");
        assertThat(script.indexOf("cat >")).isLessThan(script.indexOf("mv "));
    }

    /**
     * <b>docker-anchor waits for qits-certificates' CA bundle, writes it for the docker daemon and
     * trusts it for the rest of the run</b> (qits-3273). An answer with no certificate yet is a
     * wait, not a failure.
     */
    @Test
    void theDockerAnchorPhaseReadsTheBundleWritesItAndTrustsIt() throws Exception {
        String pem = new String(getClass().getResourceAsStream("/platform-ca.pem").readAllBytes(),
                java.nio.charset.StandardCharsets.US_ASCII);
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        CannedHttp http = new CannedHttp();
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Boot boot = runnerBoot(runner, http, Map.of("QITS_DOMAIN", "qits-dev.eu",
                "QITS_PUBLIC_IP", "203.0.113.7", "QITS_POLL_INTERVAL", "PT0.001S"));
        String url = boot.config.certificatesUrl() + "/api/anchors";
        http.answer("GET " + url, () -> asked.incrementAndGet() < 2
                ? new Http.Response(503, "") : new Http.Response(200, pem));
        Ctx ctx = new Ctx();
        try {
            new PipelinePhases(boot).dockerAnchor().action().run(ctx);

            assertThat(asked.get()).isEqualTo(2);
            assertThat(http.headers.get("GET " + url)).containsEntry("Accept", "text/plain");
            assertThat(runner.lines()).anyMatch(line -> line.contains(
                    "/etc/docker/certs.d/registry.qits.qits-dev.eu/ca.crt"));
            assertThat(eu.wohlben.qits.cli.bootstrap.api.PlatformTrust.anchors()).isEqualTo(pem);
            assertThat(ctx.note).isEqualTo("1 anchor(s) for registry.qits.qits-dev.eu");
        } finally {
            eu.wohlben.qits.cli.bootstrap.api.PlatformTrust.reset();
        }
    }

    /** A refused write stops the boot, naming the row and the status — never the answer's body. */
    @Test
    void aRefusedSettingStopsTheBootWithoutEchoingTheRow() throws Exception {
        CannedHttp http = commissioning(new CannedHttp());
        Boot boot = runnerBoot(new ScriptedRunner(command -> ScriptedRunner.ok()), http, Map.of("QITS_DOMAIN", "qits-dev.eu",
                "QITS_PUBLIC_IP", "203.0.113.7"));
        boot.state.pgSuperuserPassword = "pg-superuser-secret";
        String base = boot.config.platformDeploymentsUrl() + "/api/settings/";
        http.answer("PUT " + base + "qits-deployments-goservice/prod/QITS_DOMAIN", 403,
                "{\"value\":\"qits-dev.eu\"}");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        new PipelinePhases(boot).deploymentSettings().action().run(new Ctx()))
                .hasMessageContaining("qits-deployments-goservice QITS_DOMAIN")
                .hasMessageContaining("HTTP 403")
                .hasMessageNotContaining("qits-dev.eu\"");
    }

    // --- the reclaim, and what it is allowed to touch ----------------------------------------------

    /** What a phase said, and nothing more. */
    private static final class Ctx implements PhaseContext {
        final List<String> lines = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
        String note = "";

        @Override
        public void log(String line) {
            lines.add(line);
        }

        @Override
        public void status(String status) {
        }

        @Override
        public void note(String value) {
            note = value;
        }

        @Override
        public void warn(String message) {
            warnings.add(message);
        }
    }

    private void teardown(ScriptedRunner runner, Map<String, String> env, Ctx ctx) throws Exception {
        Boot boot = new Boot(TestConfig.from(env), new RunLog(temp.resolve("teardown.log")), runner);
        Phase phase = new PipelinePhases(boot).teardownBootstrapBuilder();
        phase.action().run(ctx);
    }

    /** The one buildx table these tests answer `buildx ls` with. */
    private static final List<String> BUILDX_TABLE = List.of(
            "NAME/NODE                     DRIVER/ENDPOINT      STATUS",
            "qits-bootstrap-builder-v5*    docker-container",
            " \\_ qits-bootstrap-builder-v50  \\_ unix:///var/run/docker.sock  running",
            "default                       docker");

    /**
     * <b>The buildx era goes, and buildx is what removes its state volumes.</b> Those volumes are
     * the whole reason this phase still sweeps them — 13.7 GB on wohlben.eu — and {@code buildx rm}
     * is the only command that knows the name buildx gave one.
     */
    @Test
    void theLegacyBuildersAndTheSeedOnlyVolumesAreReclaimed() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.contains("buildx ls")) {
                return ScriptedRunner.ok(BUILDX_TABLE.toArray(new String[0]));
            }
            if (line.contains("volume ls")) {
                return ScriptedRunner.ok("qits-maven-seed", "qits-maven-cache",
                        "somebody-elses-volume");
            }
            return ScriptedRunner.ok();
        });
        Ctx ctx = new Ctx();

        teardown(runner, Map.of(), ctx);

        assertThat(runner.lines()).contains(
                "docker buildx rm qits-bootstrap-builder-v5",
                "docker volume ls -q -f dangling=true",
                "docker volume rm qits-maven-seed",
                "docker volume rm qits-maven-cache");
        // A volume this program did not create is not this program's to remove, dangling or not.
        assertThat(runner.lines()).noneMatch(line -> line.contains("somebody-elses-volume"));
        assertThat(ctx.note).contains("qits-bootstrap-builder-v5").contains("qits-maven-cache");
        assertThat(ctx.warnings).isEmpty();
    }

    /**
     * <b>qits-buildkitd survives its own maker.</b> The bootstrap creates it because it has to
     * build the seed images before any platform exists. The retired container orchestrator used
     * to re-ensure the same container; nothing does now, and a rerun's seed builds still want its
     * warm cache, so this program does not throw it away on its way out.
     */
    @Test
    void theOwnedBuildkitdAndItsCacheAreLeftStanding() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command ->
                String.join(" ", command).contains("volume ls")
                        ? ScriptedRunner.ok("qits-maven-seed", Docker.BUILDKIT_STATE_VOLUME)
                        : ScriptedRunner.ok());
        Ctx ctx = new Ctx();

        teardown(runner, Map.of(), ctx);

        assertThat(runner.lines())
                .noneMatch(line -> line.contains(Docker.BUILDKITD))
                .noneMatch(line -> line.contains(Docker.BUILDKIT_STATE_VOLUME));
        assertThat(ctx.lines).anyMatch(line -> line.contains(Docker.BUILDKITD));
    }

    /**
     * <b>DANGLING IS THE WHOLE PERMISSION.</b> The seed's own containers are gone by the time this
     * runs, so a seed volume something still holds is held by something else — and this phase
     * leaves it exactly where it is.
     */
    @Test
    void aVolumeSomethingStillHoldsIsLeftAlone() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command ->
                String.join(" ", command).contains("volume ls")
                        ? ScriptedRunner.ok("qits-maven-seed")
                        : ScriptedRunner.ok());
        Ctx ctx = new Ctx();

        teardown(runner, Map.of(), ctx);

        assertThat(runner.lines()).contains("docker volume rm qits-maven-seed")
                .noneMatch(line -> line.contains("volume rm qits-maven-cache"));
        assertThat(ctx.warnings).isEmpty();
    }

    /**
     * <b>QITS_KEEP_BUILDER=1 is the dev loop's answer</b>, and the phase stays in the plan so the
     * reason lands on the header line. A rerun without the warm seed caches re-fetches the
     * dependency world from Maven Central, which is minutes the dev loop pays every iteration.
     */
    @Test
    void theDevLoopKeepsTheWarmCacheAndNothingIsRemoved() {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());

        assertThatThrownBy(() -> teardown(runner, Map.of("QITS_KEEP_BUILDER", "1"), new Ctx()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("QITS_KEEP_BUILDER");
        assertThat(runner.argv).isEmpty();
    }

    /**
     * A host that never ran the buildx era, or a second run of this phase, has no builder to
     * remove. That is not a warning; the boot is not worse off for a machine that was already
     * clean.
     */
    @Test
    void aHostWithNoLegacyBuilderIsNotAFailure() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Ctx ctx = new Ctx();

        teardown(runner, Map.of(), ctx);

        assertThat(runner.lines()).noneMatch(line -> line.contains("buildx rm"));
        assertThat(ctx.warnings).isEmpty();
        assertThat(ctx.note).isEqualTo("nothing to reclaim");
    }

    /** A removal that failed for any other reason is a warning: that volume is still on the host. */
    @Test
    void aBuilderThatWillNotGoIsReported() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.contains("buildx ls")) {
                return ScriptedRunner.ok(BUILDX_TABLE.toArray(new String[0]));
            }
            return line.contains("buildx rm")
                    ? ScriptedRunner.failed("Cannot connect to the Docker daemon")
                    : ScriptedRunner.ok();
        });
        Ctx ctx = new Ctx();

        teardown(runner, Map.of(), ctx);

        assertThat(ctx.warnings).hasSize(1);
        assertThat(ctx.warnings.getFirst())
                .contains("docker buildx rm qits-bootstrap-builder-v5");
    }

    /**
     * <b>Every builder of the buildx era, and NOT the node rows underneath them.</b> A
     * docker-container builder names its node after itself with an index appended, so
     * {@code qits-bootstrap-builder-v40} in this table is the NODE of {@code -v4} — asking buildx
     * to remove it as a builder is a command that can only fail. The indent is what separates the
     * two, and the last builder in use marked itself with a trailing star.
     * <p>
     * The "current" argument is empty at every caller now: nothing creates one of these any more,
     * so there is none to spare.
     */
    @Test
    void everyStrandedBuilderIsFoundAndTheNodesAreNot() {
        List<String> table = List.of(
                "NAME/NODE                     DRIVER/ENDPOINT      STATUS",
                "qits-bootstrap-builder        docker-container",
                " \\_ qits-bootstrap-builder0    \\_ unix:///var/run/docker.sock   running",
                "qits-bootstrap-builder-v3     docker-container",
                " \\_ qits-bootstrap-builder-v30  \\_ unix:///var/run/docker.sock  running",
                "qits-bootstrap-builder-v4     docker-container",
                " \\_ qits-bootstrap-builder-v40  \\_ unix:///var/run/docker.sock  running",
                "qits-bootstrap-builder-v5*    docker-container",
                " \\_ qits-bootstrap-builder-v50  \\_ unix:///var/run/docker.sock  running",
                "default                       docker",
                " \\_ default                      \\_ default                     running");

        assertThat(Docker.staleBuilders(table, ""))
                .containsExactly("qits-bootstrap-builder", "qits-bootstrap-builder-v3",
                        "qits-bootstrap-builder-v4", "qits-bootstrap-builder-v5");
    }

    /**
     * <b>And the same table with the indent gone.</b> The Docker facade's own {@code lines} helper
     * trims every row of every other docker command, so a reader that took that path would see each
     * node at column zero and ask buildx to remove {@code qits-bootstrap-builder-v30} as a builder.
     * The {@code \_} token is what still says node, and it is why the check is doubled.
     */
    @Test
    void aNodeRowIsStillANodeRowWhenSomethingTrimmedIt() {
        List<String> trimmed = List.of(
                "qits-bootstrap-builder-v3     docker-container",
                "\\_ qits-bootstrap-builder-v30  \\_ unix:///var/run/docker.sock  running",
                "qits-bootstrap-builder-v4     docker-container",
                "\\_ qits-bootstrap-builder-v40  \\_ unix:///var/run/docker.sock  running");

        assertThat(Docker.staleBuilders(trimmed, ""))
                .containsExactly("qits-bootstrap-builder-v3", "qits-bootstrap-builder-v4");
    }

    /** Somebody else's builder on a shared host is never ours, whatever it is called. */
    @Test
    void aBuilderOutsideThePrefixIsNeverSwept() {
        assertThat(Docker.staleBuilders(List.of("someone-elses-builder  docker-container",
                "default*  docker"), "")).isEmpty();
        // And a named current one is still spared, star or no star.
        assertThat(Docker.staleBuilders(List.of("qits-bootstrap-builder-v5*  docker-container"),
                "qits-bootstrap-builder-v5")).isEmpty();
    }

    // --- the two coordinates ----------------------------------------------------------------------

    private Boot boot(Map<String, String> env, Path temp) {
        return new Boot(TestConfig.from(env), new RunLog(temp.resolve("run.log")));
    }

    /**
     * <b>WHERE THIS RUN PUSHES, before and after the aliases exist.</b> The switch is the one thing
     * that decides whether a push carries the repository's name onto its event and whether it is
     * still accepted once the git host's own deployment closes the storage scheme.
     * <p>
     * Both states are still reachable, but only one of them is ever pushed in: the id-addressed
     * form is what {@code git-repos} PUTs the bare at, and that phase registers the pair before it
     * returns — so every push of the run is on the far side of this flip.
     */
    @Test
    void aPushIsIdAddressedUntilTheAliasesAreRegisteredAndNameAddressedAfter(@TempDir Path temp) {
        Boot boot = boot(Map.of("QITS_ENV_NAME", "dev"), temp);
        boot.state.repositoryIds.put("qits-system-goservice", "8b1f0f0e-9a0c-4c3a-9a5b-000000000001");

        // Before the pair is registered there is nothing to resolve a name through, so the storage
        // scheme is the only address the git host can answer.
        assertThat(boot.gitUrl("system")).isEqualTo(
                "http://dev-qits-githost-goservice:8080/git/8b1f0f0e-9a0c-4c3a-9a5b-000000000001");

        boot.state.projectSlug = "qits";
        boot.state.repositoriesRegistered = true;

        assertThat(boot.gitUrl("system"))
                .isEqualTo("http://dev-qits-githost-goservice:8080/git/qits/qits-system-goservice");
    }

    /** A project with no registration behind it changes nothing. */
    @Test
    void aProjectAloneDoesNotMoveThePushes(@TempDir Path temp) {
        Boot boot = boot(Map.of("QITS_ENV_NAME", "dev"), temp);
        boot.state.repositoryIds.put("qits-system-goservice", "8b1f0f0e-9a0c-4c3a-9a5b-000000000001");
        boot.state.projectSlug = "qits";

        assertThat(boot.gitUrl("system")).isEqualTo(
                "http://dev-qits-githost-goservice:8080/git/8b1f0f0e-9a0c-4c3a-9a5b-000000000001");
    }

    /**
     * The storage id is READ, never re-derived: a rerun addresses the bare it created, whatever an
     * earlier run minted for it.
     */
    @Test
    void aRecordedStorageIdWinsOverTheDefault(@TempDir Path temp) {
        Boot boot = boot(Map.of("QITS_ENV_NAME", "dev"), temp);
        boot.state.repositoryIds.put("qits-system-goservice", "8b1f0f0e-9a0c-4c3a-9a5b-000000000001");

        assertThat(boot.storageId("system")).isEqualTo("8b1f0f0e-9a0c-4c3a-9a5b-000000000001");
        assertThat(boot.gitUrl("system")).isEqualTo(
                "http://dev-qits-githost-goservice:8080/git/8b1f0f0e-9a0c-4c3a-9a5b-000000000001");
    }

    /**
     * <b>A REPOSITORY NOTHING HAS RECORDED IS MINTED ONCE, and the answer is kept.</b> A storage id
     * is a uuid with nothing to derive it from, so a second call that minted again would address a
     * bare this run never created — and {@code git-repos} writes what this answers into
     * {@code .qits-bootstrap.env} before it makes the bare, which is what carries the pairing
     * across a resumed run.
     */
    @Test
    void anUnrecordedRepositoryIsMintedOnceAndRemembered(@TempDir Path temp) {
        Boot boot = boot(Map.of("QITS_ENV_NAME", "dev"), temp);

        String minted = boot.storageId(PlatformModel.EVENTS);

        assertThat(minted).matches("[0-9a-f-]{36}").isNotEqualTo("qits-events-goservice");
        assertThat(boot.storageId(PlatformModel.EVENTS)).isEqualTo(minted);
        assertThat(boot.state.repositoryIds)
                .containsEntry("qits-events-goservice", minted);
        // And two repositories never share one, which a name-shaped id could not have got wrong.
        assertThat(boot.storageId("system")).isNotEqualTo(minted);
    }

    private static final String GITHOST = "http://prod-qits-githost-goservice:8080";

    private static final String NO_SUCH_REPOSITORY = "{\"error\":\"no-such-repository\"}";

    /** The git host's by-name answer: the row alone, without the id beside it that is to go. */
    private static String repositoryRow(String id, String name, String projectSlug) {
        return "{\"repository\":{\"id\":\"" + id + "\",\"name\":\"" + name
                + "\",\"projectSlug\":\"" + projectSlug + "\"}}";
    }

    /**
     * <b>What a project and a name resolve to at the git host</b> — the read {@code git-repos} makes
     * before it decides not to create a repository. Only the git host's own word is a no: any other
     * answer read as one would make a repository a second time.
     */
    @Test
    void onlyTheGitHostsOwnWordSaysARepositoryIsNotThere() {
        assertThat(registered(200, repositoryRow("s-1", "qits-ci-service", "qits"))).contains("s-1");
        assertThat(registered(404, NO_SUCH_REPOSITORY)).isEmpty();

        for (int status : List.of(0, 401, 403, 404, 500, 503)) {
            assertThatThrownBy(() -> registered(status, "no route"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("whether the project qits has a repository qits-ci-service");
        }
        assertThatThrownBy(() -> registered(404, "{\"error\":\"no-such-project\"}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no-such-project");
        for (String unreadable : List.of("", "{}", "<html>", "{\"repositoryId\":\"s-1\"}",
                "{\"repository\":{\"id\":\"s-1\",\"name\":null,\"projectSlug\":\"qits\"}}",
                "{\"repository\":{\"id\":\"s-1\",\"name\":\"qits-ci-service\"}}",
                repositoryRow("", "qits-ci-service", "qits"),
                repositoryRow("s-1", "qits-ci-service", "another"))) {
            assertThatThrownBy(() -> registered(200, unreadable)).as(unreadable)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("does not name one of that project");
        }
    }

    private static Optional<String> registered(int status, String body) {
        return PipelinePhases.registeredStorageId(new Http.Response(status, body), "qits",
                "qits-ci-service");
    }

    /** A git host that holds every repository of the estate, {@code qits-system-goservice} apart. */
    private static CannedHttp githost(Http.Response system) {
        CannedHttp http = new CannedHttp().answer("GET " + GITHOST + "/githost/q/health/ready", 200, "");
        for (String name : eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.estate().repos()) {
            String repo = PlatformModel.repo(name);
            http.answer(byName(repo), 200, repositoryRow("s-" + repo, repo, "qits"));
        }
        http.answer(byName("qits-system-goservice"), system.status(), system.body());
        return http;
    }

    private static String byName(String repo) {
        return "GET " + GITHOST + "/githost/api/projects/qits/repositories/" + repo;
    }

    private static final String ADOPT = "POST " + GITHOST + "/githost/api/projects/qits/repositories/adopt";

    /** A boot at git-repos, over the state file an earlier run left. */
    private Boot reposBoot(CannedHttp http, String stateFile) throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"), stateFile);
        Boot boot = deployBoot(deployDocker(List.of()), http, Map.of());
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        boot.state.repositoriesRegistered = false;
        boot.state.repositoryIds.clear();
        var recorded = new eu.wohlben.qits.cli.bootstrap.platform.BootstrapState(
                temp.resolve(".qits-bootstrap.env"));
        recorded.read();
        recorded.repositoryId("qits-system-goservice")
                .ifPresent(id -> boot.state.repositoryIds.put("qits-system-goservice", id));
        return boot;
    }

    /**
     * <b>A run that stopped between recording an id and registering it goes on with that id</b>, out
     * of the file it left: the bare is asked for at the recorded id and registered under the
     * project's slug. What the git host holds already is not created again.
     */
    @Test
    void anInterruptedRunGoesOnWithTheStorageIdItRecorded() throws Exception {
        CannedHttp http = githost(new Http.Response(404, NO_SUCH_REPOSITORY))
                .answer("PUT " + GITHOST + "/git/" + STORAGE_ID_OF_THE_APP, 200, "{}")
                .answer(ADOPT, 200, "{}");
        Boot boot = reposBoot(http, "REPO_ID_QITS_SYSTEM_GOSERVICE=" + STORAGE_ID_OF_THE_APP + "\n");

        new PipelinePhases(boot).gitRepositories().action().run(new Recorder());

        assertThat(http.calls.stream().filter(call -> !call.startsWith("GET ")
                && !call.startsWith("FORM "))).containsExactly(
                "PUT " + GITHOST + "/git/" + STORAGE_ID_OF_THE_APP, ADOPT);
        assertThat(http.bodies.get(ADOPT)).isEqualTo("{\"repositoryId\":\"" + STORAGE_ID_OF_THE_APP
                + "\",\"name\":\"qits-system-goservice\"}");
        assertThat(boot.gitUrl("system")).isEqualTo(GITHOST + "/git/qits/qits-system-goservice");
        assertThat(recordedState())
                .contains("REPO_ID_QITS_SYSTEM_GOSERVICE=" + STORAGE_ID_OF_THE_APP)
                .contains("REPO_ID_QITS_EVENTS_GOSERVICE=s-qits-events-goservice");
    }

    /** The git host's row wins over an older file, and nothing is created. */
    @Test
    void aRerunTakesOverWhatTheGitHostHolds() throws Exception {
        CannedHttp http = githost(new Http.Response(200,
                repositoryRow("s-held", "qits-system-goservice", "qits")));
        Boot boot = reposBoot(http, "REPO_ID_QITS_SYSTEM_GOSERVICE=" + STORAGE_ID_OF_THE_APP + "\n");

        new PipelinePhases(boot).gitRepositories().action().run(new Recorder());

        assertThat(http.calls).noneMatch(call -> call.startsWith("PUT ") || call.startsWith("POST "));
        assertThat(boot.storageId("system")).isEqualTo("s-held");
        assertThat(recordedState()).contains("REPO_ID_QITS_SYSTEM_GOSERVICE=s-held");
    }

    /** A git host that does not say is asked again by the next run; nothing is created or recorded. */
    @Test
    void aGitHostThatDoesNotSayStopsTheBootBeforeAnythingIsCreated() throws Exception {
        for (Http.Response unsaid : List.of(new Http.Response(503, ""), new Http.Response(200, "{}"))) {
            CannedHttp http = githost(unsaid);
            Boot boot = reposBoot(http, "");

            assertThatThrownBy(() -> new PipelinePhases(boot).gitRepositories().action()
                    .run(new Recorder())).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("qits-system-goservice");

            assertThat(http.calls).noneMatch(call -> call.startsWith("PUT ") || call.startsWith("POST "));
            assertThat(recordedState()).doesNotContain("REPO_ID_QITS_SYSTEM_GOSERVICE");
        }
    }

    /** A name another bare got meanwhile stops the run: the recorded id is not the one behind it. */
    @Test
    void aNameThatBelongsToAnotherBareStopsTheBoot() throws Exception {
        CannedHttp http = githost(new Http.Response(500, ""))
                .answer("PUT " + GITHOST + "/git/" + STORAGE_ID_OF_THE_APP, 201, "{}")
                .answer(ADOPT, 409, "{\"error\":\"name-taken\"}");
        http.answer(byName("qits-system-goservice"), () -> http.calls.contains(ADOPT)
                ? new Http.Response(200, repositoryRow("s-other", "qits-system-goservice", "qits"))
                : new Http.Response(404, NO_SUCH_REPOSITORY));
        Boot boot = reposBoot(http, "REPO_ID_QITS_SYSTEM_GOSERVICE=" + STORAGE_ID_OF_THE_APP + "\n");

        assertThatThrownBy(() -> new PipelinePhases(boot).gitRepositories().action()
                .run(new Recorder())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("name-taken").hasMessageContaining("/git/s-other");
        assertThat(boot.state.repositoriesRegistered).isFalse();
    }

    /** The project the registration phase looks for, in the listing shape qits-projects answers. */
    @Test
    void theQitsProjectIsFoundByNameOrSlugAndNothingElseIs() {
        String listing = """
                {"entries":[
                  {"project":{"id":"p-other","name":"Checkout","slug":"checkout"}},
                  {"project":{"id":"p-qits","name":"qits","slug":"qits"}}
                ]}""";

        assertThat(PipelinePhases.qitsProjectSlug(new eu.wohlben.qits.cli.bootstrap.api.Http.Response(
                200, listing))).contains("qits");
        // The slug is the answer's own, not the name it was matched by, and no id is needed.
        assertThat(PipelinePhases.qitsProjectSlug(new eu.wohlben.qits.cli.bootstrap.api.Http.Response(
                200, "{\"entries\":[{\"project\":{\"name\":\"qits\",\"slug\":\"qits-1\"}}]}")))
                .contains("qits-1");
        // A platform without the project gets no answer: the phase creates it (qits-3398).
        assertThat(PipelinePhases.qitsProjectSlug(new eu.wohlben.qits.cli.bootstrap.api.Http.Response(
                200, "{\"entries\":[]}"))).isEmpty();
        // And an answer that is not one is not read as an empty platform.
        assertThat(PipelinePhases.qitsProjectSlug(new eu.wohlben.qits.cli.bootstrap.api.Http.Response(
                503, ""))).isEmpty();
    }

    /**
     * <b>qits-project creates the qits project when qits-projects holds none</b> (qits-3398): the Go
     * service has no startup self-seed. The create names the project qits, gives it a CNAME of
     * qits.&lt;domain&gt; to node.&lt;domain&gt;, and its answer names the slug the run keeps.
     */
    @Test
    void qitsProjectCreatesTheProjectWhenThereIsNone() throws Exception {
        CannedHttp http = commissioning(new CannedHttp());
        Boot boot = runnerBoot(new ScriptedRunner(command -> ScriptedRunner.ok()), http,
                Map.of("QITS_DOMAIN", "qits-dev.eu"));
        String base = boot.config.projectsUrl();
        assertThat(base).isEqualTo("http://prod-qits-projects-goservice:8080");
        http.answer("GET " + base + "/projects/q/health/ready", 200, "");
        http.answer("GET " + base + "/projects/api/projects", 200, "{\"entries\":[]}");
        http.answer("POST " + base + "/projects/api/projects", 200,
                "{\"project\":{\"id\":\"p-new\",\"name\":\"qits\",\"slug\":\"qits\"},"
                        + "\"wrapper\":{\"id\":\"w-1\",\"name\":\"qits-qits\"}}");
        Ctx ctx = new Ctx();

        new PipelinePhases(boot).qitsProject().action().run(ctx);

        assertThat(eu.wohlben.qits.cli.bootstrap.api.Json.parse(
                http.bodies.get("POST " + base + "/projects/api/projects")))
                .isEqualTo(eu.wohlben.qits.cli.bootstrap.api.Json.parse("{\"name\":\"qits\","
                        + "\"slug\":\"qits\",\"description\":\""
                        + PipelinePhases.PROJECT_DESCRIPTION + "\",\"dns\":{"
                        + "\"domain\":\"qits.qits-dev.eu\",\"type\":\"CNAME\","
                        + "\"value\":\"node.qits-dev.eu\"}}"));
        assertThat(boot.state.projectSlug).isEqualTo("qits");
        assertThat(ctx.note).isEqualTo("qits");
    }

    /** A platform that holds the project is asked for nothing more, and a failed listing creates none. */
    @Test
    void qitsProjectCreatesNothingWhenTheProjectIsThereOrTheListingFails() throws Exception {
        CannedHttp http = commissioning(new CannedHttp());
        Boot boot = runnerBoot(new ScriptedRunner(command -> ScriptedRunner.ok()), http,
                Map.of("QITS_DOMAIN", "qits-dev.eu"));
        String base = boot.config.projectsUrl();
        http.answer("GET " + base + "/projects/q/health/ready", 200, "");
        http.answer("GET " + base + "/projects/api/projects", 200,
                "{\"entries\":[{\"project\":{\"id\":\"p-qits\",\"name\":\"qits\","
                        + "\"slug\":\"qits\"}}]}");

        new PipelinePhases(boot).qitsProject().action().run(new Ctx());

        assertThat(boot.state.projectSlug).isEqualTo("qits");
        assertThat(http.calls).noneMatch(call -> call.startsWith("POST " + base));

        http.answer("GET " + base + "/projects/api/projects", 503, "");
        assertThatThrownBy(() -> new PipelinePhases(boot).qitsProject().action().run(new Ctx()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("503");
        assertThat(http.calls).noneMatch(call -> call.startsWith("POST " + base));
    }

    /**
     * qits-projects gives every project a slug, so an answer without one stops the run: nothing is
     * created a second time, and no slug is guessed.
     */
    @Test
    void qitsProjectStopsAtAProjectWithoutASlug() throws Exception {
        CannedHttp http = commissioning(new CannedHttp());
        Boot boot = runnerBoot(new ScriptedRunner(command -> ScriptedRunner.ok()), http,
                Map.of("QITS_DOMAIN", "qits-dev.eu"));
        String base = boot.config.projectsUrl();
        http.answer("GET " + base + "/projects/q/health/ready", 200, "");
        http.answer("GET " + base + "/projects/api/projects", 200,
                "{\"entries\":[{\"project\":{\"id\":\"p-qits\",\"name\":\"qits\"}}]}");

        assertThatThrownBy(() -> new PipelinePhases(boot).qitsProject().action().run(new Ctx()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("without its slug");
        assertThat(http.calls).noneMatch(call -> call.startsWith("POST " + base));

        http.answer("GET " + base + "/projects/api/projects", 200, "{\"entries\":[]}");
        http.answer("POST " + base + "/projects/api/projects", 200,
                "{\"project\":{\"id\":\"p-new\",\"name\":\"qits\"}}");
        assertThatThrownBy(() -> new PipelinePhases(boot).qitsProject().action().run(new Ctx()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("without its slug");
        assertThat(boot.state.projectSlug).isNull();
    }

    /** Without the slug git-repos asks the git host for nothing: every address holds it. */
    @Test
    void gitRepositoriesStopsWithoutTheProjectsSlug() throws Exception {
        CannedHttp http = githost(new Http.Response(404, NO_SUCH_REPOSITORY));
        Boot boot = reposBoot(http, "");
        boot.state.projectSlug = null;

        assertThatThrownBy(() -> new PipelinePhases(boot).gitRepositories().action()
                .run(new Recorder())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("has no slug on this run");
        assertThat(http.calls).noneMatch(call -> call.startsWith("PUT "));
    }

    /**
     * <b>The registry's credential is asked for as the one client the state file holds</b>
     * (qits-4849): the seed services' secrets are in qits-deployments' registry alone, and no secret
     * is on a command line.
     */
    @Test
    void theRegistryLoginNamesTheOneClientTheStateFileHolds() {
        String lines = String.join("\n", PipelinePhases.registryLoginLines(
                "http://prod-qits-idp-goservice:8080/idp", "registry.qits.qits-dev.eu", "prod",
                "/srv/qits/.qits-bootstrap.env"));

        assertThat(lines).contains("prod-qits-bootstrap").contains("/srv/qits/.qits-bootstrap.env")
                .contains("sed -n 's/^IDP_SECRET_").contains("curlimages/curl -sS -K - \\")
                .contains("http://prod-qits-idp-goservice:8080/idp/api/clients")
                .contains("docker login registry.qits.qits-dev.eu -u <clientId>\n")
                .doesNotContain("artifacts").doesNotContain("<secret>").doesNotContain(" -p ");
    }

    /**
     * <b>The closing report prints the PUBLIC clone url and no other, and it prints it by SLUG.</b>
     * qits-projects matches the project segment by id or slug and the git host passes it through
     * verbatim, so {@code /git/qits/<repo>.git} is the address a person can read and type. {@code /git/<repoId>} is the
     * storage scheme — the deployed git host serves it to qits-projects' client alone — so printing
     * it would be handing a person an address they are refused at.
     */
    @Test
    void theReportPrintsTheProjectScopedCloneUrl(@TempDir Path temp) throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_ENV_NAME", "dev", "QITS_PORT", "8080",
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7")),
                new RunLog(temp.resolve("run.log")), runner);
        boot.state.wrapperDir = temp;
        Ctx ctx = new Ctx();

        new PipelinePhases(boot).summary().action().run(ctx);

        assertThat(ctx.lines).anyMatch(line -> line.startsWith(
                "git host:  https://githost.qits.qits-dev.eu/git/qits/<repo>.git"));
        assertThat(ctx.lines).anyMatch(line -> line.contains(
                "https://githost.qits.qits-dev.eu/git/qits/qits-qits.git"));
        // The address on qits-net is by slug too.
        assertThat(ctx.lines).anyMatch(line -> line.contains(
                "http://dev-qits-githost-goservice:8080/git/qits/<repo>"));
        // And nowhere does it hand a person a storage-scheme address to dial. The line that names
        // /git/<repoId> says what it is; no url printed here is one.
        assertThat(ctx.lines).noneMatch(line -> line.contains("qits-dev.eu/git/<repoId>"));
        assertThat(ctx.lines).noneMatch(line -> line.contains("qits-githost:8080/git/<repoId>"));
    }

    /**
     * <b>The closing report names only PUBLIC hosts for the byte plane</b> (owner ruling
     * 2026-11-05): the registry, the mirror and the git host at {@code <label>.qits.<domain>},
     * reached by this host through the {@code qits0} tunnel {@code host-join} joins (qits-2830) —
     * with no {@code registry-mirrors} advice, no {@code insecure-registries} entry, and no machine
     * name anywhere.
     */
    @Test
    void theReportNamesOnlyPublicHostsAndNoInsecureRegistries(@TempDir Path temp)
            throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_ENV_NAME", "dev", "QITS_PORT", "8080",
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7")),
                new RunLog(temp.resolve("run.log")), runner);
        boot.state.wrapperDir = temp;
        Ctx ctx = new Ctx();

        new PipelinePhases(boot).summary().action().run(ctx);

        assertThat(ctx.lines).anyMatch(line -> line.startsWith("registry:  registry.qits.qits-dev.eu"));
        assertThat(String.join("\n", ctx.lines))
                .contains("its qits0 node tunnel — joined by the host-join phase as the "
                        + "localhost target's")
                .doesNotContain("registry-mirrors")
                .doesNotContain("qits-2830");
        assertThat(ctx.lines).noneMatch(line -> line.contains("\"insecure-registries\""));
        assertThat(ctx.lines).noneMatch(line -> line.matches(
                ".*\\b(registry|mirror|githost)\\.[a-z0-9-]+\\.(localhost|internal)\\b.*"));
        assertThat(ctx.lines).noneMatch(line -> line.contains("http://mirror.")
                || line.contains("http://registry.") || line.contains("http://githost."));
    }

    /**
     * <b>The closing report says where the progress page went</b> when registry-tls-handoff moved it —
     * and says nothing about it when this run moved nothing.
     */
    @Test
    void theReportNamesTheMovedProgressPageOnlyWhenItMoved(@TempDir Path temp) throws Exception {
        for (String moved : new String[] {"http://qits-dev.eu", null}) {
            Boot boot = new Boot(TestConfig.from(Map.of("QITS_ENV_NAME", "dev",
                    "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7")),
                    new RunLog(temp.resolve("run.log")),
                    new ScriptedRunner(command -> ScriptedRunner.ok()));
            boot.state.wrapperDir = temp;
            boot.state.progressMovedTo = moved;
            Ctx ctx = new Ctx();

            new PipelinePhases(boot).summary().action().run(ctx);

            if (moved == null) {
                assertThat(ctx.lines).noneMatch(line -> line.startsWith("progress:"));
            } else {
                assertThat(ctx.lines).anyMatch(line -> line.startsWith(
                        "progress:  the bootstrap's progress page moved to http://qits-dev.eu"));
            }
        }
    }

    /**
     * <b>The preflight advises no mirror any more</b> (qits-2830): a daemon whose
     * {@code registry-mirrors} names {@code mirror.qits.<domain>}, in any spelling docker answers,
     * is told once that the entry gives no cache and can go; any other daemon is told nothing.
     */
    @Test
    void thePreflightSaysAMirrorEntryGivesNoCache() {
        for (String entry : List.of("https://mirror.qits.qits-dev.eu/",
                "https://mirror.qits.qits-dev.eu", "mirror.qits.qits-dev.eu:443")) {
            assertThat(SeedPhases.registryMirrorNote(List.of("https://mirror.gcr.io/", entry),
                    "qits-dev.eu")).get().asString()
                    .contains("registry-mirrors names " + entry)
                    .contains("gives no cache")
                    .contains("dockerd sends no credential to a mirror")
                    .contains("can be removed")
                    .doesNotContain("Add ");
        }
        for (List<String> mirrors : List.of(List.<String>of(),
                List.of("http://mirror.dev.localhost:8080/"), List.of("https://mirror.gcr.io/"),
                List.of("https://mirror.qits.qits-dev.eu.example.org/"))) {
            assertThat(SeedPhases.registryMirrorNote(mirrors, "qits-dev.eu")).isEmpty();
        }
    }

    /** A run that never read the project prints the slug, which this program knows beforehand. */
    @Test
    void theReportNamesTheProjectWhenNothingWasRegistered(@TempDir Path temp) throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_ENV_NAME", "dev", "QITS_PORT", "8080",
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7")),
                new RunLog(temp.resolve("run.log")), runner);
        boot.state.wrapperDir = temp;
        Ctx ctx = new Ctx();

        new PipelinePhases(boot).summary().action().run(ctx);

        assertThat(ctx.lines).anyMatch(line -> line.contains(":8080/git/qits/<repo>"));
        assertThat(ctx.lines).anyMatch(line -> line.contains("/git/qits/<repo>.git"));
    }

    /**
     * <b>A domain platform prints the PROJECT-QUALIFIED app host, flat because the {@code qits}
     * project has environments disabled, and names what it retired.</b>
     * Names are read right to left — {@code <app>[.<env>].<project>.<domain>} — so {@code ci.<domain>}
     * and {@code ci.<env>.<domain>} are both gone, and so is the bare apex as a door: the front
     * door is this platform's own project door, {@code qits.<domain>}, and its login host sits
     * inside it. The blocks the retired no-domain mode printed — a resolver check for
     * {@code *.localhost} browser names and a dead-passkey warning — are gone.
     */
    @Test
    void theReportPrintsTheProjectQualifiedAppHostOnADomainPlatform(@TempDir Path temp)
            throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_ENV_NAME", "dev", "QITS_PORT", "8080",
                "QITS_DOMAIN", "qits-dev.eu", "QITS_PUBLIC_IP", "203.0.113.7")),
                new RunLog(temp.resolve("run.log")), runner);
        boot.state.wrapperDir = temp;
        Ctx ctx = new Ctx();

        new PipelinePhases(boot).summary().action().run(ctx);

        assertThat(ctx.lines).anyMatch(line ->
                line.startsWith("door:      https://qits.qits-dev.eu/"));
        // The edges are retired (qits-3261), and qits-ci with them.
        assertThat(ctx.lines).noneMatch(line -> line.contains("edge") || line.contains(" ci,"));
        assertThat(ctx.lines).anyMatch(line ->
                line.startsWith("sign in:   https://idp.qits.qits-dev.eu/idp/login"));
        // THE qits PROJECT HAS ENVIRONMENTS DISABLED, so no browser name spells the env:
        // idp.dev.qits.qits-dev.eu 404s on such a platform.
        assertThat(ctx.lines).noneMatch(line -> line.contains("idp.dev.qits.qits-dev.eu"));
        // THE LOGIN IS ON THE IDP'S OWN HOST, and no door is given an /idp path: it redirects /
        // and 404s everything else.
        assertThat(ctx.lines).noneMatch(line -> line.contains("https://qits.qits-dev.eu/idp"));
        // The session is the point of the move, so the report says what carries it.
        assertThat(ctx.lines).anyMatch(line -> line.contains("scoped to qits-dev.eu"));
        assertThat(ctx.lines).anyMatch(line ->
                line.contains("https://<app>.qits.qits-dev.eu/"));
        assertThat(ctx.lines).noneMatch(line -> line.contains("https://<app>.dev.qits.qits-dev.eu"));
        // The retired shapes are NAMED rather than left out: a person who knew the old platform
        // will type them, and a report that says nothing about them reads as a broken edge.
        assertThat(ctx.lines).anyMatch(line ->
                line.contains("<app>.qits-dev.eu and <app>.dev.qits-dev.eu are retired"));
        assertThat(ctx.lines).anyMatch(line ->
                line.contains("and so is the bare apex qits-dev.eu"));
        // Another project's hosts have the same shape with its own slug.
        assertThat(ctx.lines).anyMatch(line ->
                line.contains("<app>.<env>.<project>.qits-dev.eu"));
        // Both depths of this project are on the idp's return list whatever its shape: it is an
        // allow-list, not a router.
        assertThat(ctx.lines).anyMatch(line ->
                line.contains("*.qits.qits-dev.eu and *.dev.qits.qits-dev.eu"));
        // No browser name under *.localhost: no hosts-file fallback and no passkey warning.
        assertThat(ctx.lines).noneMatch(line -> line.contains("getent hosts"));
        assertThat(ctx.lines).noneMatch(line -> line.startsWith("passkeys:"));
        assertThat(ctx.lines).noneMatch(line -> line.contains("qits.localhost"));
    }

    /**
     * <b>Which replays the pinned-tag replay is for</b>, as a rule rather than a list: every replay
     * that is not a {@link SeedPhases#SEED_LIBRARIES} entry. A seed library's pinned versions are
     * already in the store — the maven publishes of phase 1 put them there out of the same closure
     * — so replaying its older tags would cost a ci run per tag for bytes the registry has.
     */
    @Test
    void theSeedLibrariesAreExcludedFromThePinnedTagReplay() {
        List<String> replays = ESTATE.order().replays();

        // The seed libraries that are replays too: being seed-built is no exemption from the
        // newest release's replay (qits-3), only from the older pinned tags'.
        assertThat(replays).filteredOn(SeedPhases.SEED_LIBRARIES::contains)
                .containsExactly("integrations-quarkus");
        // githost is a deploy; the retired container orchestrator is none (qits-4264).
        assertThat(ESTATE.deploys()).contains(PlatformModel.GITHOST).doesNotContain("containers");
        assertThat(replays).filteredOn(name -> !SeedPhases.SEED_LIBRARIES.contains(name))
                .containsExactlyInAnyOrder(
                        "integrations-angular", "oci-workspace", "workspace-godaemon",
                        "oci",
                        "integrations-golib", "eventstream-golib",
                        // The Go workspaces service pins it (qits-3354).
                        "system-golib");
    }

    // --- what a release publishes ------------------------------------------------------------


    /**
     * <b>What each replay's run leaves behind, addressed by the RELEASE version</b>: the maven,
     * npm and docker artifacts its {@code release.yml} declares. The image publishers tag with the
     * version itself, which is what makes the question answerable; the npm pair publishes one
     * version per release tag, so it answers like the rest.
     */
    @Test
    void everyReplaySaysWhatItsRunPublishes() {
        assertThat(ESTATE.publishes("oci-workspace")).containsExactly(
                new Coordinate(Ecosystem.DOCKER, "qits/workspace-base"));
        assertThat(ESTATE.publishes("workspace-godaemon")).containsExactly(
                new Coordinate(Ecosystem.DOCKER, "qits/workspace"));
        assertThat(ESTATE.publishes("containers-driver")).containsExactly(
                new Coordinate(Ecosystem.MAVEN, "eu.wohlben.qits:qits-containers-driver"));
        // Every jar of the reactor, not one standing for it: a run that died half way published
        // half of what the replay owes.
        assertThat(ESTATE.publishes("integrations-quarkus")).contains(
                new Coordinate(Ecosystem.MAVEN, "eu.wohlben.qits:qits-auth-core"),
                new Coordinate(Ecosystem.MAVEN, "eu.wohlben.qits:qits-db-core"));
        assertThat(ESTATE.publishes("integrations-angular")).containsExactly(
                new Coordinate(Ecosystem.NPM, "@qits/angular"));
        // Every replay the plan makes a phase for publishes something addressable.
        assertThat(ESTATE.order().replays())
                .allSatisfy(name -> assertThat(ESTATE.publishes(name)).isNotEmpty());
    }

    /**
     * <b>A {@code publish: if-changed} artifact is never "missing" at a release version.</b> A
     * release that found a module unchanged publishes nothing for it at its own version, and asking
     * the registry for that exact version would call the release unpublished and rebuild it on every
     * boot. Its other artifacts are still asked about; with nothing left to ask, the tag is the
     * evidence.
     */
    @Test
    void anIfChangedArtifactIsNotAskedForAtTheReleaseVersion() {
        // No replay declares one conditional since qits-runner-javalib retired (qits-4858).
        assertThat(ESTATE.order().replays())
                .allSatisfy(name -> assertThat(ESTATE.publishedIfChanged(name)).as(name).isEmpty());
        Coordinate protocol = new Coordinate(Ecosystem.MAVEN, "eu.wohlben.qits:qits-x-protocol");
        Coordinate image = new Coordinate(Ecosystem.DOCKER, "qits/x");
        assertThat(PipelinePhases.askable(java.util.Set.of(image, protocol),
                java.util.Set.of(protocol))).containsExactly(image);
        assertThat(PipelinePhases.askable(java.util.Set.of(protocol),
                java.util.Set.of(protocol))).isEmpty();
    }

    /**
     * The Distribution API lives at the SERVICE root and not under {@code /artifacts} — measured on
     * the live store, where the second spelling answers 404 and the first 200.
     */
    @Test
    void theRegistryIsAskedAtTheDistributionApiRoot() {
        assertThat(eu.wohlben.qits.cli.bootstrap.api.ArtifactsApi.manifestUrl(
                "http://prod-qits-artifacts:8080", "qits/workspace-base", "2026.905.92439"))
                .isEqualTo("http://prod-qits-artifacts:8080/v2/qits/workspace-base/manifests/"
                        + "2026.905.92439");
        assertThat(new eu.wohlben.qits.cli.bootstrap.api.ArtifactsApi(
                new Http(), "http://prod-qits-artifacts:8080/artifacts").registryBase())
                .isEqualTo("http://prod-qits-artifacts:8080");
    }

    /**
     * <b>An npm version is probed at its TARBALL</b> — the path {@code npm ci} fetches and the one
     * a failing install's 404 names. This registry does not serve {@code <package>/<version>}
     * (measured: 404 for a version its own packument lists), and the file name drops the scope.
     */
    @Test
    void anNpmVersionIsAskedForAtTheTarballItsInstallWouldFetch() {
        assertThat(eu.wohlben.qits.cli.bootstrap.api.ArtifactsApi.npmTarballUrl(
                "http://prod-qits-artifacts:8080/artifacts", "@qits/ui-components",
                "2026.902.204627"))
                .isEqualTo("http://prod-qits-artifacts:8080/artifacts/npm/npm/@qits/ui-components"
                        + "/-/ui-components-2026.902.204627.tgz");
    }






    // --- the images a run is started from --------------------------------------------------------

    private static final String PIN = "2026.930.132340";

    /**
     * Where the store's manifests are READ: its alias, for the whole run — qits-artifacts is
     * {@code exposure: private}, so the latch never moves it (qits-2811). The pushes still go to
     * {@code registry.qits.<domain>}, the host daemon's name, once registry-ready proves it.
     */
    private static final String MANIFESTS = "GET http://prod-qits-artifacts-goservice:8080/v2/";

    private static final List<String> STORE_IMAGES = List.of(
            "qits/build-images/ci-base/manifests/latest",
            "qits/build-images/maven-base/manifests/latest",
            "qits/build-images/userflows-base/manifests/latest",
            "qits/build-images/node-base/manifests/latest",
            "qits/build-images/node-docker-base/manifests/latest",
            "qits/build-images/ci-slot/manifests/latest",
            "qits/build-images/release-tools/manifests/latest",
            "qits/qits-system-runner-go/manifests/" + PIN);

    /**
     * A boot whose system checkout pins the target's runner, with the process runner and the http
     * in hand. The ci checkout is there too, pinning nothing a phase here reads.
     */
    private Boot runnerBoot(ScriptedRunner runner, CannedHttp http, Map<String, String> env)
            throws Exception {
        Map<String, String> config = new java.util.HashMap<>(env);
        config.put("QITS_SRC", temp.resolve("src").toString());
        Boot boot = new Boot(TestConfig.from(config), new RunLog(temp.resolve("run.log")), runner,
                http);
        boot.state.srcDir = temp.resolve("src");
        boot.state.wrapperDir = temp;
        Path ci = Files.createDirectories(boot.state.repoDir("ci"));
        Files.writeString(ci.resolve("pom.xml"), "<project><properties>"
                + "</properties></project>", StandardCharsets.UTF_8);
        writeRunnerPin(boot, PIN);
        // The bootstrap's own pair, as idp-bootstrap-client records it: a publish commissions its
        // credential with it, gate on or off.
        boot.state.bootstrapClientId = "prod-qits-bootstrap";
        boot.state.bootstrapSecret = "boot";
        // qits-dns's upstreams come from this text, never the test host's own file, and
        // the private probes' helper is named rather than read off /etc/hostname.
        boot.resolvConf = () -> RESOLV_CONF;
        boot.probeImage = () -> PAYLOAD_IMAGE;
        // No test asks a real name server.
        boot.zoneServers = zoneAnswers(List.of(List.of(IDP_VIP)));
        boot.recordTtl = Duration.ZERO;
        // The checkouts here hold no go.mod.
        boot.nameSources(new eu.wohlben.qits.cli.bootstrap.platform.SourceNames("qits.qits-dev.eu"));
        return boot;
    }

    // --- qits-dns, as docker answers its lookup (qits-2811) -----------------------------

    /** docker on a user-defined network: the embedded resolver, and the host's upstreams. */
    private static final String RESOLV_CONF = """
            nameserver 127.0.0.11
            options ndots:0
            # ExtServers: [host(127.0.0.53) 1.1.1.1 9.9.9.9]
            """;

    private static final String EDGE_VIP = "10.231.0.5";

    /** The runner's and the probe helper's {@code --dns} list: the VIP, then the upstreams. */
    private static final List<String> EDGE_DNS = List.of(EDGE_VIP, "1.1.1.1", "9.9.9.9");

    private static final String PAYLOAD_IMAGE = "qits-bootstrap:0123abcd";

    /** What {@code docker create} prints: the id the join and the start are addressed by. */
    private static final String CREATED_ID = "0f1e2d3c4b5a69788796a5b4c3d2e1f0";

    /**
     * The resolver lookup, answered: qits-private and its subnet, one qits-dns service and its VIP
     * on the overlay. Null for any other command.
     */
    private static ProcessResult resolverEdge(String line) {
        if (line.startsWith("docker network inspect --format {{.Id}} qits-private")) {
            return ScriptedRunner.ok("ovl0123456789");
        }
        if (line.startsWith("docker network inspect --format {{range .IPAM.Config}}")) {
            return ScriptedRunner.ok("10.231.0.0/20 ");
        }
        if (line.startsWith("docker service ls -q --filter label="
                + "qits.platform.deployments.app-name=qits-dns")) {
            return ScriptedRunner.ok("svcdns01");
        }
        if (line.startsWith("docker service inspect")) {
            return ScriptedRunner.ok("ovl0123456789 " + EDGE_VIP + "/20");
        }
        return null;
    }

    /** {@link #resolverEdge}, and a {@code docker create} that prints {@link #CREATED_ID}. */
    private static ProcessResult edgeAndCreate(String line) {
        if (line.startsWith("docker create ")) {
            return ScriptedRunner.ok(CREATED_ID);
        }
        if (line.equals("docker info --format {{.Name}}")) {
            return ScriptedRunner.ok("Platform-Host.example.org");
        }
        return resolverEdge(line);
    }

    /**
     * A boot that has passed {@code registry-ready}: the domain is set and the {@code registry}
     * label is proven, so a push to {@code registry.qits.<domain>} is allowed — which is the only
     * state a push phase ever runs in. The store is still READ at its alias: it is private
     * (qits-2811).
     */
    private Boot pushBoot(ScriptedRunner runner, CannedHttp http, Map<String, String> env)
            throws Exception {
        Map<String, String> config = new java.util.HashMap<>(env);
        config.putAll(DOMAIN);
        Boot boot = runnerBoot(runner, http, config);
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        boot.addresses.ready(List.of(Boot.REGISTRY_LABEL));
        return boot;
    }

    /** An idp that answers, commissions a publishing credential and mints for it. */
    static CannedHttp commissioning(CannedHttp http) {
        return http.answer("GET http://prod-qits-idp-goservice:8080/idp/q/health/ready", 200, "")
                .answer("FORM http://prod-qits-idp-goservice:8080/idp/token", 200,
                        "{\"access_token\":\"publish-token\",\"expires_in\":3600}")
                .answer("POST http://prod-qits-idp-goservice:8080/idp/api/clients", 201,
                        "{\"clientId\":\"dyn-bootstrap-publish-1\",\"secret\":\"s3cr3t-pair\"}");
    }

    /** A store that answers 200 for the listed manifests and 404 for the rest. */
    private static CannedHttp store(List<String> held) {
        CannedHttp http = commissioning(new CannedHttp());
        for (String image : STORE_IMAGES) {
            http.answer(MANIFESTS + image, held.contains(image) ? 200 : 404, "");
        }
        return http;
    }

    /**
     * <b>A cold store: all eight are pushed, under the registry host, with the publishing pair in a
     * config of the phase's own.</b> The credential is a file the command names — never an
     * argument — it is the pair docker's token dance needs, and the directory is gone when the
     * phase ends.
     */
    @Test
    void aColdStoreIsPushedEveryStepImageAndTheTargetsRunnerImage() throws Exception {
        List<String> configs = new ArrayList<>();
        ScriptedRunner runner = new ScriptedRunner(command -> {
            if (command.contains("push")) {
                try {
                    configs.add(Files.readString(Path.of(command.get(2)).resolve("config.json")));
                } catch (java.io.IOException e) {
                    configs.add("unreadable: " + e);
                }
            }
            return ScriptedRunner.ok();
        });
        CannedHttp http = store(List.of())
                .answer("GET http://prod-qits-idp-goservice:8080/idp/q/health/ready", 200, "")
                .answer("FORM http://prod-qits-idp-goservice:8080/idp/token", 200,
                        "{\"access_token\":\"read-token\",\"expires_in\":3600}")
                .answer("POST http://prod-qits-idp-goservice:8080/idp/api/clients", 201,
                        "{\"clientId\":\"dyn-bootstrap-publish-1\",\"secret\":\"s3cr3t-pair\"}");
        Boot boot = pushBoot(runner, http, Map.of());
        boot.state.bootstrapClientId = "prod-qits-bootstrap";
        boot.state.bootstrapSecret = "boot";
        Recorder ctx = new Recorder();

        new PipelinePhases(boot).imagesPublish().action().run(ctx);

        List<List<String>> pushes = runner.argv.stream()
                .filter(command -> command.contains("push")).toList();
        assertThat(pushes).hasSize(8).allSatisfy(command -> {
            assertThat(command).hasSize(5);
            assertThat(command.subList(0, 2)).containsExactly("docker", "--config");
            assertThat(command.get(3)).isEqualTo("push");
        });
        assertThat(pushes.stream().map(List::getLast)).containsExactly(
                "registry.qits.qits-dev.eu/qits/build-images/ci-base:latest",
                "registry.qits.qits-dev.eu/qits/build-images/maven-base:latest",
                "registry.qits.qits-dev.eu/qits/build-images/userflows-base:latest",
                "registry.qits.qits-dev.eu/qits/build-images/node-base:latest",
                "registry.qits.qits-dev.eu/qits/build-images/node-docker-base:latest",
                "registry.qits.qits-dev.eu/qits/build-images/ci-slot:latest",
                "registry.qits.qits-dev.eu/qits/build-images/release-tools:latest",
                "registry.qits.qits-dev.eu/qits/qits-system-runner-go:" + PIN);
        // The config names the registry host and carries the pair as docker login would.
        String auth = java.util.Base64.getEncoder().encodeToString(
                "dyn-bootstrap-publish-1:s3cr3t-pair".getBytes(StandardCharsets.UTF_8));
        assertThat(configs).hasSize(8).allSatisfy(config -> assertThat(config)
                .contains("\"registry.qits.qits-dev.eu\"").contains(auth));
        // Neither the secret nor its base64 is on a command line or in the log.
        assertThat(runner.lines()).noneMatch(line -> line.contains("s3cr3t-pair")
                || line.contains(auth));
        assertThat(ctx.logs).noneMatch(line -> line.contains("s3cr3t-pair") || line.contains(auth));
        // And a line docker echoed either back on would be masked.
        Cmd push = runner.cmds.stream().filter(cmd -> cmd.command().contains("push")).findFirst()
                .orElseThrow();
        assertThat(push.maskText("denied for s3cr3t-pair / " + auth)).isEqualTo(
                "denied for *** / ***");
        // The directory is the phase's own and is gone with it.
        assertThat(Path.of(pushes.getFirst().get(2))).doesNotExist();
    }

    /** What the store holds is left alone — every rerun, and every live platform. */
    @Test
    void aStoreThatHoldsEveryImageIsPushedNothing() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Boot boot = pushBoot(runner, store(STORE_IMAGES), Map.of());

        assertThatThrownBy(() -> new PipelinePhases(boot).imagesPublish().action()
                .run(new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("the registry holds all 8 images");
        assertThat(runner.argv).allMatch(command -> command.getFirst().equals("git"));
    }

    /** Only the missing ones are pushed: a released {@code :latest} is never written over. */
    @Test
    void onlyTheImagesTheStoreLacksArePushed() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok());
        Boot boot = pushBoot(runner, store(STORE_IMAGES.subList(0, 7)),
                Map.of("QITS_MACHINE_AUTH", "0"));

        new PipelinePhases(boot).imagesPublish().action().run(new Recorder());

        assertThat(runner.argv.stream().filter(command -> command.contains("push"))
                .map(List::getLast))
                .containsExactly("registry.qits.qits-dev.eu/qits/qits-system-runner-go:" + PIN);
    }

    /** An image that is nowhere stops the boot and says which flag hid its build. */
    @Test
    void anImageThatIsNeitherStoredNorBuiltStopsTheBoot() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command ->
                command.contains("inspect") ? ScriptedRunner.failed("No such image")
                        : ScriptedRunner.ok());
        Boot boot = pushBoot(runner, store(List.of()), Map.of("QITS_MACHINE_AUTH", "0"));

        assertThatThrownBy(() -> new PipelinePhases(boot).imagesPublish().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("registry.qits.qits-dev.eu/qits/build-images/ci-base:latest")
                .hasMessageContaining("rerun without QITS_SKIP_BUILD");
        assertThat(runner.argv).noneMatch(command -> command.contains("push"));
    }

    // --- the seed images, at their release tag ---------------------------------------------------

    private static final String RELEASE = "2026.930.120000";

    /** git answers every seed-deployed checkout with one release tag, docker answers everything. */
    private static ScriptedRunner seedImagesDocker(boolean localImages) {
        return new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("git -C") && line.contains(" tag --list")) {
                return ScriptedRunner.ok(RELEASE, "not-a-release");
            }
            if (line.startsWith("docker image inspect")) {
                return localImages ? ScriptedRunner.ok("sha256:abc")
                        : ScriptedRunner.failed("No such image");
            }
            return ScriptedRunner.ok();
        });
    }

    /** A store that answers 404 for every seed-deployed image except the listed applications. */
    private static CannedHttp seedStore(Map<String, Integer> answers) {
        CannedHttp http = commissioning(new CannedHttp());
        for (String name : eu.wohlben.qits.cli.bootstrap.platform.PlatformModel.SEED_DEPLOYED) {
            String application = eu.wohlben.qits.cli.bootstrap.platform.PlatformModel
                    .application(name);
            http.answer(MANIFESTS + "qits/" + application + "/manifests/" + RELEASE,
                    answers.getOrDefault(name, 404), "");
        }
        return http;
    }

    /**
     * <b>A cold store: every seed-deployed application's seed build goes in under the name the
     * deployer pulls</b> — {@code qits/<application>:<release>}, tagged from
     * {@code qits/<name>:latest} and pushed with the publishing credential. The version is the
     * checkout's newest RELEASE tag, never a stand-in: the deployer reads the spec at that tag.
     */
    @Test
    void aColdStoreIsPushedEverySeedDeployedImageAtItsReleaseTag() throws Exception {
        ScriptedRunner runner = seedImagesDocker(true);
        Boot boot = pushBoot(runner, seedStore(Map.of()), Map.of("QITS_MACHINE_AUTH", "0"));

        new PipelinePhases(boot).seedImagesPublish().action().run(new Recorder());

        assertThat(runner.lines()).contains(
                "docker tag qits/idp:latest registry.qits.qits-dev.eu/qits/qits-idp-goservice:" + RELEASE,
                "docker tag qits/artifacts-goservice:latest registry.qits.qits-dev.eu/qits/qits-artifacts-goservice:"
                        + RELEASE);
        // No edge image: the edge is retired (qits-3273).
        assertThat(runner.lines()).noneMatch(line -> line.contains("qits/edge"));
        assertThat(runner.argv.stream().filter(command -> command.contains("push"))
                .map(List::getLast)).containsExactly(
                "registry.qits.qits-dev.eu/qits/qits-idp-goservice:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-certificates-goservice:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-projects-goservice:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-workspaces-goservice:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-events-goservice:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-dns:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-githost-goservice:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-system-go:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-network-access-goservice:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-onboarding:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-gateway:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-maintenance-goservice:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-release:" + RELEASE,
                "registry.qits.qits-dev.eu/qits/qits-artifacts-goservice:" + RELEASE);
        // The deployer's own image is not among them: its deployment stays last of the train.
        assertThat(runner.lines()).noneMatch(line -> line.contains("qits-deployments:"));
    }

    /**
     * <b>What the store holds is never written over</b> — on a live platform that tag holds what
     * a release run published, and a seed build over it would be a placeholder over a release.
     */
    @Test
    void aSeedImageTheStoreHoldsIsLeftAlone() throws Exception {
        ScriptedRunner runner = seedImagesDocker(true);
        Map<String, Integer> held = new java.util.HashMap<>();
        eu.wohlben.qits.cli.bootstrap.platform.PlatformModel.SEED_DEPLOYED.stream()
                .filter(name -> !name.equals("system")).forEach(name -> held.put(name, 200));
        Boot boot = pushBoot(runner, seedStore(held), Map.of("QITS_MACHINE_AUTH", "0"));

        new PipelinePhases(boot).seedImagesPublish().action().run(new Recorder());

        assertThat(runner.argv.stream().filter(command -> command.contains("push"))
                .map(List::getLast))
                .containsExactly("registry.qits.qits-dev.eu/qits/qits-system-go:" + RELEASE);

        ScriptedRunner again = seedImagesDocker(true);
        eu.wohlben.qits.cli.bootstrap.platform.PlatformModel.SEED_DEPLOYED
                .forEach(name -> held.put(name, 200));
        Boot rerun = pushBoot(again, seedStore(held), Map.of("QITS_MACHINE_AUTH", "0"));
        assertThatThrownBy(() -> new PipelinePhases(rerun).seedImagesPublish().action()
                .run(new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("the registry holds all 14 seed-deployed images");
        assertThat(again.lines()).noneMatch(line -> line.startsWith("docker tag")
                || line.contains(" push "));
    }

    /**
     * <b>A store that does not SAY is not a store that lacks the image.</b> Only a 404 is "not
     * there"; anything else stops the phase before one push, because the tag may hold a release.
     */
    @Test
    void aStoreThatDoesNotAnswerIsPushedNothing() throws Exception {
        ScriptedRunner runner = seedImagesDocker(true);
        Boot boot = pushBoot(runner, seedStore(Map.of(PlatformModel.PROJECTS, 503)),
                Map.of("QITS_MACHINE_AUTH", "0"));

        assertThatThrownBy(() -> new PipelinePhases(boot).seedImagesPublish().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits/qits-projects-goservice:" + RELEASE)
                .hasMessageContaining("503");
        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker tag")
                || line.contains(" push "));
    }

    /** A seed build that is on neither side stops the boot and names the flag that hid it. */
    @Test
    void aSeedImageThatIsNeitherStoredNorBuiltStopsTheBoot() throws Exception {
        ScriptedRunner runner = seedImagesDocker(false);
        Boot boot = pushBoot(runner, seedStore(Map.of()), Map.of("QITS_MACHINE_AUTH", "0"));

        assertThatThrownBy(() -> new PipelinePhases(boot).seedImagesPublish().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits/idp:latest")
                .hasMessageContaining("rerun without QITS_SKIP_BUILD");
        assertThat(runner.lines()).noneMatch(line -> line.contains(" push "));
    }

    // --- step two: the seed images, put live by the deployer ------------------------------------
    //
    // Driven like the runner phases below: git and docker over a scripted runner, the deployer and
    // the idp over a canned http. The deployment listing is a supplier, so a test can have it
    // change the moment the door is posted — which is what the deployer does.

    private static final String DEPLOYMENTS =
            "GET http://prod-qits-deployments-goservice:8080/deployments/api/deployments?environmentId=prod";

    private static final String DOOR =
            "POST http://prod-qits-deployments-goservice:8080/deployments/api/events/software-released";

    private static final String MAIN_SHA = "5ee5ee5ee5ee5ee5ee5ee5ee5ee5ee5ee5ee5ee5";

    private static final String STORAGE_ID_OF_THE_APP = "8b1f0f0e-9a0c-4c3a-9a5b-000000000001";

    /** One deployment row, as the deployer's listing answers it. */
    private static String deploymentRow(String id, String application, String version,
                                        String status, String container) {
        return "{\"id\":\"" + id + "\",\"applicationName\":\"" + application + "\",\"version\":\""
                + version + "\",\"status\":\"" + status + "\",\"containerName\":\"" + container
                + "\",\"detail\":\"\"}";
    }

    private static Http.Response deployments(String... rows) {
        return new Http.Response(200, "{\"deployments\":[" + String.join(",", rows) + "]}");
    }

    /**
     * git answers every checkout with {@link #RELEASE} and {@link #MAIN_SHA}, a push is accepted,
     * and {@code docker ps} lists the given containers as {@code name|status}.
     */
    private static ScriptedRunner deployDocker(List<String> containers) {
        return new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("git -C") && line.contains(" tag --list")) {
                return ScriptedRunner.ok(RELEASE);
            }
            if (line.startsWith("git -C") && line.contains(" rev-list")) {
                return ScriptedRunner.ok(MAIN_SHA);
            }
            if (line.startsWith("docker ps --format")) {
                return ScriptedRunner.ok(containers.toArray(new String[0]));
            }
            if (line.startsWith("docker network inspect --format {{.Id}} qits-private")) {
                return ScriptedRunner.ok("ovl0123456789");
            }
            if (line.startsWith("docker service ls -q --filter label=")) {
                return ScriptedRunner.ok("svc01");
            }
            if (line.startsWith("docker service inspect") && line.endsWith("svc01")) {
                return ScriptedRunner.ok("ovl0123456789 " + IDP_VIP + "/20");
            }
            return ScriptedRunner.ok();
        });
    }

    /** A boot past git-repos and environment, with a bootstrap client and a fast poll. */
    private Boot deployBoot(ScriptedRunner runner, CannedHttp http, Map<String, String> env)
            throws Exception {
        Map<String, String> config = new java.util.HashMap<>(env);
        config.putIfAbsent("QITS_POLL_INTERVAL", "PT0.001S");
        config.putIfAbsent("QITS_DEPLOY_TIMEOUT", "PT0.3S");
        config.put("QITS_DOMAIN", "qits-dev.eu");
        config.put("QITS_DNS_HETZNER_TOKEN", HETZNER_TOKEN);
        // The zone holds the application's private name already (qits-4838).
        http.answer(zonePage("private"), 200,
                rrsets(null, owned("system.qits", "A", IDP_VIP, "private", 60)));
        http.answer(zonePage("public"), 200, rrsets(null));
        http.answer("FORM http://prod-qits-idp-goservice:8080/idp/token", 200,
                "{\"access_token\":\"bootstrap-bearer\",\"expires_in\":3600}");
        Boot boot = runnerBoot(runner, http, config);
        boot.state.bootstrapClientId = "prod-qits-bootstrap";
        boot.state.bootstrapSecret = "boot";
        boot.state.projectSlug = "qits";
        boot.state.repositoriesRegistered = true;
        boot.state.repositoryIds.put("qits-system-goservice", STORAGE_ID_OF_THE_APP);
        return boot;
    }

    private String recordedState() throws Exception {
        Path file = temp.resolve(".qits-bootstrap.env");
        return Files.exists(file) ? Files.readString(file) : "";
    }

    private static final String ENVIRONMENTS =
            "http://prod-qits-deployments-goservice:8080/deployments/api/environments";

    /** The listing has no ids: the environment is found, and named, by its name (qits-4900). */
    @Test
    void anEnvironmentThatStandsIsReconciledByItsName() throws Exception {
        CannedHttp http = new CannedHttp()
                .answer("GET " + ENVIRONMENTS, 200,
                        "{\"environments\":[{\"name\":\"prod\",\"platform\":true}]}")
                .answer("PATCH " + ENVIRONMENTS + "/prod", 200, "{}");

        new PipelinePhases(deployBoot(deployDocker(List.of()), http, Map.of())).environment()
                .action().run(new Recorder());

        assertThat(http.bodies.get("PATCH " + ENVIRONMENTS + "/prod"))
                .isEqualTo("{\"platform\":true}");
        assertThat(http.calls).doesNotContain("POST " + ENVIRONMENTS);
    }

    /** A 409 is an environment made since the listing: listed again, then reconciled. */
    @Test
    void anEnvironmentIsCreatedAndOneMadeMeanwhileIsReconciled() throws Exception {
        for (int status : List.of(201, 409)) {
            CannedHttp http = new CannedHttp()
                    .answer("POST " + ENVIRONMENTS, status, "{}")
                    .answer("PATCH " + ENVIRONMENTS + "/prod", 200, "{}");
            http.answer("GET " + ENVIRONMENTS, () -> new Http.Response(200,
                    http.calls.contains("POST " + ENVIRONMENTS)
                            ? "{\"environments\":[{\"name\":\"prod\",\"platform\":true}]}"
                            : "{\"environments\":[]}"));

            new PipelinePhases(deployBoot(deployDocker(List.of()), http, Map.of())).environment()
                    .action().run(new Recorder());

            assertThat(http.calls.contains("PATCH " + ENVIRONMENTS + "/prod"))
                    .isEqualTo(status == 409);
        }
    }

    /**
     * <b>A COLD PLATFORM: the seed image goes live through the manual door, at its real
     * version.</b> Main and the tag are pushed quietly first — the deployer reads the spec at that
     * tag, name-addressed — and the application is RECORDED as seed-deployed before the door is
     * posted, because from that moment its release run's own SoftwareRelease deploys nothing.
     */
    @Test
    void aColdPlatformGetsTheSeedImageDeployedAtItsReleaseTagThroughTheManualDoor()
            throws Exception {
        ScriptedRunner runner = deployDocker(List.of());
        List<String> recordedAtTheDoor = new ArrayList<>();
        boolean[] posted = {false};
        CannedHttp http = new CannedHttp();
        http.answer(DEPLOYMENTS, () -> posted[0]
                ? deployments(deploymentRow("d-1", "qits-system-go", RELEASE, "ACTIVE", "prod-qits-system-go.1"))
                : deployments());
        http.answer(DOOR, () -> {
            posted[0] = true;
            try {
                recordedAtTheDoor.add(recordedState());
            } catch (Exception e) {
                recordedAtTheDoor.add("unreadable: " + e);
            }
            return new Http.Response(202, "");
        });
        Boot boot = deployBoot(runner, http, Map.of());
        Recorder ctx = new Recorder();

        new PipelinePhases(boot).seedDeploy("system").action().run(ctx);

        assertThat(runner.lines()).anyMatch(line -> line.contains(" push -o qits.token=")
                && line.endsWith("main:refs/heads/main"));
        assertThat(runner.lines()).anyMatch(line -> line.contains(" push -o qits.token=")
                && line.endsWith("refs/tags/" + RELEASE));
        assertThat(http.calls.stream().filter(DOOR::equals)).hasSize(1);
        assertThat(http.bodies.get(DOOR)).isEqualTo("{\"repoId\":\"" + STORAGE_ID_OF_THE_APP
                + "\",\"projectId\":\"qits\",\"repoName\":\"qits-system-goservice\","
                + "\"application\":\"qits-system-go\",\"version\":\"" + RELEASE + "\"}");
        // qits:system: the bootstrap's own client, on the platform audience.
        assertThat(http.headers.get(DOOR)).containsEntry("Authorization", "Bearer bootstrap-bearer");
        assertThat(recordedAtTheDoor).singleElement().asString()
                .contains("SEED_DEPLOYED_QITS_SYSTEM_GO=" + RELEASE);
        assertThat(ctx.logs).noneMatch(line -> line.startsWith("!! "));
        // Nothing is built: step two asks qits-ci for nothing at all.
        assertThat(http.calls).noneMatch(call -> call.contains("-qits-ci:"));
    }

    /**
     * An application already live at this version was not put there by a seed deploy — it runs a
     * release. Nothing is handed over, and nothing is recorded: the train must not redeploy it.
     */
    @Test
    void anApplicationAlreadyLiveAtItsReleaseIsNeitherDeployedNorRecorded() throws Exception {
        ScriptedRunner runner = deployDocker(List.of("prod-qits-system-go.1.abc|Up 3 hours (healthy)"));
        CannedHttp http = new CannedHttp().answer(DEPLOYMENTS, 200, deployments(
                deploymentRow("d-0", "qits-system-go", RELEASE, "ACTIVE", "prod-qits-system-go.1.abc")).body());
        Boot boot = deployBoot(runner, http, Map.of());

        new PipelinePhases(boot).seedDeploy("system").action().run(new Recorder());

        assertThat(http.calls).doesNotContain(DOOR);
        assertThat(recordedState()).doesNotContain("SEED_DEPLOYED_");
    }

    /** The swarm driver's row names the service, and docker lists its task (qits-4839). */
    @Test
    void aServiceAlreadyLiveAtItsReleaseIsNotDeployedAgain() throws Exception {
        for (String task : List.of("prod-qits-system-go.1.abc|Up 3 hours (healthy)",
                "prod-qits-system-go-other.1.abc|Up 3 hours (healthy)")) {
            CannedHttp http = new CannedHttp().answer(DOOR, 202, "");
            http.answer(DEPLOYMENTS, () -> deployments(deploymentRow(
                    http.calls.contains(DOOR) ? "d-1" : "d-0", "qits-system-go", RELEASE, "ACTIVE",
                    "prod-qits-system-go")));
            Boot boot = deployBoot(deployDocker(List.of(task)), http, Map.of());

            new PipelinePhases(boot).seedDeploy("system").action().run(new Recorder());

            // Another service's task whose name only starts the same is no proof.
            assertThat(http.calls.contains(DOOR)).as(task).isEqualTo(task.contains("-other"));
        }
    }

    /** A listing the deployer does not give is not "nothing is deployed": nothing is handed over. */
    @Test
    void aDeployerThatDoesNotListIsHandedNothing() throws Exception {
        for (Http.Response unsaid : List.of(new Http.Response(503, ""), new Http.Response(200, "{}"))) {
            CannedHttp http = new CannedHttp()
                    .answer(DEPLOYMENTS, unsaid.status(), unsaid.body()).answer(DOOR, 202, "");
            Boot boot = deployBoot(deployDocker(List.of()), http, Map.of());

            assertThatThrownBy(() -> new PipelinePhases(boot).seedDeploy("system").action()
                    .run(new Recorder())).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("did not list its deployments");
            assertThat(http.calls).doesNotContain(DOOR);
        }
    }

    /** Nor is a listing of environments: read as "none", it would have a second one created. */
    @Test
    void environmentsThatAreNotListedAreNotNone() throws Exception {
        for (Http.Response unsaid : List.of(new Http.Response(500, ""), new Http.Response(200, "{}"),
                new Http.Response(200, "{\"environments\":[{\"platform\":true}]}"))) {
            CannedHttp http = new CannedHttp()
                    .answer("GET " + ENVIRONMENTS, unsaid.status(), unsaid.body());
            var pd = deployBoot(deployDocker(List.of()), http, Map.of()).pd;

            assertThatThrownBy(() -> pd.hasEnvironment("prod"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(pd::platformEnvironment).isInstanceOf(IllegalStateException.class);
        }
    }

    /** A door that refuses stops the boot: nothing after step two can run on half a platform. */
    @Test
    void aDoorThatRefusesStopsTheBoot() throws Exception {
        CannedHttp http = new CannedHttp().answer(DEPLOYMENTS, 200, deployments().body())
                .answer(DOOR, 403, "qits:system required");
        Boot boot = deployBoot(deployDocker(List.of()), http, Map.of());

        assertThatThrownBy(() -> new PipelinePhases(boot).seedDeploy("system").action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-system-go " + RELEASE)
                .hasMessageContaining("403");
    }

    /**
     * <b>A seed that does not go live stops the boot there</b> (qits-4849), with the deployer's reason
     * and the way on. It used to warn, and a later phase then stopped for a reason of its own.
     */
    @Test
    void aSeedDeploymentThatDoesNotLandStopsTheBoot() throws Exception {
        for (String status : List.of("FAILED", "DEPLOYING")) {
            CannedHttp http = new CannedHttp().answer(DOOR, 202, "");
            http.answer(DEPLOYMENTS, () -> http.calls.contains(DOOR) ? deployments(
                    deploymentRow("d-1", "qits-system-go", RELEASE, status, "c.1")) : deployments());
            Boot boot = deployBoot(deployDocker(List.of()), http, Map.of("QITS_DEPLOY_TIMEOUT",
                    "PT0.05S"));

            assertThatThrownBy(() -> new PipelinePhases(boot).seedDeploy("system").action()
                    .run(new Recorder())).as(status)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("the seed deployment of qits-system-go " + RELEASE)
                    .hasMessageContaining(status.equals("FAILED") ? "DEPLOY FAILED"
                            : "QITS_DEPLOY_TIMEOUT")
                    .hasMessageContaining("Start the bootstrap again to resume");
        }
    }

    /** A rerun after the train: a newer release is live, and the seed does not replace it. */
    @Test
    void aSeedIsNotHandedOverWhenANewerReleaseIsLive() throws Exception {
        CannedHttp http = new CannedHttp().answer(DEPLOYMENTS, 200, deployments(
                deploymentRow("d-9", "qits-system-go", "2099.101.1", "ACTIVE",
                        "prod-qits-system-go.1.abc")).body());
        Boot boot = deployBoot(deployDocker(List.of()), http, Map.of());

        new PipelinePhases(boot).seedDeploy("system").action().run(new Recorder());

        assertThat(http.calls).doesNotContain(DOOR);
        assertThat(recordedState()).doesNotContain("SEED_DEPLOYED_");
    }

    // --- the bumps qits-maintenance opens by itself (qits-4838) ---------------------------------

    private static final String SETTINGS =
            "http://prod-qits-deployments-goservice:8080/deployments/api/settings";
    private static final String BUMP_ROWS =
            "GET " + SETTINGS + "?application=qits-maintenance-goservice&environment=prod";
    private static final String BUMP_ROW = SETTINGS + "/qits-maintenance-goservice/prod/"
            + "QITS_MAINTENANCE_BUMP_DISPATCH_QUIET_HOURS";

    private static String bumpRow(String value) {
        return "{\"settings\":[{\"key\":\"QITS_MAINTENANCE_BUMP_DISPATCH_QUIET_HOURS\",\"value\":\""
                + value + "\",\"secret\":false}]}";
    }

    /** qits-maintenance live at {@link #RELEASE}, and {@code outcome} once it is handed over again. */
    private Boot bumpsBoot(CannedHttp http, String outcome) throws Exception {
        http.answer(DEPLOYMENTS, () -> http.calls.contains(DOOR)
                ? deployments(deploymentRow("d-2", "qits-maintenance-goservice", RELEASE, outcome, "c.2"))
                : deployments(deploymentRow("d-1", "qits-maintenance-goservice", RELEASE, "ACTIVE", "c.1")));
        http.answer(DOOR, 202, "").answer("PUT " + BUMP_ROW, 200, "{}")
                .answer("DELETE " + BUMP_ROW, 204, "");
        Boot boot = deployBoot(deployDocker(List.of()), http, Map.of());
        boot.state.repositoryIds.put("qits-maintenance-goservice", "s-maintenance");
        return boot;
    }

    /**
     * <b>After the train the held bumps begin</b>: the setting is opened, the version that runs is
     * deployed again so that it is read, and only then the row goes. The second value is what a run
     * that stopped between the two leaves behind.
     */
    @Test
    void theHeldBumpsBeginWithANewDeploymentOfTheVersionThatRuns() throws Exception {
        for (String left : List.of(PipelinePhases.BUMPS_HELD, PipelinePhases.BUMPS_OPEN)) {
            CannedHttp http = new CannedHttp().answer(BUMP_ROWS, 200, bumpRow(left));

            new PipelinePhases(bumpsBoot(http, "ACTIVE")).bumpsOn().action().run(new Recorder());

            assertThat(http.calls).containsSubsequence("PUT " + BUMP_ROW, DOOR, DEPLOYMENTS,
                    "DELETE " + BUMP_ROW);
            assertThat(http.bodies.get("PUT " + BUMP_ROW))
                    .isEqualTo("{\"value\":\" \",\"secret\":false}");
            assertThat(http.bodies.get(DOOR)).contains("\"application\":\"qits-maintenance-goservice\"")
                    .contains("\"version\":\"" + RELEASE + "\"");
        }
    }

    /** A deployment that fails keeps the row, so a rerun does it again. */
    @Test
    void aFailedDeploymentKeepsTheBumpsRowForTheNextRun() throws Exception {
        CannedHttp http = new CannedHttp().answer(BUMP_ROWS, 200, bumpRow(PipelinePhases.BUMPS_HELD));
        Boot boot = bumpsBoot(http, "FAILED");

        Recorder ctx = new Recorder();

        new PipelinePhases(boot).bumpsOn().action().run(ctx);

        // A warning and no stop: the summary after it holds the way to the first login.
        assertThat(ctx.logs).anyMatch(line -> line.startsWith("!! ")
                && line.contains("Rerun to try again"));
        assertThat(http.calls).doesNotContain("DELETE " + BUMP_ROW);
    }

    /** Quiet hours a person set, and none at all: nothing is written and nothing is deployed. */
    @Test
    void anInstallationsOwnQuietHoursStay() throws Exception {
        for (String rows : List.of(bumpRow("22:00-06:00"), "{\"settings\":[]}")) {
            CannedHttp http = new CannedHttp().answer(BUMP_ROWS, 200, rows);
            Boot boot = bumpsBoot(http, "ACTIVE");

            assertThatThrownBy(() -> new PipelinePhases(boot).bumpsOn().action().run(new Recorder()))
                    .isInstanceOf(eu.wohlben.qits.cli.bootstrap.engine.PhaseSkipped.class);
            assertThat(http.calls).containsOnly(BUMP_ROWS, "FORM http://prod-qits-idp-goservice:8080/idp/token");
        }
    }

    private static final String CLEANUP_ROWS =
            "GET " + SETTINGS + "?application=qits-orchestrator-goservice&environment=prod";
    private static final String CLEANUP_ROW = SETTINGS + "/qits-orchestrator-goservice/prod/"
            + PipelinePhases.CLEANUP_ENABLED;

    private Boot cleanupBoot(CannedHttp http, String value, String outcome) throws Exception {
        http.answer(CLEANUP_ROWS, 200, value == null ? "{\"settings\":[]}" : "{\"settings\":[{\"key\":\""
                + PipelinePhases.CLEANUP_ENABLED + "\",\"value\":\"" + value
                + "\",\"secret\":false}]}");
        http.answer(DEPLOYMENTS, () -> http.calls.contains(DOOR)
                ? deployments(deploymentRow("d-2", "qits-orchestrator-goservice", RELEASE, outcome, "c.2"))
                : deployments(deploymentRow("d-1", "qits-orchestrator-goservice", RELEASE, "ACTIVE", "c.1")));
        http.answer(DOOR, 202, "").answer("PUT " + CLEANUP_ROW, 200, "{}")
                .answer("DELETE " + CLEANUP_ROW, 204, "");
        Boot boot = deployBoot(deployDocker(List.of()), http, Map.of());
        boot.state.repositoryIds.put("qits-orchestrator-goservice", "s-orchestrator");
        return boot;
    }

    /**
     * <b>After the train the clean-up runs again</b> (qits-4849), from the held value and from the one
     * a stopped run left. A deployment that fails keeps the row for the next run.
     */
    @Test
    void theHeldCleanupBeginsWithANewDeploymentOfTheVersionThatRuns() throws Exception {
        for (String left : List.of(PipelinePhases.CLEANUP_HELD, PipelinePhases.CLEANUP_OPEN)) {
            CannedHttp http = new CannedHttp();

            new PipelinePhases(cleanupBoot(http, left, "ACTIVE")).cleanupOn().action()
                    .run(new Recorder());

            assertThat(http.calls).containsSubsequence("PUT " + CLEANUP_ROW, DOOR, DEPLOYMENTS,
                    "DELETE " + CLEANUP_ROW);
            assertThat(http.bodies.get("PUT " + CLEANUP_ROW))
                    .isEqualTo("{\"value\":\"T\",\"secret\":false}");
            assertThat(http.bodies.get(DOOR))
                    .contains("\"application\":\"qits-orchestrator-goservice\"")
                    .contains("\"version\":\"" + RELEASE + "\"");
        }
        CannedHttp http = new CannedHttp();
        Recorder ctx = new Recorder();
        new PipelinePhases(cleanupBoot(http, PipelinePhases.CLEANUP_HELD, "FAILED")).cleanupOn()
                .action().run(ctx);
        assertThat(ctx.logs).anyMatch(line -> line.startsWith("!! ")
                && line.contains("still starts no clean-up"));
        assertThat(http.calls).doesNotContain("DELETE " + CLEANUP_ROW);
    }

    /** A clean-up a person switched off stays off, and none held back is nothing to do. */
    @Test
    void anInstallationsOwnCleanupSettingStays() throws Exception {
        for (String value : java.util.Arrays.asList("false", "true", null)) {
            CannedHttp http = new CannedHttp();
            Boot boot = cleanupBoot(http, value, "ACTIVE");

            assertThatThrownBy(() -> new PipelinePhases(boot).cleanupOn().action()
                    .run(new Recorder())).isInstanceOf(PhaseSkipped.class);
            assertThat(http.calls).doesNotContain("PUT " + CLEANUP_ROW, "DELETE " + CLEANUP_ROW, DOOR);
        }
    }

    // --- step four: one qits-release request per repository (qits-4061) -------------------------

    private static final String REQUESTS = "http://prod-qits-release:8080/release/api/repositories/"
            + STORAGE_ID_OF_THE_APP + "/release-requests";
    private static final String LIST = "GET " + REQUESTS + "?state=all";
    private static final String OPEN = "POST " + REQUESTS;
    private static final String READ = "GET " + REQUESTS + "/rr-1";
    private static final String MAINTENANCE =
            "GET http://prod-qits-maintenance-goservice:8080/maintenance/api/repositories/"
                    + "qits-system-goservice";
    private static final String BRANCH = "bootstrap/" + MAIN_SHA;
    private static final String COMMIT = "c0ffeec0ffeec0ffeec0ffeec0ffeec0ffeec0ff";

    /** {@link #deployBoot} over the estate fixture, which names who consumes what. */
    private Boot trainBoot(ScriptedRunner runner, CannedHttp http, Map<String, String> env)
            throws Exception {
        Boot boot = deployBoot(runner, http, env);
        boot.deriveEstateFrom(eu.wohlben.qits.cli.bootstrap.platform.EstateFixture.checkouts());
        return boot;
    }

    /** {@link #deployDocker}, plus the plumbing the bootstrap commit is written with. */
    private static ScriptedRunner trainGit() {
        ScriptedRunner docker = deployDocker(List.of());
        return new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.contains(" show -s --format=%ct %cz")) {
                return ScriptedRunner.ok("1765900000 +0100");
            }
            if (line.contains(" hash-object -w --stdin")) {
                return ScriptedRunner.ok("b10bb10bb10bb10bb10bb10bb10bb10bb10bb10b");
            }
            if (line.contains(" write-tree")) {
                return ScriptedRunner.ok("7ree7ree7ree7ree7ree7ree7ree7ree7ree7ree");
            }
            if (line.contains(" commit-tree ")) {
                return ScriptedRunner.ok(COMMIT);
            }
            return docker.run(Cmd.of(command), null);
        });
    }

    private static String request(String state, String extra) {
        return "{\"id\":\"rr-1\",\"qualifiedId\":\"qcs-rr-1\",\"state\":\"" + state + "\","
                + "\"sources\":[{\"name\":\"main\"},{\"name\":\"" + BRANCH + "\"}]" + extra + "}";
    }

    /** A request that is PENDING on its first read and FINALIZED after. */
    private static CannedHttp releasing(int[] reads) {
        CannedHttp http = new CannedHttp();
        http.answer(LIST, 200, "{\"requests\":[]}");
        http.answer(OPEN, 200, "{\"request\":" + request("QUEUED", "")
                + ",\"placement\":{\"outcome\":\"CREATED\",\"detail\":\"opened\"}}");
        http.answer(READ, () -> new Http.Response(200, "{\"request\":" + (++reads[0] > 1
                ? request("FINALIZED", ",\"version\":\"2026.1217.90000\"")
                : request("PENDING", "")) + "}"));
        http.answer(DEPLOYMENTS, 200, deployments().body());
        return http;
    }

    /**
     * <b>Main, then the bootstrap branch, then the request, then FINALIZED.</b> The branch holds
     * one commit on main that adds BOOTSTRAP.md, written with a temporary index and main's date.
     * The seed record goes once the release is in.
     */
    @Test
    void theTrainReleasesARepositoryThroughOneRequest() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "SEED_DEPLOYED_QITS_SYSTEM_GO=" + RELEASE + "\n", StandardCharsets.UTF_8);
        int[] reads = {0};
        CannedHttp http = releasing(reads);
        ScriptedRunner runner = trainGit();
        Boot boot = trainBoot(runner, http, Map.of());
        Recorder ctx = new Recorder();

        new PipelinePhases(boot).deploy("system", "qits-system-go").action().run(ctx);

        List<String> lines = runner.lines();
        int main = indexOf(lines, line -> line.endsWith("main:refs/heads/main"));
        int branch = indexOf(lines, line -> line.endsWith(COMMIT + ":refs/heads/" + BRANCH));
        assertThat(main).isNotNegative().isLessThan(branch);
        String commit = lines.get(indexOf(lines, line -> line.contains(" commit-tree ")));
        assertThat(commit).contains("-p " + MAIN_SHA);
        assertThat(lines).anyMatch(line -> line.contains("update-index --add --cacheinfo "
                + "100644,b10bb10bb10bb10bb10bb10bb10bb10bb10bb10b,BOOTSTRAP.md"));
        Cmd commitTree = runner.cmds.stream()
                .filter(cmd -> cmd.command().contains("commit-tree")).findFirst().orElseThrow();
        assertThat(commitTree.environment()).containsEntry("GIT_AUTHOR_DATE", "1765900000 +0100")
                .containsEntry("GIT_COMMITTER_DATE", "1765900000 +0100")
                .containsEntry("GIT_AUTHOR_NAME", "qits-bootstrap");
        assertThat(http.bodies.get(OPEN)).isEqualTo("{\"branch\":\"" + BRANCH + "\"}");
        assertThat(http.headers.get(OPEN)).containsEntry("Authorization", "Bearer bootstrap-bearer");
        assertThat(reads[0]).isEqualTo(2);
        assertThat(ctx.logs).anyMatch(line -> line.contains("2026.1217.90000 FINALIZED"));
        assertThat(recordedState()).doesNotContain("SEED_DEPLOYED_QITS_SYSTEM_GO=" + RELEASE);
    }

    private static int indexOf(List<String> lines, java.util.function.Predicate<String> test) {
        for (int i = 0; i < lines.size(); i++) {
            if (test.test(lines.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** A rerun finds the FINALIZED request of its branch and pushes nothing. */
    @Test
    void aRerunPassesARequestAlreadyFinalized() throws Exception {
        CannedHttp http = new CannedHttp().answer(LIST, 200, "{\"requests\":["
                + request("FINALIZED", ",\"version\":\"2026.1217.90000\"") + "]}");
        ScriptedRunner runner = trainGit();
        Boot boot = trainBoot(runner, http, Map.of());

        assertThatThrownBy(() -> new PipelinePhases(boot).deploy("system", "qits-system-go").action()
                .run(new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("2026.1217.90000");
        assertThat(http.calls).doesNotContain(OPEN);
        assertThat(runner.lines()).noneMatch(line -> line.contains(" push "));
    }

    /** NO_SHORT_SLUG is waited out; the next answer opens the request. */
    @Test
    void aRepositoryWithoutAShortSlugIsAskedAgain() throws Exception {
        int[] reads = {0};
        CannedHttp http = releasing(reads);
        int[] opens = {0};
        http.answer(OPEN, () -> ++opens[0] == 1
                ? new Http.Response(409, "{\"code\":\"NO_SHORT_SLUG\",\"message\":\"no slug\"}")
                : new Http.Response(200, "{\"request\":" + request("QUEUED", "")
                        + ",\"placement\":{\"outcome\":\"CREATED\"}}"));
        Boot boot = trainBoot(trainGit(), http, Map.of());

        new PipelinePhases(boot).deploy("system", "qits-system-go").action().run(new Recorder());

        assertThat(opens[0]).isEqualTo(2);
    }

    /** A request that needs a person stops the boot with its own words. */
    @Test
    void aRejectedRequestStopsTheBootWithItsWords() throws Exception {
        CannedHttp http = releasing(new int[] {0});
        String rejected = request("REJECTED", ",\"detail\":\"Rejected: its build failed.\"");
        http.answer(READ, 200, "{\"request\":" + rejected + "}");
        http.answer(OPEN, 200, "{\"request\":" + rejected
                + ",\"placement\":{\"outcome\":\"CREATED\"}}");
        Boot boot = trainBoot(trainGit(), http, Map.of());

        assertThatThrownBy(() -> new PipelinePhases(boot).deploy("system", "qits-system-go").action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("qits-system-goservice: qcs-rr-1 is REJECTED: Rejected: its "
                        + "build failed..\n")
                .hasMessageContaining(REQUESTS + "/rr-1/steps");
        // It failed during this run: the next one reruns it.
        assertThat(http.calls).noneMatch(call -> call.startsWith(RERUN));
    }

    private static final String RERUN = "POST " + REQUESTS + "/rr-1/pipeline/";

    /** A wait that a fault in the rerun would make endless ends soon. */
    private static final Map<String, String> SOON = Map.of("QITS_RELEASE_TIMEOUT", "PT5S");

    private static String rejected(String at, int step) {
        return request("REJECTED", ",\"detail\":\"red\",\"updatedAt\":\"" + at
                + "\",\"buildVerdict\":{\"state\":\"RED\",\"stepRunId\":" + step
                + ",\"updatedAt\":\"" + at + "\"}");
    }

    /** An open that finds {@code found}, and reads that go through {@code reads} to the last one. */
    private static CannedHttp finding(String found, String... reads) {
        CannedHttp http = releasing(new int[] {0});
        http.answer(OPEN, 200, "{\"request\":" + found
                + ",\"placement\":{\"outcome\":\"PRESENT\",\"detail\":\"already a source\"}}");
        java.util.ArrayDeque<String> left = new java.util.ArrayDeque<>(List.of(reads));
        http.answer(READ, () -> new Http.Response(200, "{\"request\":"
                + (left.size() > 1 ? left.removeFirst() : left.getFirst()) + "}"));
        return http;
    }

    /**
     * <b>A rejection an earlier run left is rerun, once</b> (qits-4849). The answer to the rerun and
     * the reads after it still show the old rejection, which is no answer to the rerun.
     */
    @Test
    void aRejectionFoundIsRerunOnceAndWaitedFor() throws Exception {
        String old = rejected("2026-12-22T00:00:00Z", 104);
        CannedHttp http = finding(old, old, old, request("PENDING", ""),
                request("FINALIZED", ",\"version\":\"2026.1217.90000\""));
        http.answer(RERUN + "QA/rerun", 200, "{\"request\":" + old + "}");
        Recorder ctx = new Recorder();

        new PipelinePhases(trainBoot(trainGit(), http, SOON)).deploy("system", "qits-system-go")
                .action().run(ctx);

        assertThat(http.calls.stream().filter(call -> call.startsWith(RERUN))).hasSize(1);
        assertThat(http.calls).doesNotContain(DOOR);
        assertThat(ctx.logs).anyMatch(line -> line.contains("2026.1217.90000 FINALIZED"));
    }

    /** The rerun fails too: the run stops, and does not ask a second time. */
    @Test
    void aRerunThatFailsAgainStopsTheBoot() throws Exception {
        String old = rejected("2026-12-22T00:00:00Z", 104);
        CannedHttp http = finding(old, old, request("PENDING", ""),
                rejected("2026-12-23T00:00:00Z", 110));
        http.answer(RERUN + "QA/rerun", 200, "{\"request\":" + old + "}");
        Boot boot = trainBoot(trainGit(), http, SOON);

        assertThatThrownBy(() -> new PipelinePhases(boot).deploy("system", "qits-system-go").action()
                .run(new Recorder()))
                .hasMessageContaining("qcs-rr-1 is REJECTED")
                .hasMessageContaining("/steps/110/log");
        assertThat(http.calls.stream().filter(call -> call.startsWith(RERUN))).hasSize(1);
    }

    /** A rerun that never begins ends the wait like any request that stands still. */
    @Test
    void aRerunThatNeverBeginsTimesOut() throws Exception {
        String old = rejected("2026-12-22T00:00:00Z", 104);
        CannedHttp http = finding(old, old);
        http.answer(RERUN + "QA/rerun", 200, "{\"request\":" + old + "}");
        Boot boot = trainBoot(trainGit(), http, Map.of("QITS_RELEASE_TIMEOUT", "PT0.05S"));

        assertThatThrownBy(() -> new PipelinePhases(boot).deploy("system", "qits-system-go").action()
                .run(new Recorder()))
                .hasMessageContaining("was not FINALIZED")
                .hasMessageContaining("its rerun has not begun yet");
    }

    /** A 409 did nothing: it is asked again, unless the request has moved on meanwhile. */
    @Test
    void aRerunThatIsRefusedForAMomentIsAskedAgain() throws Exception {
        String old = rejected("2026-12-22T00:00:00Z", 104);
        String done = request("FINALIZED", ",\"version\":\"2026.1217.90000\"");
        int[] asked = {0};
        CannedHttp again = finding(old, old, done);
        again.answer(RERUN + "QA/rerun", () -> ++asked[0] == 1
                ? new Http.Response(409, "{\"message\":\"ask again in a moment\"}")
                : new Http.Response(200, "{\"request\":" + old + "}"));
        new PipelinePhases(trainBoot(trainGit(), again, SOON)).release("system").action()
                .run(new Recorder());
        assertThat(asked[0]).isEqualTo(2);

        CannedHttp moved = finding(old, request("PENDING", ""), done);
        moved.answer(RERUN + "QA/rerun", 409, "{\"message\":\"not now\"}");
        new PipelinePhases(trainBoot(trainGit(), moved, SOON)).release("system").action()
                .run(new Recorder());
        assertThat(moved.calls.stream().filter(call -> call.startsWith(RERUN))).hasSize(1);

        CannedHttp refused = finding(old, old);
        refused.answer(RERUN + "QA/rerun", 403, "{\"message\":\"no\"}");
        Boot boot = trainBoot(trainGit(), refused, SOON);
        assertThatThrownBy(() -> new PipelinePhases(boot).release("system").action()
                .run(new Recorder())).hasMessageContaining("refused the QA rerun")
                .hasMessageContaining("403");
    }

    /**
     * <b>A failed deploy an earlier run left</b>: the request has its version, so it is taken from the
     * list and not opened again, and nothing is pushed. The deployer gets the version first, because
     * the rerun alone deploys nothing.
     */
    @Test
    void aFailedDeployFoundIsHandedToTheDeployerAndRerun() throws Exception {
        String failed = request("FAILED", ",\"version\":\"2026.1217.90000\",\"retryable\":true,"
                + "\"updatedAt\":\"2026-12-22T00:00:00Z\"");
        CannedHttp http = finding(failed, request("RELEASED", ",\"version\":\"2026.1217.90000\""),
                request("FINALIZED", ",\"version\":\"2026.1217.90000\""));
        http.answer(LIST, 200, "{\"requests\":[" + failed + "]}");
        http.answer(DOOR, 202, "").answer(RERUN + "DEPLOY/rerun", 200, "{}");
        ScriptedRunner runner = trainGit();

        new PipelinePhases(trainBoot(runner, http, SOON)).deploy("system", "qits-system-go")
                .action().run(new Recorder());

        assertThat(http.calls).containsSubsequence(DOOR, RERUN + "DEPLOY/rerun", READ)
                .doesNotContain(OPEN);
        assertThat(http.bodies.get(DOOR)).contains("\"version\":\"2026.1217.90000\"");
        assertThat(runner.lines()).noneMatch(line -> line.contains(" push "));
    }

    /** What needs a person is not rerun, found or not. */
    @Test
    void aConflictFoundIsNotRerun() throws Exception {
        String conflict = request("CONFLICTED", ",\"detail\":\"a.txt\"");
        CannedHttp http = finding(conflict, conflict);
        Boot boot = trainBoot(trainGit(), http, SOON);

        assertThatThrownBy(() -> new PipelinePhases(boot).release("system").action()
                .run(new Recorder())).hasMessageContaining("is CONFLICTED: a.txt")
                .hasMessageContaining("/withdraw");
        assertThat(http.calls).noneMatch(call -> call.startsWith(RERUN));
    }

    /**
     * <b>A release that is tried again and again gets QITS_RELEASE_TIMEOUT for all of it</b>: its
     * states change twice a minute, and none of that is progress.
     */
    @Test
    void aReleaseRepeatedWithoutEndTimesOut() throws Exception {
        Duration hour = Duration.ofHours(1);
        PipelinePhases.RequestProgress progress = new PipelinePhases.RequestProgress(hour);
        for (int minute = 0; minute <= 61; minute++) {
            progress.read(minute % 2 == 0
                    ? requestIn("FAILED", ",\"retryable\":true,\"release\":{\"stage\":\"FAILED\"}")
                    : requestIn("READY", ",\"release\":{\"stage\":\"CUTTING\"}"),
                    1 + Duration.ofMinutes(minute).toMillis());
            if (minute <= 60) {
                progress.check("x", 1 + Duration.ofMinutes(minute).toMillis());
            }
        }
        assertThatThrownBy(() -> progress.check("x", 1 + Duration.ofMinutes(61).toMillis()))
                .hasMessageContaining("QITS_RELEASE_TIMEOUT");
        // It got through: a new state, and the time begins again.
        progress.read(requestIn("RELEASED", ",\"version\":\"1\""), Duration.ofMinutes(62).toMillis());
        progress.check("x", Duration.ofMinutes(120).toMillis());
    }

    /** An approval wait stops the boot and names what it waits for. */
    @Test
    void anApprovalWaitStopsTheBootNamingTheRequirement() throws Exception {
        CannedHttp http = releasing(new int[] {0});
        http.answer(READ, 200, "{\"request\":" + request("FOLDED", ",\"approvalRequired\":true,"
                + "\"approvalState\":\"WAITING\",\"approvalRequirements\":[{\"id\":\"pacts\","
                + "\"reason\":\"a pact changed\",\"detail\":[],\"satisfied\":false}]") + "}");
        Boot boot = trainBoot(trainGit(), http, Map.of());

        assertThatThrownBy(() -> new PipelinePhases(boot).deploy("system", "qits-system-go").action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("waits for approval")
                .hasMessageContaining("pacts (a pact changed)");
    }

    /** A request that never gets to FINALIZED times out, saying where it stood. */
    @Test
    void aRequestThatIsNeverFinalizedTimesOut() throws Exception {
        CannedHttp http = releasing(new int[] {0});
        http.answer(READ, 200, "{\"request\":" + request("PENDING", "") + "}");
        Boot boot = trainBoot(trainGit(), http, Map.of("QITS_RELEASE_TIMEOUT", "PT0.05S"));

        assertThatThrownBy(() -> new PipelinePhases(boot).deploy("system", "qits-system-go").action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("was not FINALIZED")
                .hasMessageContaining("qcs-rr-1 PENDING");
    }

    private static String step(int id, String wait) {
        return ",\"placement\":{\"stepRunId\":" + id + ",\"phase\":\"publish\",\"step\":\"build image "
                + id + "\",\"since\":\"2026-12-23T00:00:00Z\",\"wait\":" + wait + "}";
    }

    /** <b>A request that moves outlives the timeout</b> (qits-4838): each read shows another step. */
    @Test
    void aRequestThatMovesIsWaitedForPastTheTimeout() throws Exception {
        int[] reads = {0};
        CannedHttp http = releasing(new int[] {0});
        long[] first = {0};
        http.answer(READ, () -> {
            first[0] = first[0] == 0 ? System.currentTimeMillis() : first[0];
            boolean done = System.currentTimeMillis() - first[0] > 1000;
            return new Http.Response(200, "{\"request\":" + (done
                    ? request("FINALIZED", ",\"version\":\"2026.1217.1\"")
                    : request("PENDING", step(++reads[0], "\"MEMORY\""))) + "}");
        });
        Boot boot = trainBoot(trainGit(), http, Map.of("QITS_RELEASE_TIMEOUT", "PT0.4S"));

        new PipelinePhases(boot).release("system").action().run(new Recorder());

        assertThat(reads[0]).isGreaterThan(2);
    }

    /**
     * <b>What standing still is</b>: a step that runs has the limit qits-release gives it, one that
     * waits has QITS_RELEASE_TIMEOUT, and a new reason for the same wait is no progress.
     */
    @Test
    void aRunningStepIsLeftToQitsReleaseAndAWaitIsNot() throws Exception {
        Duration hour = Duration.ofHours(1);
        PipelinePhases.RequestProgress running = new PipelinePhases.RequestProgress(hour);
        running.read(json(request("PENDING", step(1, "null"))), 1);
        running.check("x", Duration.ofMinutes(124).toMillis());
        assertThatThrownBy(() -> running.check("x", Duration.ofMinutes(126).toMillis()))
                .isInstanceOf(TimeoutException.class).hasMessageContaining("lets a step run");
        // The next step begins the time again.
        running.read(json(request("PENDING", step(2, "null"))), Duration.ofMinutes(126).toMillis());
        running.check("x", Duration.ofMinutes(250).toMillis());

        PipelinePhases.RequestProgress waiting = new PipelinePhases.RequestProgress(hour);
        waiting.read(json(request("PENDING", step(1, "\"MEMORY\""))), 1);
        waiting.read(json(request("PENDING", step(1, "\"MEMORY\"")
                + ",\"queue\":{\"reason\":\"other words\"}")), Duration.ofMinutes(59).toMillis());
        waiting.check("x", Duration.ofMinutes(59).toMillis());
        assertThatThrownBy(() -> waiting.check("x", Duration.ofMinutes(61).toMillis()))
                .hasMessageContaining("QITS_RELEASE_TIMEOUT");
    }

    /**
     * <b>A consumer's request waits for qits-maintenance</b>: its producer released earlier in
     * the train, and the request is opened only once maintenance's {@code latest} for that pin has
     * reached the released version. A 404 is a repository not scanned yet.
     */
    @Test
    void aConsumerRequestOpensOnlyOnceMaintenanceKnowsTheRelease() throws Exception {
        int[] reads = {0};
        CannedHttp http = releasing(reads);
        int[] asks = {0};
        http.answer(MAINTENANCE, () -> switch (++asks[0]) {
            case 1 -> new Http.Response(404, "{\"message\":\"no repository\"}");
            case 2 -> new Http.Response(200, "{\"pins\":[{\"ecosystem\":\"go\","
                    + "\"name\":\"qits-integrations-golib\","
                    + "\"latest\":\"2026.1009.100140\"}]}");
            default -> new Http.Response(200, "{\"pins\":[{\"ecosystem\":\"go\","
                    + "\"name\":\"qits-integrations-golib\","
                    + "\"latest\":\"2026.1217.50000\"}]}");
        });
        Boot boot = trainBoot(trainGit(), http, Map.of());
        PipelinePhases phases = new PipelinePhases(boot);
        phases.recordRelease("integrations-golib", "2026.1217.50000");

        phases.deploy("system", "qits-system-go").action().run(new Recorder());

        assertThat(asks[0]).isEqualTo(3);
        assertThat(http.calls.indexOf(OPEN))
                .isGreaterThan(http.calls.lastIndexOf(MAINTENANCE));
    }

    /** Maintenance that never learns the release stops the boot, naming what is missing. */
    @Test
    void aMaintenanceThatNeverLearnsTheReleaseStopsTheBoot() throws Exception {
        CannedHttp http = releasing(new int[] {0});
        http.answer(MAINTENANCE, 200, "{\"pins\":[]}");
        Boot boot = trainBoot(trainGit(), http, Map.of("QITS_MAINTENANCE_TIMEOUT", "PT0.05S"));
        PipelinePhases phases = new PipelinePhases(boot);
        phases.recordRelease("integrations-golib", "2026.1217.50000");

        assertThatThrownBy(() -> phases.deploy("system", "qits-system-go").action().run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QITS_MAINTENANCE_TIMEOUT")
                .hasMessageContaining("qits-integrations-golib 2026.1217.50000");
        assertThat(http.calls).doesNotContain(OPEN);
    }

    // --- the edge the target dials ---------------------------------------------------------------

    private static final Map<String, String> DOMAIN = Map.of("QITS_DOMAIN", "qits-dev.eu",
            "QITS_PUBLIC_IP", "203.0.113.7", "QITS_ACME_MODE", "production");

    private static final List<String> PUBLIC_NAMES = List.of(
            "GET https://system.qits.qits-dev.eu/system/api/targets/install.sh",
            "GET https://idp.qits.qits-dev.eu/idp/token",
            "GET https://registry.qits.qits-dev.eu/v2/",
            "GET https://projects.qits.qits-dev.eu/projects/q/health/ready");

    private static final String UNTRUSTED =
            "javax.net.ssl.SSLHandshakeException: PKIX path building failed";

    private Boot edgeBoot(CannedHttp http, Map<String, String> env) throws Exception {
        return edgeBoot(http, env, true);
    }

    /**
     * The names-ready boot: qits-dns deployed or not, and the private probes' helper
     * answered by asking each of its URLs of the canned http — so a test names the answer a private
     * host gives exactly as it names a public one, and {@code http.calls} lists both.
     */
    private Boot edgeBoot(CannedHttp http, Map<String, String> env, boolean resolverEdgeUp)
            throws Exception {
        Map<String, String> config = new java.util.HashMap<>(env);
        config.put("QITS_POLL_INTERVAL", "PT0.001S");
        config.putIfAbsent("QITS_EDGE_READY_TIMEOUT", "PT0.3S");
        return runnerBoot(new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            // Without qits-dns, qits-private is there and no qits-dns service is.
            ProcessResult edge = resolverEdge(line);
            if (edge != null && (resolverEdgeUp || line.startsWith("docker network"))) {
                return edge;
            }
            int probe = command.indexOf(eu.wohlben.qits.cli.bootstrap.api.HttpProbe.class.getName());
            if (line.startsWith("docker run --rm") && probe > 0) {
                return ScriptedRunner.ok(command.subList(probe + 1, command.size()).stream()
                        .map(url -> eu.wohlben.qits.cli.bootstrap.api.HttpProbe.line(url,
                                http.get(url, Map.of())))
                        .toArray(String[]::new));
            }
            return ScriptedRunner.ok();
        }), http, config);
    }

    /**
     * <b>With a domain: the public names the target and its CI slots dial, and qits-projects', over a
     * certificate the JVM trusts.</b> A failed handshake is no answer and the wait goes on; any answer of the service's
     * own — the 401 of a guarded door, the 405 of a POST-only one — ends it.
     */
    @Test
    void withADomainTheGateWaitsForThePublicNamesOverATrustedCertificate() throws Exception {
        int[] asked = {0};
        CannedHttp http = new CannedHttp();
        http.answer(PUBLIC_NAMES.get(0), () -> ++asked[0] < 3
                ? new Http.Response(0, UNTRUSTED) : new Http.Response(401, ""));
        http.answer(PUBLIC_NAMES.get(1), 200, "");
        http.answer(PUBLIC_NAMES.get(2), 405, "");
        http.answer(PUBLIC_NAMES.get(3), 401, "");
        Recorder ctx = new Recorder();

        new PipelinePhases(edgeBoot(http, DOMAIN)).namesReady().action().run(ctx);

        assertThat(asked[0]).isEqualTo(3);
        assertThat(http.calls).containsAll(PUBLIC_NAMES);
    }

    /** A certificate that never becomes trusted stops the boot, naming the host and the reason. */
    @Test
    void anEdgeThatNeverServesATrustedCertificateStopsTheBoot() throws Exception {
        CannedHttp http = new CannedHttp()
                .answer(PUBLIC_NAMES.get(0), 0, UNTRUSTED)
                .answer(PUBLIC_NAMES.get(1), 405, "")
                .answer(PUBLIC_NAMES.get(2), 404, "")
                .answer(PUBLIC_NAMES.get(3), 200, "");

        assertThatThrownBy(() -> new PipelinePhases(edgeBoot(http, DOMAIN)).namesReady().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("https://system.qits.qits-dev.eu/system/api/targets/install.sh: "
                        + "no answer (" + UNTRUSTED)
                // A 404 is a name the edge does not route yet.
                .hasMessageContaining("https://registry.qits.qits-dev.eu/v2/: 404")
                .hasMessageContaining("DNS-01");
    }

    /** A domain on staging or with issuance off can never pass, so it is refused before a poll. */
    @Test
    void aDomainWithoutAProductionCertificateIsRefusedBeforeAnythingIsAsked() throws Exception {
        for (String mode : List.of("staging", "off")) {
            Map<String, String> env = new java.util.HashMap<>(DOMAIN);
            env.put("QITS_ACME_MODE", mode);
            CannedHttp http = new CannedHttp();

            assertThatThrownBy(() -> new PipelinePhases(edgeBoot(http, env)).namesReady().action()
                    .run(new Recorder()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("'" + mode + "'")
                    .hasMessageContaining("production");
            assertThat(http.calls).isEmpty();
        }
    }

    /**
     * <b>Without a domain the gate can never pass</b>: the runner reaches the platform only through
     * its public names. Refused before a poll, in the same words as the command's own refusal.
     */
    @Test
    void withoutADomainTheGateIsRefusedBeforeAnythingIsAsked() throws Exception {
        CannedHttp http = new CannedHttp();

        assertThatThrownBy(() -> new PipelinePhases(edgeBoot(http, Map.of())).namesReady().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(eu.wohlben.qits.cli.bootstrap.config.DomainName.missingRefusal(false));
        assertThat(http.calls).isEmpty();
    }

    /**
     * <b>A pass is the run's names-ready signal, and it is a latch</b> (qits-1430) — <b>but only a
     * PUBLIC application moves</b> (qits-2811). Before it, every bearer call goes to its alias and
     * no push is allowed. After it, the registry's name is PROVEN, so the host daemon's pushes are
     * allowed; and qits-projects, the idp and the store, every one of them
     * {@code exposure: private}, stay on their aliases — their public names resolve to the private
     * edge, which this run's container cannot reach, while the aliases answer on qits-private. A
     * later failing pass takes the proof back no more than it did before.
     */
    @Test
    void aPassingEdgeReadyProvesTheNamesAndLeavesThePrivateCallsOnTheirAliases() throws Exception {
        CannedHttp http = new CannedHttp();
        PUBLIC_NAMES.forEach(name -> http.answer(name, 401, ""));
        Map<String, String> env = new java.util.HashMap<>(DOMAIN);
        // Off, so the store read below proves that nothing but routing could add a bearer to it.
        env.put("QITS_MACHINE_AUTH", "0");
        Boot boot = edgeBoot(http, env);
        boot.state.bootstrapClientId = "prod-qits-bootstrap";
        boot.state.bootstrapSecret = "s3cr3t";
        http.answer("FORM " + boot.config.idpDialUrl() + "/token", 200,
                "{\"access_token\":\"alias-token\",\"expires_in\":3600}");

        boot.release.requests("r");
        boot.pd.health();
        assertThat(http.calls).contains("FORM " + boot.config.idpDialUrl() + "/token",
                "GET " + boot.config.releaseUrl()
                        + "/release/api/repositories/r/release-requests?state=all");
        assertThat(boot.projects.base()).isEqualTo(boot.config.projectsUrl());
        assertThat(boot.artifacts.base()).isEqualTo(boot.config.artifactsUrl());
        // The push host is the public name before the latch too — there is no other — and it is
        // simply not proven yet.
        assertThat(boot.registryHost()).isEqualTo("registry.qits.qits-dev.eu");
        assertThat(boot.registryCertificateProven()).isFalse();
        assertThat(boot.storeReadAuthorization()).isNull();

        Recorder ctx = new Recorder();
        new PipelinePhases(boot).namesReady().action().run(ctx);

        http.calls.clear();
        boot.release.requests("r");
        boot.projects.health();
        boot.pd.health();
        assertThat(http.calls).containsExactly(
                "GET " + boot.config.releaseUrl()
                        + "/release/api/repositories/r/release-requests?state=all",
                "GET " + boot.config.projectsUrl() + "/projects/q/health/ready",
                "GET " + boot.config.platformDeploymentsUrl() + "/q/health/ready");
        assertThat(boot.storeReadAuthorization()).isNull();
        assertThat(boot.artifacts.base()).isEqualTo(boot.config.artifactsUrl());
        assertThat(boot.registryHost()).isEqualTo("registry.qits.qits-dev.eu");
        assertThat(boot.registryCertificateProven()).isTrue();
        assertThat(boot.addresses.edgeReady()).isTrue();
        assertThat(boot.addresses.throughEdge(Boot.PROJECTS_LABEL)).isFalse();
        // qits-release's name is not probed, so the train's calls to it stay on the alias.
        assertThat(boot.addresses.proven(Boot.RELEASE_LABEL)).isFalse();
        assertThat(ctx.logs).anyMatch(line -> line.contains("stays on their aliases over qits-private"));

        // The proof holds through a later pass that fails.
        PUBLIC_NAMES.forEach(name -> http.answer(name, 503, ""));
        assertThatThrownBy(() -> new PipelinePhases(boot).namesReady().action()
                .run(new Recorder())).isInstanceOf(IllegalStateException.class);
        assertThat(boot.projects.base()).isEqualTo(boot.config.projectsUrl());
        assertThat(boot.addresses.proven(Boot.PROJECTS_LABEL)).isTrue();
        assertThat(boot.registryCertificateProven()).isTrue();
    }

    /** A gate that never passes moves nothing: the run stays on its aliases. */
    @Test
    void aFailedEdgeReadyLeavesEveryCallOnItsAlias() throws Exception {
        CannedHttp http = new CannedHttp();
        PUBLIC_NAMES.forEach(name -> http.answer(name, 503, ""));
        Boot boot = edgeBoot(http, DOMAIN);

        assertThatThrownBy(() -> new PipelinePhases(boot).namesReady().action()
                .run(new Recorder())).isInstanceOf(IllegalStateException.class);

        assertThat(boot.addresses.edgeReady()).isFalse();
        assertThat(boot.projects.base()).isEqualTo(boot.config.projectsUrl());
        assertThat(boot.registryHost()).isEqualTo("registry.qits.qits-dev.eu");
        assertThat(boot.registryCertificateProven()).isFalse();
    }

    /**
     * <b>A private host is asked where its real dialler stands</b> (qits-2811): every one of the
     * four names is a private application's, so none is asked from this process. One helper per
     * poll asks them all, on qits-private, resolving through qits-dns's VIP and then the
     * upstreams — the runner's own {@code --dns} list — in the payload image, whose JVM and trust
     * store answered these probes before. The lookup comes first.
     */
    @Test
    void thePrivateHostsAreProbedFromAHelperResolvingThroughTheResolverEdge() throws Exception {
        CannedHttp http = new CannedHttp();
        PUBLIC_NAMES.forEach(name -> http.answer(name, 401, ""));
        Boot boot = edgeBoot(http, DOMAIN);
        Recorder ctx = new Recorder();

        new PipelinePhases(boot).namesReady().action().run(ctx);

        ScriptedRunner runner = (ScriptedRunner) boot.runner;
        List<String> helper = new ArrayList<>(List.of("docker", "run", "--rm",
                "--network", "qits-private",
                "--dns", EDGE_VIP, "--dns", "1.1.1.1", "--dns", "9.9.9.9",
                "--entrypoint", "java", PAYLOAD_IMAGE,
                "-Xmx96m", "-cp", "/opt/qits/app/*", "eu.wohlben.qits.cli.bootstrap.api.HttpProbe"));
        PUBLIC_NAMES.forEach(name -> helper.add(name.substring("GET ".length())));
        assertThat(runner.argv.stream().filter(command -> command.contains("--rm")))
                .singleElement().isEqualTo(helper);
        assertThat(runner.lines().getFirst())
                .isEqualTo("docker network inspect --format {{.Id}} qits-private");
        assertThat(http.calls).containsExactlyElementsOf(PUBLIC_NAMES);
        assertThat(ctx.logs).anyMatch(line -> line.contains(
                "resolver: qits-dns VIP 10.231.0.5 on qits-private, then 1.1.1.1, 9.9.9.9"));
        assertThat(ctx.logs).anyMatch(line -> line.contains(
                "https://system.qits.qits-dev.eu/system/api/targets/install.sh  (through"
                        + " qits-dns)"));
    }

    /**
     * <b>A 421 is never served</b> (qits-2811): it is a service refusing a host it does not serve,
     * which proves nothing a dialler can use.
     */
    @Test
    void a421IsNeverServed() throws Exception {
        assertThat(PipelinePhases.edgeServes(new Http.Response(421, "Misdirected Request")))
                .isFalse();
        assertThat(PipelinePhases.edgeServes(new Http.Response(401, ""))).isTrue();
        CannedHttp http = new CannedHttp();
        PUBLIC_NAMES.forEach(name -> http.answer(name, 401, ""));
        http.answer(PUBLIC_NAMES.get(0), 421, "Misdirected Request");
        Boot boot = edgeBoot(http, DOMAIN);

        assertThatThrownBy(() -> new PipelinePhases(boot).namesReady().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("https://system.qits.qits-dev.eu/system/api/targets/install.sh"
                        + ": 421: Misdirected Request");
        assertThat(boot.addresses.edgeReady()).isFalse();
    }

    /**
     * <b>No qits-dns, no probe</b> (qits-2811): the wait for it is bounded by the same
     * timeout, and its end names the lookup's last miss — no private host is asked, and no address
     * is latched.
     */
    @Test
    void withoutQitsDnsNamesReadyFailsNamingTheMiss() throws Exception {
        CannedHttp http = new CannedHttp();
        PUBLIC_NAMES.forEach(name -> http.answer(name, 401, ""));
        Boot boot = edgeBoot(http, DOMAIN, false);

        assertThatThrownBy(() -> new PipelinePhases(boot).namesReady().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no resolver is deployed yet")
                .hasMessageContaining("qits-dns")
                .hasMessageContaining("seed-deploy-dns")
                .hasMessageContaining("The private hosts' probes need qits-dns");
        assertThat(http.calls).isEmpty();
        assertThat(((ScriptedRunner) boot.runner).lines())
                .noneMatch(line -> line.startsWith("docker run"));
        assertThat(boot.addresses.edgeReady()).isFalse();
    }

    // --- dns-records: the registry's record is in the zone before anything looks it up -----------

    private static final String HETZNER_TOKEN = "hetzner-token-never-printed";

    private static String zonePage(int page) {
        return "GET https://api.hetzner.cloud/v1/zones/qits-dev.eu/rrsets"
                + "?label_selector=qits-exposure%3Dpublic&per_page=100&page=" + page;
    }

    /** One page of Hetzner's RRSet listing, in its own shape: {@code rrsets} and the pagination. */
    private static String rrsets(Integer next, String... rrsets) {
        return "{\"rrsets\":[" + String.join(",", rrsets) + "],\"meta\":{\"pagination\":"
                + "{\"next_page\":" + next + "}}}";
    }

    private static String rrset(String name, String type, String value) {
        return "{\"name\":\"" + name + "\",\"type\":\"" + type + "\",\"ttl\":60,"
                + "\"labels\":{\"qits-exposure\":\"public\"},\"records\":[{\"value\":\"" + value
                + "\"}]}";
    }

    private static final String NODE = rrset("node", "A", "203.0.113.7");
    private static final String REGISTRY_CNAME = rrset("registry.qits", "CNAME",
            "node.qits-dev.eu.");

    private Boot dnsBoot(CannedHttp http) throws Exception {
        Map<String, String> env = new java.util.HashMap<>(DOMAIN);
        env.put("QITS_DNS_HETZNER_TOKEN", HETZNER_TOKEN);
        env.put("QITS_EDGE_READY_TIMEOUT", "PT0.2S");
        return edgeBoot(http, env);
    }

    private static final String ZONE_POST = "POST https://api.hetzner.cloud/v1/zones/qits-dev.eu/rrsets";

    /**
     * <b>dns-records writes the registry's missing CNAME, then passes once the zone lists both
     * records</b> (qits-2293, qits-3273): {@code node} A with the given address and the registry
     * host as a CNAME to {@code node.<domain>.}. The token is the bearer and is printed nowhere.
     */
    @Test
    void dnsRecordsWritesTheMissingRegistryNameAndPassesOnceListed() throws Exception {
        int[] asked = {0};
        CannedHttp http = new CannedHttp()
                .answer(zonePage(1), () -> new Http.Response(200,
                        ++asked[0] < 3 ? rrsets(null, NODE) : rrsets(null, NODE, REGISTRY_CNAME)))
                .answer(ZONE_POST, 201, "{}");
        Boot boot = dnsBoot(http);
        Recorder ctx = new Recorder();

        new PipelinePhases(boot).dnsRecords().action().run(ctx);

        assertThat(asked[0]).isEqualTo(3);
        assertThat(http.calls).containsOnly(zonePage(1), ZONE_POST);
        assertThat(http.calls.stream().filter(ZONE_POST::equals)).hasSize(1);
        assertThat(Json.parse(http.bodies.get(ZONE_POST)).path("name").asText())
                .isEqualTo("registry.qits");
        assertThat(http.headers.get(ZONE_POST))
                .containsEntry("Authorization", "Bearer " + HETZNER_TOKEN);
        assertThat(http.headers.get(zonePage(1)))
                .containsEntry("Authorization", "Bearer " + HETZNER_TOKEN);
        assertThat(ctx.logs).anyMatch(line -> line.contains("wrote registry.qits CNAME"));
        assertThat(ctx.logs).noneMatch(line -> line.contains(HETZNER_TOKEN));
        // Nothing dialled the registry: that is registry-ready's, and it is not latched here.
        assertThat(boot.registryCertificateProven()).isFalse();
    }

    // --- the private names before qits-dns (qits-3261) ------------------------------------------

    /** Name servers that answer {@code answers} in order, and the last one for good. */
    private static eu.wohlben.qits.cli.bootstrap.platform.ZoneServers zoneAnswers(
            List<List<String>> answers) {
        java.util.Iterator<List<String>> next = answers.iterator();
        return new eu.wohlben.qits.cli.bootstrap.platform.ZoneServers() {
            @Override
            public Map<String, List<String>> addresses(String zone, String name) {
                return Map.of("ns1.example.test.", next.hasNext() ? next.next() : answers.getLast());
            }
        };
    }

    private static final String IDP_VIP = "10.231.8.206";
    private static final String ZONE = "https://api.hetzner.cloud/v1/zones/qits-dev.eu/rrsets";

    private static String zonePage(String exposure) {
        return "GET " + ZONE + "?label_selector=qits-exposure%3D" + exposure + "&per_page=100&page=1";
    }

    private static String owned(String name, String type, String value, String exposure, int ttl) {
        return "{\"name\":\"" + name + "\",\"type\":\"" + type + "\",\"ttl\":" + ttl
                + ",\"labels\":{\"qits-exposure\":\"" + exposure + "\"},\"records\":"
                + "[{\"value\":\"" + value + "\"}]}";
    }

    /** A boot whose daemon holds qits-idp with {@link #IDP_VIP} on qits-private. */
    private Boot seedRecordBoot(CannedHttp http) throws Exception {
        Map<String, String> env = new java.util.HashMap<>(DOMAIN);
        env.put("QITS_DNS_HETZNER_TOKEN", HETZNER_TOKEN);
        return runnerBoot(new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker network inspect --format {{.Id}} qits-private")) {
                return ScriptedRunner.ok("ovl0123456789");
            }
            if (line.startsWith("docker service ls -q --filter label="
                    + "qits.platform.deployments.app-name=qits-idp")) {
                return ScriptedRunner.ok("svcidp01");
            }
            if (line.startsWith("docker service inspect") && line.endsWith("svcidp01")) {
                return ScriptedRunner.ok("ingressid 10.0.0.4/24", "ovl0123456789 " + IDP_VIP + "/20");
            }
            return ScriptedRunner.failed("unscripted: " + line);
        }), http, env);
    }

    /**
     * <b>After the idp's seed deploy, idp.qits is in the zone in qits-dns's own shape</b>: A with
     * the VIP on qits-private, {@code qits-exposure=private}, TTL 60. qits-dns's full pass wants
     * exactly that and changes nothing.
     */
    @Test
    void theIdpsPrivateNameIsWrittenInQitsDnsShape() throws Exception {
        CannedHttp http = new CannedHttp()
                .answer(zonePage("private"), 200, rrsets(null))
                .answer(zonePage("public"), 200, rrsets(null, NODE, REGISTRY_CNAME))
                .answer("POST " + ZONE, 201, "{}");
        Recorder ctx = new Recorder();

        new PipelinePhases(seedRecordBoot(http)).seedRecord(ctx, "idp", "qits-idp-goservice");

        com.fasterxml.jackson.databind.JsonNode body = Json.parse(http.bodies.get("POST " + ZONE));
        assertThat(body.path("name").asText()).isEqualTo("idp.qits");
        assertThat(body.path("type").asText()).isEqualTo("A");
        assertThat(body.path("ttl").asInt()).isEqualTo(60);
        assertThat(body.path("labels").path("qits-exposure").asText()).isEqualTo("private");
        assertThat(body.path("records").get(0).path("value").asText()).isEqualTo(IDP_VIP);
        assertThat(http.headers.get("POST " + ZONE))
                .containsEntry("Authorization", "Bearer " + HETZNER_TOKEN);
        assertThat(ctx.logs).noneMatch(line -> line.contains(HETZNER_TOKEN));
    }

    /** The record already right: nothing is written, as qits-dns would write nothing. */
    @Test
    void aRightRecordIsNotWritten() throws Exception {
        CannedHttp http = new CannedHttp()
                .answer(zonePage("private"), 200,
                        rrsets(null, owned("idp.qits", "A", IDP_VIP, "private", 60)))
                .answer(zonePage("public"), 200, rrsets(null));

        new PipelinePhases(seedRecordBoot(http)).seedRecord(new Recorder(), "idp",
                "qits-idp-goservice");

        assertThat(http.calls).containsOnly(zonePage("private"), zonePage("public"));
    }

    /** A rebootstrap's record with the old VIP is set in place, as qits-dns sets it. */
    @Test
    void aStaleVipIsSetInPlace() throws Exception {
        String set = "POST " + ZONE + "/idp.qits/A/actions/set_records";
        CannedHttp http = new CannedHttp()
                .answer(zonePage("private"), 200,
                        rrsets(null, owned("idp.qits", "A", "10.231.1.1", "private", 60)))
                .answer(zonePage("public"), 200, rrsets(null))
                .answer(set, 201, "{}");

        new PipelinePhases(seedRecordBoot(http)).seedRecord(new Recorder(), "idp",
                "qits-idp-goservice");

        assertThat(http.calls).containsExactly(zonePage("private"), zonePage("public"), set);
        assertThat(Json.parse(http.bodies.get(set)).path("records").get(0).path("value").asText())
                .isEqualTo(IDP_VIP);
    }

    /** An owned CNAME at the name is deleted and the A created back to back, as qits-dns does. */
    @Test
    void anOwnedCnameIsSwitchedToTheAddress() throws Exception {
        String delete = "DELETE " + ZONE + "/idp.qits/CNAME";
        CannedHttp http = new CannedHttp()
                .answer(zonePage("private"), 200, rrsets(null))
                .answer(zonePage("public"), 200,
                        rrsets(null, owned("idp.qits", "CNAME", "node.qits-dev.eu.", "public", 60)))
                .answer(delete, 204, "")
                .answer("POST " + ZONE, 201, "{}");

        new PipelinePhases(seedRecordBoot(http)).seedRecord(new Recorder(), "idp",
                "qits-idp-goservice");

        assertThat(http.calls).containsExactly(zonePage("private"), zonePage("public"), delete,
                "POST " + ZONE);
    }

    /** An unlabelled record at the name is a person's: a warning, and nothing changed. */
    @Test
    void anUnlabelledRecordIsLeftAlone() throws Exception {
        CannedHttp http = new CannedHttp()
                .answer(zonePage("private"), 200, rrsets(null))
                .answer(zonePage("public"), 200, rrsets(null))
                .answer("POST " + ZONE, 409, "{\"error\":{\"code\":\"uniqueness_error\"}}");
        Recorder ctx = new Recorder();

        new PipelinePhases(seedRecordBoot(http)).seedRecord(ctx, "idp", "qits-idp-goservice");

        assertThat(ctx.logs).anyMatch(line -> line.startsWith("!! ")
                && line.contains("unlabelled record at idp.qits"));
    }

    /**
     * <b>The next deployment waits for the new address</b> (qits-4838): until the zone's servers
     * answer it, and then for as long as a resolver may keep the old one.
     */
    @Test
    void aMovedNameIsWaitedForUntilTheOldAddressIsGone() throws Exception {
        CannedHttp http = new CannedHttp()
                .answer(zonePage("private"), 200,
                        rrsets(null, owned("idp.qits", "A", "10.231.1.1", "private", 60)))
                .answer(zonePage("public"), 200, rrsets(null))
                .answer("POST " + ZONE + "/idp.qits/A/actions/set_records", 201, "{}");
        Boot boot = seedRecordBoot(http);
        int[] asked = {0};
        long[] served = {0};
        boot.zoneServers = new eu.wohlben.qits.cli.bootstrap.platform.ZoneServers() {
            @Override
            public Map<String, List<String>> addresses(String zone, String name) {
                assertThat(name).isEqualTo("idp.qits.qits-dev.eu");
                if (++asked[0] < 3) {
                    return Map.of("ns1.", List.of(IDP_VIP), "ns2.", List.of("10.231.1.1"));
                }
                served[0] = System.currentTimeMillis();
                return Map.of("ns1.", List.of(IDP_VIP), "ns2.", List.of(IDP_VIP));
            }
        };
        boot.recordTtl = Duration.ofMillis(200);
        Recorder ctx = new Recorder();

        new PipelinePhases(boot).seedRecord(ctx, "idp", "qits-idp-goservice");

        assertThat(asked[0]).isEqualTo(3);
        assertThat(System.currentTimeMillis() - served[0]).isGreaterThanOrEqualTo(200);
        assertThat(ctx.logs).noneMatch(line -> line.startsWith("!! "));
    }

    /**
     * <b>Every name is there before the first deployment asks</b> (qits-4838), with the address of
     * the seed service that answers now. qits-release has no seed service, so it is left out.
     */
    @Test
    void theNamesAreWrittenForTheSeedServicesBeforeTheFirstDeployment() throws Exception {
        CannedHttp http = new CannedHttp()
                .answer(zonePage("private"), 200, rrsets(null))
                .answer(zonePage("public"), 200, rrsets(null))
                .answer("POST " + ZONE, 201, "{}");
        Map<String, String> env = new java.util.HashMap<>(DOMAIN);
        env.put("QITS_DNS_HETZNER_TOKEN", HETZNER_TOKEN);
        env.put("QITS_POLL_INTERVAL", "PT0.001S");
        Boot boot = runnerBoot(new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker network inspect --format {{.Id}} qits-private")) {
                return ScriptedRunner.ok("ovl0123456789");
            }
            if (line.startsWith("docker service inspect")) {
                return line.endsWith("qits-release") ? ScriptedRunner.failed("no such service")
                        : ScriptedRunner.ok("ovl0123456789 " + IDP_VIP + "/20");
            }
            // No service carries the deployer's label yet.
            return ScriptedRunner.ok();
        }), http, env);
        List<String> asked = new ArrayList<>();
        boot.zoneServers = new eu.wohlben.qits.cli.bootstrap.platform.ZoneServers() {
            @Override
            public Map<String, List<String>> addresses(String zone, String name) {
                asked.add(name);
                return Map.of("ns1.", List.of(IDP_VIP));
            }
        };
        Recorder ctx = new Recorder();

        new PipelinePhases(boot).seedNames().action().run(ctx);

        assertThat(asked).containsExactly("idp.qits.qits-dev.eu", "certificates.qits.qits-dev.eu",
                "projects.qits.qits-dev.eu", "workspaces.qits.qits-dev.eu",
                "events.qits.qits-dev.eu", "githost.qits.qits-dev.eu", "system.qits.qits-dev.eu");
        assertThat(http.calls.stream().filter(("POST " + ZONE)::equals)).hasSize(7);
        assertThat(ctx.logs).anyMatch(line -> line.contains("release.qits waits for its deployment"));
    }

    /** An application deployed after qits-dns writes nothing: qits-dns writes its name. */
    @Test
    void anApplicationAfterQitsDnsWritesNothing() throws Exception {
        CannedHttp http = new CannedHttp();

        new PipelinePhases(seedRecordBoot(http)).seedRecord(new Recorder(),
                "mirror", "qits-mirror");

        assertThat(http.calls).isEmpty();
    }

    /** A zone that already lists both records gets no write at all. */
    @Test
    void aZoneThatListsBothRecordsIsNotWritten() throws Exception {
        CannedHttp http = new CannedHttp().answer(zonePage(1), 200,
                rrsets(null, NODE, REGISTRY_CNAME));
        Boot boot = dnsBoot(http);

        new PipelinePhases(boot).dnsRecords().action().run(new Recorder());

        assertThat(http.calls).containsOnly(zonePage(1));
    }

    /**
     * A refused write is a log line, and the wait names what the zone holds: a registry name that
     * exists without this label is someone else's, and this run changes nothing.
     */
    @Test
    void aRefusedWriteTimesOutNamingTheMissingRecord() throws Exception {
        CannedHttp http = new CannedHttp().answer(zonePage(1), 200, rrsets(null, NODE))
                .answer(ZONE_POST, 409, "{\"error\":{\"code\":\"uniqueness_error\"}}");
        Boot boot = dnsBoot(http);
        Recorder ctx = new Recorder();

        assertThatThrownBy(() -> new PipelinePhases(boot).dnsRecords().action().run(ctx))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no registry.qits CNAME record")
                .hasMessageNotContaining("no node A")
                .hasMessageContaining("changes none that exists")
                .hasMessageNotContaining(HETZNER_TOKEN);
        assertThat(ctx.logs).anyMatch(line -> line.contains("answered 409")
                && line.contains("left as it is"));
    }

    /** A node record holding another address is not the one the run was given: no pass. */
    @Test
    void aNodeRecordWithAnotherAddressDoesNotPass() throws Exception {
        CannedHttp http = new CannedHttp().answer(zonePage(1), 200,
                rrsets(null, rrset("node", "A", "198.51.100.9"), REGISTRY_CNAME));
        Boot boot = dnsBoot(http);

        assertThatThrownBy(() -> new PipelinePhases(boot).dnsRecords().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("node A holds [198.51.100.9], not 203.0.113.7")
                .hasMessageNotContaining("CNAME");
    }

    /** Every page is read: the registry's record on page two still counts. */
    @Test
    void dnsRecordsReadsEveryPageOfTheZone() throws Exception {
        CannedHttp http = new CannedHttp()
                .answer(zonePage(1), 200, rrsets(2, NODE))
                .answer(zonePage(2), 200, rrsets(null, REGISTRY_CNAME));
        Boot boot = dnsBoot(http);

        new PipelinePhases(boot).dnsRecords().action().run(new Recorder());

        // Read once to plan the writes (none: both are on some page), once by the wait.
        assertThat(http.calls).containsExactly(zonePage(1), zonePage(2), zonePage(1), zonePage(2));
    }

    /** A zone Hetzner refuses to list is a wait that says so, never a pass. */
    @Test
    void aRefusedReadIsNoPass() throws Exception {
        CannedHttp http = new CannedHttp().answer(zonePage(1), 401,
                "{\"error\":{\"code\":\"unauthorized\"}}");
        Boot boot = dnsBoot(http);

        assertThatThrownBy(() -> new PipelinePhases(boot).dnsRecords().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the zone was not read: zones/qits-dev.eu/rrsets answered 401")
                .hasMessageNotContaining(HETZNER_TOKEN);
    }

    // --- registry-ready: the certificate every push waits for (owner ruling 2026-11-05) ----------

    private static final String REGISTRY_V2 = "GET https://registry.qits.qits-dev.eu/v2/";

    /**
     * <b>registry-ready waits for {@code registry.qits.<domain>} over a TRUSTED certificate and
     * latches that label alone.</b> A failed handshake — the placeholder — is no answer and the wait
     * goes on; the 401 of the token dance is the door. Only the registry is asked, and only the
     * registry is proven. Its reads stay on the alias all the same — it is private (qits-2811) — and
     * ci, projects and the idp wait for names-ready.
     */
    @Test
    void registryReadyWaitsForATrustedCertificateAndLatchesTheRegistryAlone() throws Exception {
        int[] asked = {0};
        CannedHttp http = new CannedHttp().answer(REGISTRY_V2, () -> ++asked[0] < 3
                ? new Http.Response(0, UNTRUSTED) : new Http.Response(401, ""));
        Boot boot = edgeBoot(http, DOMAIN);
        assertThat(boot.registryCertificateProven()).isFalse();

        new PipelinePhases(boot).registryReady().action().run(new Recorder());

        assertThat(asked[0]).isEqualTo(3);
        assertThat(http.calls).containsOnly(REGISTRY_V2);
        assertThat(boot.registryCertificateProven()).isTrue();
        assertThat(boot.registryHost()).isEqualTo("registry.qits.qits-dev.eu");
        assertThat(boot.artifacts.base()).isEqualTo(boot.config.artifactsUrl());
        assertThat(boot.addresses.throughEdge(Boot.REGISTRY_LABEL)).isFalse();
        assertThat(boot.addresses.throughEdge(Boot.RELEASE_LABEL)).isFalse();
        assertThat(boot.projects.base()).isEqualTo(boot.config.projectsUrl());
    }

    /**
     * <b>A placeholder certificate that never becomes real HOLDS the pushes</b>: the phase fails
     * naming the host and the reason, the latch stays unset, and a push phase run anyway is refused
     * before a single {@code docker push}.
     */
    @Test
    void aPlaceholderCertificateHoldsEveryPush() throws Exception {
        CannedHttp http = commissioning(new CannedHttp()).answer(REGISTRY_V2, 0, UNTRUSTED);
        ScriptedRunner runner = new ScriptedRunner(command -> ScriptedRunner.ok("sha256:abc"));
        Map<String, String> env = new java.util.HashMap<>(DOMAIN);
        env.put("QITS_POLL_INTERVAL", "PT0.001S");
        env.put("QITS_EDGE_READY_TIMEOUT", "PT0.2S");
        Boot boot = runnerBoot(runner, http, env);

        assertThatThrownBy(() -> new PipelinePhases(boot).registryReady().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("https://registry.qits.qits-dev.eu/v2/: no answer ("
                        + UNTRUSTED)
                .hasMessageContaining("DNS-01");
        assertThat(boot.registryCertificateProven()).isFalse();

        for (Phase push : List.of(new PipelinePhases(boot).imagesPublish(),
                new PipelinePhases(boot).seedImagesPublish())) {
            assertThatThrownBy(() -> push.action().run(new Recorder()))
                    .as(push.id())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("no push before registry.qits.qits-dev.eu serves a "
                            + "certificate this host trusts");
        }
        assertThat(runner.argv).noneMatch(command -> command.contains("push"));
    }

    /** Staging or no issuance can never give the registry a trusted certificate: refused at once. */
    @Test
    void registryReadyRefusesADomainWithoutAProductionCertificate() throws Exception {
        for (String mode : List.of("staging", "off")) {
            Map<String, String> env = new java.util.HashMap<>(DOMAIN);
            env.put("QITS_ACME_MODE", mode);
            CannedHttp http = new CannedHttp();
            Boot boot = edgeBoot(http, env);

            assertThatThrownBy(() -> new PipelinePhases(boot).registryReady().action()
                    .run(new Recorder()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("'" + mode + "'")
                    .hasMessageContaining("production");
            assertThat(http.calls).isEmpty();
            assertThat(boot.registryCertificateProven()).isFalse();
        }
    }

    /** A registry names-ready already proved is not asked again. */
    @Test
    void registryReadyIsSkippedOnceTheRegistryIsProven() throws Exception {
        CannedHttp http = new CannedHttp();
        Boot boot = edgeBoot(http, DOMAIN);
        boot.addresses.ready(List.of(Boot.REGISTRY_LABEL));

        assertThatThrownBy(() -> new PipelinePhases(boot).registryReady().action()
                .run(new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("registry.qits.qits-dev.eu is already proven");
        assertThat(http.calls).isEmpty();
    }

    /**
     * <b>The push host is always {@code registry.qits.<domain>}</b> — before and after either gate,
     * in every environment: there is no machine-name branch left to take.
     */
    @Test
    void thePushHostIsAlwaysThePublicRegistryName() throws Exception {
        for (String env : List.of("prod", "dev", "staging")) {
            Map<String, String> config = new java.util.HashMap<>(DOMAIN);
            config.put("QITS_ENV_NAME", env);
            Boot boot = edgeBoot(new CannedHttp(), config);
            assertThat(boot.registryHost()).isEqualTo("registry.qits.qits-dev.eu");
            boot.addresses.ready(List.of(Boot.REGISTRY_LABEL));
            assertThat(boot.registryHost()).isEqualTo("registry.qits.qits-dev.eu");
        }
    }

    @Test
    void theEdgeServesANameWhenTheServiceItselfAnswers() {
        assertThat(PipelinePhases.edgeServes(new Http.Response(401, ""))).isTrue();
        assertThat(PipelinePhases.edgeServes(new Http.Response(200, ""))).isTrue();
        assertThat(PipelinePhases.edgeServes(new Http.Response(405, ""))).isTrue();
        assertThat(PipelinePhases.edgeServes(new Http.Response(404, ""))).isFalse();
        assertThat(PipelinePhases.edgeServes(new Http.Response(503, ""))).isFalse();
        assertThat(PipelinePhases.edgeServes(new Http.Response(0, UNTRUSTED))).isFalse();
    }

    // --- the target phases' shared fixtures -------------------------------------------------------
    //
    // The two phases, driven through the two things they talk to: qits-system over a canned http
    // and docker over a scripted runner. What is asserted is what went over the wire and onto a
    // command line, because that is what a live boot would have done. The CI runner's phases were
    // driven the same way until the target replaced them (qits-1547).

    private static final String RUNNER_ID = "7c1d2f0e-5a8b-4c3d-9e1f-0a2b3c4d5e6f";

    private static final String OTHER_ID = "11111111-2222-4333-8444-555555555555";

    private static final String TOKEN = "qits_tok_abc123DEF456";

    /** Docker, as the target phase asks it: which containers, images and volumes exist. */
    private static ScriptedRunner docker(List<String> containers, boolean image, boolean volume) {
        return new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            ProcessResult edge = edgeAndCreate(line);
            if (edge != null) {
                return edge;
            }
            if (line.startsWith("docker ps -a")) {
                return ScriptedRunner.ok(containers.toArray(new String[0]));
            }
            if (line.startsWith("docker image inspect")) {
                return image ? ScriptedRunner.ok("sha256:abc") : ScriptedRunner.failed("no image");
            }
            if (line.startsWith("docker volume inspect")) {
                return volume ? ScriptedRunner.ok("[]") : ScriptedRunner.failed("no volume");
            }
            return ScriptedRunner.ok();
        });
    }

    /**
     * The boot a target phase runs in: a bootstrap client, so a machine write has a token, and the
     * domain every boot has.
     */
    private Boot runnerPhaseBoot(ScriptedRunner runner, CannedHttp http, Map<String, String> env)
            throws Exception {
        Map<String, String> config = new java.util.HashMap<>(DOMAIN);
        config.putAll(env);
        http.answer("FORM http://prod-qits-idp-goservice:8080/idp/token", 200,
                "{\"access_token\":\"bootstrap-bearer\",\"expires_in\":3600}");
        Boot boot = runnerBoot(runner, http, config);
        boot.state.bootstrapClientId = "prod-qits-bootstrap";
        boot.state.bootstrapSecret = "boot";
        // A 16 GB machine, whatever runs this suite.
        boot.hostMemory = () -> 16L << 30;
        http.answer(OFFER, 200, "{}");
        return boot;
    }

    /** The runner's {@code docker create} — its whole container contract — or null for none. */
    private static List<String> runOf(ScriptedRunner runner) {
        return runner.argv.stream().filter(command -> command.size() > 1
                && command.get(1).equals("create")).findFirst()
                .orElse(null);
    }

    private static final String QUARANTINED =
            "\"quarantined\":true,\"quarantineReason\":\"awaiting its first health check\"";

    // --- this host's target -------------------------------------------------------------------------
    //
    // What replaced both of this host's runners: the workspaces runner (qits-1535) and the CI
    // runner (qits-1547). The container is the install line's as qits-system
    // renders it, the Targets page's three shared volumes included.

    private static final String TARGETS = "http://prod-qits-system-go:8080/system/api/targets";

    /** The release memory of this host's target (qits-4827). */
    private static final String OFFER = "PATCH " + TARGETS + "/" + RUNNER_ID;

    private static final String TG_PIN = "2026.1023.112622";

    private static final String TG_CONTAINER = "qits-system-runner-7c1d2f0e-" + TG_PIN;

    private static final String TG_IMAGE_REF =
            "registry.qits.qits-dev.eu/qits/qits-system-runner-go:" + TG_PIN;

    private static final String TG_MANIFEST = "GET http://prod-qits-artifacts-goservice:8080/v2/"
            + "qits/qits-system-runner-go/manifests/" + TG_PIN;

    private static final List<String> TG_SHARED = List.of(
            "-e", "QITS_SYSTEM_RUNNER_CREDENTIAL_VOLUME=qits_shared_dot_claude",
            "-e", "QITS_SYSTEM_RUNNER_M2_VOLUME=qits_shared_m2",
            "-e", "QITS_SYSTEM_RUNNER_PNPM_VOLUME=qits_shared_pnpm");

    /** One target of qits-system's listing — a bare array of these. */
    private static String tgRow(String id, String name, boolean registered, boolean connected,
                                String lastSeenAt, String more) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"slotsTotal\":0,"
                + "\"reservations\":{\"ci\":0,\"workspace\":1,\"desk\":1},\"registered\":"
                + registered + ",\"connected\":" + connected + ",\"lastSeenAt\":"
                + (lastSeenAt == null ? "null" : "\"" + lastSeenAt + "\"")
                + (more == null ? "" : "," + more) + "}";
    }

    private static String tgListing(String... rows) {
        return "[" + String.join(",", rows) + "]";
    }

    private static List<com.fasterxml.jackson.databind.JsonNode> tgTargets(String... rows) {
        return eu.wohlben.qits.cli.bootstrap.api.SystemApi.targetsIn(
                new Http.Response(200, tgListing(rows)));
    }

    /** What qits-system's create and rotation answer: the target, the token, the line. */
    private static String tgRegistration(String id, String token) {
        return "{\"target\":" + tgRow(id, "localhost", false, false, null, null)
                + ",\"registrationToken\":\"" + token + "\",\"installLine\":"
                + eu.wohlben.qits.cli.bootstrap.api.Json.quote("curl -fsSL -H 'Authorization: "
                + "Bearer " + token + "' https://system.qits.qits-dev.eu/system/api/targets/"
                + "install.sh | sudo env QITS_SYSTEM_RUNNER_URL='https://system.qits.qits-dev.eu'"
                + " QITS_SYSTEM_RUNNER_ID='" + id + "' "
                + "QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN='" + token + "' "
                + "QITS_SYSTEM_RUNNER_SLOTS='2' sh") + "}";
    }

    private static final String TG_EXTERNAL = tgRow(OTHER_ID, "node-2", true, true,
            "2026-10-23T10:00:00Z", null);

    /** The short name of the host every test here runs on. */
    private static final String HOST_NAME = "platform-host";

    private static PipelinePhases.RunnerClaim tgClaim(java.util.Optional<String> recorded,
                                                      String... rows) {
        return PipelinePhases.targetDecision(tgTargets(rows), recorded, () -> HOST_NAME).claim();
    }

    /** A cold platform: qits-system lists no target, so this installation declares its own. */
    @Test
    void anEmptyTargetListingIsDeclared() {
        assertThat(tgClaim(java.util.Optional.empty()))
                .isEqualTo(PipelinePhases.RunnerClaim.DECLARE);
        assertThat(tgClaim(java.util.Optional.of(RUNNER_ID)))
                .isEqualTo(PipelinePhases.RunnerClaim.DECLARE);
    }

    /** The recorded id is proof on its own, beside somebody else's targets too. */
    @Test
    void theTargetWithTheRecordedIdIsOursWhateverItsName() {
        for (String name : List.of("localhost", HOST_NAME, "ubuntu-16gb-fsn1-1")) {
            assertThat(tgClaim(java.util.Optional.of(RUNNER_ID), TG_EXTERNAL,
                    tgRow(RUNNER_ID, name, true, true, "2026-10-23T10:00:00Z", null)))
                    .as(name).isEqualTo(PipelinePhases.RunnerClaim.OURS);
        }
        // Another target took the old name, or has this host's: the id decides, not the name.
        for (String name : List.of("localhost", HOST_NAME)) {
            PipelinePhases.RunnerDecision decision = PipelinePhases.targetDecision(tgTargets(
                    tgRow(OTHER_ID, name, true, true, "2026-10-23T10:00:00Z", null),
                    tgRow(RUNNER_ID, "renamed", true, true, "2026-10-23T10:00:00Z", null)),
                    java.util.Optional.of(RUNNER_ID), () -> HOST_NAME);
            assertThat(decision.claim()).isEqualTo(PipelinePhases.RunnerClaim.OURS);
            assertThat(decision.row().path("id").asText()).isEqualTo(RUNNER_ID);
        }
    }

    /**
     * <b>The crash window</b> — the only target, never registered, never seen — is adopted: a boot
     * that died between the create and the record left it, and nothing ever ran as it.
     */
    @Test
    void aLoneNeverUsedTargetOfABootstrapsNameIsAdopted() {
        // The hostname is this version's name, localhost that of every version before qits-4999.
        for (String name : List.of(HOST_NAME, "localhost")) {
            PipelinePhases.RunnerDecision lone = PipelinePhases.targetDecision(
                    tgTargets(tgRow(RUNNER_ID, name, false, false, null, null)),
                    java.util.Optional.empty(), () -> HOST_NAME);
            assertThat(lone.claim()).as(name).isEqualTo(PipelinePhases.RunnerClaim.OURS);
            assertThat(lone.row().path("id").asText()).isEqualTo(RUNNER_ID);
        }
        // Declared by a person a minute ago, perhaps: nothing says it is this host's.
        assertThat(tgClaim(java.util.Optional.empty(),
                tgRow(RUNNER_ID, "node-2", false, false, null, null)))
                .isEqualTo(PipelinePhases.RunnerClaim.NOT_OURS);
        // Used once, or not alone: a name proves nothing.
        for (String name : List.of(HOST_NAME, "localhost")) {
            assertThat(tgClaim(java.util.Optional.empty(),
                    tgRow(RUNNER_ID, name, true, false, null, null)))
                    .isEqualTo(PipelinePhases.RunnerClaim.NOT_OURS);
            assertThat(tgClaim(java.util.Optional.empty(),
                    tgRow(RUNNER_ID, name, false, false, "2026-10-23T10:00:00Z", null)))
                    .isEqualTo(PipelinePhases.RunnerClaim.NOT_OURS);
            assertThat(tgClaim(java.util.Optional.empty(), TG_EXTERNAL,
                    tgRow(RUNNER_ID, name, false, false, null, null)))
                    .isEqualTo(PipelinePhases.RunnerClaim.NOT_OURS);
        }
    }

    /** The hostname up to its first dot in lower case, or the setting; what is no name is refused. */
    @Test
    void aNewTargetsNameIsADnsLabelOrRefused() {
        for (String name : List.of("ubuntu-16gb-fsn1-1", "a", "a".repeat(63), "xn--caf-dma")) {
            assertThat(PipelinePhases.requireNewTargetName(name)).isEqualTo(name);
        }
        for (String name : List.of("", "1host", "my_host", "host-", "-host", "Host", "a.b",
                "a".repeat(64), "localhost", "capacity", "usage", "warm-images",
                "a1a25641-1c9d-764b-89ef-c5cfb830e3f9", "a1a256411c9d764b89efc5cfb830e3f9")) {
            assertThatThrownBy(() -> PipelinePhases.requireNewTargetName(name)).as(name)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Set QITS_TARGET_NAME in .env and rerun");
        }
    }

    /** The setting names the target in the hostname's place, and a bad one declares nothing. */
    @Test
    void theSettingNamesTheTargetInTheHostnamesPlace() throws Exception {
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing())
                .answer("POST " + TARGETS, 201, tgRegistration(RUNNER_ID, TOKEN));
        startTarget(runnerPhaseBoot(docker(List.of(), true, true), http,
                Map.of("QITS_TARGET_NAME", "build-box")), new Recorder());
        assertThat(http.bodies.get("POST " + TARGETS)).startsWith("{\"name\":\"build-box\",");

        CannedHttp refused = new CannedHttp().answer("GET " + TARGETS, 200, tgListing());
        assertThatThrownBy(() -> startTarget(runnerPhaseBoot(docker(List.of(), true, true), refused,
                Map.of("QITS_TARGET_NAME", "build_box")), new Recorder()))
                .hasMessageContaining("'build_box' cannot be the name of this host's target");
        assertThat(tgCalls(refused)).containsExactly("GET " + TARGETS);
    }

    /**
     * <b>A rerun over a renamed target</b> keeps it: nothing is declared and nothing renamed, the
     * hostname's own validity included, which only a new target needs.
     */
    @Test
    void aRerunKeepsARenamedTargetOnAHostWhoseNameIsNoTargetName() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing(TG_EXTERNAL,
                tgRow(RUNNER_ID, "renamed", true, true, "2026-10-23T10:00:00Z",
                        "\"quarantined\":false")));
        Boot boot = runnerPhaseBoot(docker(List.of(TG_CONTAINER + " running"), true, true), http,
                Map.of("QITS_TARGET_NAME", "1_host"));

        startTarget(boot, new Recorder());
        new PipelinePhases(boot).localhostTargetConnected().action().run(new Recorder());

        assertThat(boot.state.targetId).isEqualTo(RUNNER_ID);
        assertThat(boot.state.targetName).isEqualTo("renamed");
        assertThat(boot.state.targetContainer).isEqualTo(TG_CONTAINER);
        assertThat(beyondTheBearer(http)).containsOnly("GET " + TARGETS);
        assertThat(Files.readString(temp.resolve(".qits-bootstrap.env")))
                .contains("LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n");
    }

    /**
     * <b>THE LIVE ESTATE</b>: targets a person installed and no localhost, a localhost with another
     * id than the recorded one, or one that was used — all somebody else's.
     */
    @Test
    void aForeignLocalhostTargetOrOtherTargetsAreSomebodyElses() {
        PipelinePhases.RunnerDecision foreign = PipelinePhases.targetDecision(
                tgTargets(tgRow(RUNNER_ID, "localhost", true, true, "2026-10-23T10:00:00Z",
                        null)), java.util.Optional.of(OTHER_ID), () -> HOST_NAME);
        assertThat(foreign.claim()).isEqualTo(PipelinePhases.RunnerClaim.NOT_OURS);
        assertThat(foreign.reason()).contains(RUNNER_ID).contains("recorded " + OTHER_ID);
        assertThat(tgClaim(java.util.Optional.empty(),
                tgRow(RUNNER_ID, "localhost", true, false, null, null)))
                .isEqualTo(PipelinePhases.RunnerClaim.NOT_OURS);
        PipelinePhases.RunnerDecision others = PipelinePhases.targetDecision(
                tgTargets(TG_EXTERNAL), java.util.Optional.empty(), () -> HOST_NAME);
        assertThat(others.claim()).isEqualTo(PipelinePhases.RunnerClaim.NOT_OURS);
        assertThat(others.reason()).contains("1 target").contains("recorded no target");
        assertThat(tgClaim(java.util.Optional.empty(), TG_EXTERNAL,
                tgRow(RUNNER_ID, "localhost", false, false, null, null)))
                .isEqualTo(PipelinePhases.RunnerClaim.NOT_OURS);
    }

    /**
     * <b>THE CONTAINER IS THE INSTALL LINE'S, element for element</b> — the toolkit template's
     * {@code docker run} as qits-system renders it: the three values in the template's order, the
     * token by NAME, then the Targets page's three shared volumes. <b>Made a {@code create} with
     * qits-dns's {@code --dns} list</b>, the VIP first (qits-2811) — qits-2775's successor
     * shape. No {@code --network}: the primary network stays the default bridge, and qits-private
     * is joined after the create. No builder: nothing else the line does not set.
     */
    @Test
    void theTargetRunnerContainerIsTheInstallLinesOwn() throws Exception {
        Boot boot = runnerPhaseBoot(docker(List.of(), true, true), new CannedHttp(), Map.of());
        Cmd run = new PipelinePhases(boot).targetRunCommand(RUNNER_ID, TG_PIN,
                TG_IMAGE_REF, 3, TOKEN, "https://system.qits.qits-dev.eu", EDGE_DNS);

        List<String> expected = new ArrayList<>(List.of(
                "docker", "create",
                "--name", TG_CONTAINER,
                "--restart", "unless-stopped",
                "--label", "qits.system.runner.process=" + RUNNER_ID,
                "--label", "qits.system.runner.version=" + TG_PIN,
                "-v", "/var/run/docker.sock:/var/run/docker.sock",
                "-v", "qits-system-runner-state-7c1d2f0e:/var/lib/qits-system-runner",
                "-e", "QITS_SYSTEM_RUNNER_ID=" + RUNNER_ID,
                "-e", "QITS_SYSTEM_RUNNER_SLOTS=3",
                "-e", "QITS_SYSTEM_RUNNER_URL=https://system.qits.qits-dev.eu",
                "-e", "QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN"));
        expected.addAll(TG_SHARED);
        expected.addAll(List.of("--dns", EDGE_VIP, "--dns", "1.1.1.1", "--dns", "9.9.9.9"));
        expected.add(TG_IMAGE_REF);
        assertThat(run.command()).containsExactlyElementsOf(expected);
        assertThat(run.command()).doesNotContain("--network")
                .noneMatch(argument -> argument.contains("BUILDKIT"))
                .noneMatch(argument -> argument.contains(TOKEN));
        assertThat(run.environment())
                .containsEntry("QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN", TOKEN);
        assertThat(run.maskText("refused " + TOKEN)).isEqualTo("refused ***");

        Cmd registered = new PipelinePhases(boot).targetRunCommand(RUNNER_ID, TG_PIN,
                TG_IMAGE_REF, 3, null, "https://system.qits.qits-dev.eu", EDGE_DNS);
        assertThat(registered.command())
                .doesNotContain("QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN")
                .containsSubsequence(TG_SHARED);
        assertThat(registered.environment()).isEmpty();
    }

    /**
     * {@code target-localhost} then {@code target-runner}, on one instance: the declaration hands
     * the runner what it settled, in memory, as the plan's single {@code PipelinePhases} does.
     */
    private static void startTarget(Boot boot, eu.wohlben.qits.cli.bootstrap.engine.PhaseContext ctx)
            throws Exception {
        PipelinePhases phases = new PipelinePhases(boot);
        phases.localhostTarget().action().run(ctx);
        phases.localhostRunner().action().run(ctx);
    }

    // --- this host, joined to its own private network (qits-2830) -------------------------------

    /** The bootstrap's own bearer, as runnerPhaseBoot's idp mints it. */
    private static final String BEARER = "bootstrap-bearer";

    /**
     * A host as {@code host-join} finds it: whether it is already joined as the target, what the
     * join answers, what the wait sees and what the registry probe prints. Every other docker call
     * answers ok.
     */
    private static ScriptedRunner hostDocker(boolean joined, ProcessResult join, ProcessResult reach,
                                             String probe) {
        return new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker info")) {
                return ScriptedRunner.ok("Platform-Host.example.org");
            }
            if (line.contains("/etc/qits/node-tunnel/bootstrap-target 2>/dev/null")) {
                return joined ? ScriptedRunner.ok() : ScriptedRunner.failed();
            }
            if (line.contains(" join --url ")) {
                return join;
            }
            if (line.contains("nc -z -w 3 100.96.0.1 53")) {
                return reach;
            }
            if (line.contains("curlimages/curl")) {
                return ScriptedRunner.ok(probe);
            }
            return ScriptedRunner.ok();
        });
    }

    private Boot joinBoot(ScriptedRunner runner) throws Exception {
        Boot boot = runnerPhaseBoot(runner, new CannedHttp(), Map.of(
                "QITS_POLL_INTERVAL", "PT0.001S", "QITS_EDGE_READY_TIMEOUT", "PT0.2S"));
        boot.state.targetId = RUNNER_ID;
        return boot;
    }

    private static final ProcessResult REACHED = ScriptedRunner.ok("reached 100.96.0.1:53");

    /**
     * <b>A HOST WITH NO TUNNEL IS JOINED</b>: the forward on qits-private to network-access's alias,
     * the helper fetched through it and installed, the join in the host's namespaces as the
     * target under the host's short name, the target recorded, and the forward removed — then the
     * wait and the 401. The bearer is an environment NAME on every command line and a value only in
     * the process's environment, masked.
     */
    @Test
    void aHostWithNoTunnelIsJoinedThroughATemporaryForward() throws Exception {
        ScriptedRunner runner = hostDocker(false, ScriptedRunner.ok("joined the private network as "
                + "100.96.0.16"), REACHED, "401");
        Boot boot = joinBoot(runner);
        Recorder ctx = new Recorder();

        new PipelinePhases(boot).hostJoin().action().run(ctx);

        List<String> lines = runner.lines();
        String create = "docker create --name qits-bootstrap-host-join "
                + "--label qits.bootstrap.temporary=true --network qits-private -p 127.0.0.1:18090:8080 "
                + "alpine/socat TCP-LISTEN:8080,fork,reuseaddr TCP:prod-qits-network-access-goservice:8080";
        assertThat(lines).contains(create);
        String fetch = lines.stream().filter(line -> line.contains("wget ")).findFirst()
                .orElseThrow();
        assertThat(fetch).startsWith("docker run --rm --privileged --pid=host --network host "
                        + "-e QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN alpine:3 sh -c ")
                .contains("--header \"Authorization: Bearer $QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN\"")
                .contains("'http://127.0.0.1:18090/network-access/api/nodes/qits-node-tunnel'")
                .contains("chmod 0755 /usr/local/bin/qits-node-tunnel.new")
                .contains("mv -f /usr/local/bin/qits-node-tunnel.new /usr/local/bin/qits-node-tunnel");
        String join = "docker run --rm --privileged --pid=host --network host "
                + "-e QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN alpine:3 nsenter -t 1 -m -n -- "
                + "/usr/local/bin/qits-node-tunnel join --url http://127.0.0.1:18090/network-access "
                + "--target " + RUNNER_ID + " --name platform-host";
        assertThat(lines).contains(join);
        String record = lines.stream().filter(line -> line.contains("printf"))
                .findFirst().orElseThrow();
        assertThat(record).endsWith("> /etc/qits/node-tunnel/bootstrap-target sh " + RUNNER_ID);
        // The order: a leftover forward goes, the forward stands, helper, join, record, the forward
        // goes again — and only then the wait and the proof.
        assertThat(lines).containsSubsequence("docker rm -f qits-bootstrap-host-join", create,
                "docker start qits-bootstrap-host-join", fetch, join, record,
                "docker rm -f qits-bootstrap-host-join");
        int removed = lines.lastIndexOf("docker rm -f qits-bootstrap-host-join");
        assertThat(lines.subList(removed, lines.size()))
                .anyMatch(line -> line.contains("nc -z -w 3 100.96.0.1 53"))
                .noneMatch(line -> line.contains("curlimages/curl"));
        // The bearer: a value only in the environment of the two commands that need it.
        assertThat(lines).noneMatch(line -> line.contains(BEARER));
        assertThat(ctx.logs).noneMatch(line -> line.contains(BEARER));
        List<Cmd> carrying = runner.cmds.stream()
                .filter(cmd -> cmd.environment().containsKey(HostJoin.TOKEN_ENV)).toList();
        assertThat(carrying).hasSize(2).allSatisfy(cmd -> {
            assertThat(cmd.environment()).containsEntry(HostJoin.TOKEN_ENV, BEARER);
            assertThat(cmd.maskText("said " + BEARER)).isEqualTo("said ***");
        });
        assertThat(String.join(" ", carrying.get(0).command())).isEqualTo(fetch);
        assertThat(String.join(" ", carrying.get(1).command())).isEqualTo(join);
    }

    /**
     * <b>registry-tunnel asks with the name resolved by the tunnel's resolver</b>, and prints the
     * status alone (qits-3273: after the registry's seed deploy, not in host-join).
     */
    @Test
    void theRegistryIsProvedThroughTheTunnelsResolverFromTheHost() throws Exception {
        ScriptedRunner runner = hostDocker(true, ScriptedRunner.ok(), REACHED, "401");
        Recorder ctx = new Recorder();

        new PipelinePhases(joinBoot(runner)).registryTunnel().action().run(ctx);

        // Resolved by the tunnel's resolver, never pinned to the private edge (qits-3261).
        assertThat(runner.lines()).contains("docker run --rm --dns 100.96.0.1 curlimages/curl -s -o "
                + "/dev/null -w %{http_code} --connect-timeout 5 --max-time 20 "
                + "https://registry.qits.qits-dev.eu/v2/");
        assertThat(runner.lines()).noneMatch(line -> line.contains("--resolve"));
        assertThat(ctx.logs).contains("  https://registry.qits.qits-dev.eu/v2/, resolved by "
                + "100.96.0.1, answers 401");
    }

    /**
     * <b>A RERUN ON A JOINED HOST JOINS NOTHING</b>: the unit is active and the record names this
     * target, so there is no forward, no helper and no join — only the wait and the proof.
     */
    @Test
    void aHostAlreadyJoinedAsTheTargetOnlyWaits() throws Exception {
        ScriptedRunner runner = hostDocker(true, ScriptedRunner.failed("must not run"), REACHED,
                "401");
        Recorder ctx = new Recorder();

        new PipelinePhases(joinBoot(runner)).hostJoin().action().run(ctx);

        assertThat(runner.lines()).noneMatch(line -> line.contains("qits-bootstrap-host-join")
                || line.contains("wget ") || line.contains(" join --url ")
                || line.contains("printf"));
        assertThat(runner.lines().getFirst())
                .contains("systemctl is-active --quiet qits-node-tunnel && [ \"$(cat "
                        + "/etc/qits/node-tunnel/bootstrap-target 2>/dev/null)\" = \"$1\" ] sh "
                        + RUNNER_ID);
        assertThat(runner.lines()).anyMatch(line -> line.contains("nc -z -w 3 100.96.0.1 53"))
                .noneMatch(line -> line.contains("curlimages/curl"));
        assertThat(runner.cmds).noneMatch(cmd -> cmd.environment().containsKey(HostJoin.TOKEN_ENV));
        assertThat(ctx.logs).anyMatch(line -> line.contains("joined as target " + RUNNER_ID
                + " — no join, only the wait"));
    }

    /**
     * <b>A REFUSED JOIN FAILS THE PHASE WITH THE HELPER'S OWN WORDS</b> — a 409 while no private
     * edge has announced itself, a host with no /dev/net/tun — and the forward is removed anyway.
     * Nothing is recorded and nothing is waited for.
     */
    @Test
    void aRefusedJoinFailsWithTheHelpersOutputAndStillRemovesTheForward() throws Exception {
        for (String refusal : List.of(
                "qits-network-access refused the join: 409 no private edge has announced itself",
                "qits-node-tunnel: this host has no usable /dev/net/tun (no such file)",
                "this host does not run systemd, so qits-node-tunnel cannot keep the tunnel up")) {
            ScriptedRunner runner = hostDocker(false, ScriptedRunner.failed(refusal), REACHED, "401");

            assertThatThrownBy(() -> new PipelinePhases(joinBoot(runner)).hostJoin().action()
                    .run(new Recorder()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("qits-node-tunnel join did not join this host")
                    .hasMessageContaining(refusal)
                    .hasMessageNotContaining(BEARER);

            List<String> lines = runner.lines();
            assertThat(lines.getLast()).isEqualTo("docker rm -f qits-bootstrap-host-join");
            assertThat(lines).noneMatch(line -> line.contains("printf")
                    || line.contains("nc -z") || line.contains("curlimages/curl"));
        }
    }

    /**
     * <b>A 409 is a gateway that has not reported its tunnel yet, and is asked again</b> (qits-4849).
     * Another refusal is final at once.
     */
    @Test
    void aJoinRefusedAsTooEarlyIsRepeatedAndNoOther() throws Exception {
        for (int status : List.of(409, 403)) {
            int[] joins = {0};
            ScriptedRunner base = hostDocker(false, ScriptedRunner.ok(), REACHED, "401");
            ScriptedRunner runner = new ScriptedRunner(command ->
                    String.join(" ", command).contains(" join --url ") && ++joins[0] < 3
                            ? ScriptedRunner.failed("qits-network-access refused the join: " + status
                                    + " no edge has reported itself")
                            : base.run(Cmd.of(command), null));
            Phase join = new PipelinePhases(joinBoot(runner)).hostJoin();

            if (status == 409) {
                join.action().run(new Recorder());
                assertThat(runner.lines()).anyMatch(line -> line.contains("printf"));
            } else {
                assertThatThrownBy(() -> join.action().run(new Recorder()))
                        .hasMessageContaining("refused the join: 403");
            }
            assertThat(joins[0]).isEqualTo(status == 409 ? 3 : 1);
        }
    }

    /** A helper that cannot be fetched fails the phase too, and the forward goes with it. */
    @Test
    void aHelperThatCannotBeFetchedFailsAndRemovesTheForward() throws Exception {
        ScriptedRunner base = hostDocker(false, ScriptedRunner.ok(), REACHED, "401");
        ScriptedRunner runner = new ScriptedRunner(command ->
                String.join(" ", command).contains("wget ")
                        ? ScriptedRunner.failed("wget: server returned error: HTTP/1.1 401 Unauthorized")
                        : base.run(Cmd.of(command), null));

        assertThatThrownBy(() -> new PipelinePhases(joinBoot(runner)).hostJoin().action()
                .run(new Recorder()))
                .hasMessageContaining("fetching qits-node-tunnel")
                .hasMessageContaining("401 Unauthorized");
        assertThat(runner.lines().getLast()).isEqualTo("docker rm -f qits-bootstrap-host-join");
        assertThat(runner.lines()).noneMatch(line -> line.contains(" join --url "));
    }

    /**
     * <b>THE WAIT IS BOUNDED</b>: a tunnel that never comes up ends the phase at
     * {@code QITS_EDGE_READY_TIMEOUT}, naming what the last poll saw and where to look.
     */
    @Test
    void aTunnelThatNeverComesUpTimesOut() throws Exception {
        ScriptedRunner runner = hostDocker(true, ScriptedRunner.ok(),
                ScriptedRunner.failed("qits-node-tunnel is not active"), "401");

        assertThatThrownBy(() -> new PipelinePhases(joinBoot(runner)).hostJoin().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gave up waiting for this host's qits0 tunnel to 100.96.0.1")
                .hasMessageContaining("last seen: qits-node-tunnel is not active")
                .hasMessageContaining("journalctl -u qits-node-tunnel");
        assertThat(runner.lines()).noneMatch(line -> line.contains("curlimages/curl"));
    }

    /** A tunnel that comes up after a few polls passes, and only then is the registry probed. */
    @Test
    void theWaitPassesOnceTheUnitIsActiveAndThePrivateEdgeAnswers() throws Exception {
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
        ScriptedRunner base = hostDocker(true, ScriptedRunner.ok(), REACHED, "401");
        ScriptedRunner runner = new ScriptedRunner(command ->
                String.join(" ", command).contains("nc -z -w 3 100.96.0.1 53")
                        && polls.incrementAndGet() < 3
                        ? ScriptedRunner.failed("no TCP connect to 100.96.0.1:53")
                        : base.run(Cmd.of(command), null));

        new PipelinePhases(joinBoot(runner)).hostJoin().action().run(new Recorder());

        assertThat(polls.get()).isEqualTo(3);
        // The registry is proved by registry-tunnel, after its seed deploy (qits-3273).
        assertThat(runner.lines()).noneMatch(line -> line.contains("curlimages/curl"));
    }

    /**
     * <b>A REGISTRY THAT DOES NOT ANSWER 401 THROUGH THE TUNNEL FAILS THE PHASE</b>, once its
     * wait is over: a timeout ({@code 000}) is a host that would fail every private pull.
     */
    @Test
    void aRegistryThatDoesNotAnswerThroughTheTunnelFailsThePhase() throws Exception {
        for (String probe : List.of("000", "421")) {
            ScriptedRunner runner = hostDocker(true, ScriptedRunner.ok(), REACHED, probe);

            assertThatThrownBy(() -> new PipelinePhases(joinBoot(runner)).registryTunnel().action()
                    .run(new Recorder()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("https://registry.qits.qits-dev.eu/v2/ through 100.96.0.1")
                    .hasMessageContaining("last seen: " + probe)
                    .hasMessageContaining("ingress: direct");
        }
    }

    /**
     * <b>Once docker-anchor has read the platform CA, the tunnel probe trusts it too</b>
     * (qits-3273): the bundle goes in by environment, beside the public roots, and curl is told to
     * use both. Without anchors the probe is the plain one.
     */
    @Test
    void theTunnelProbeTrustsThePlatformCaBesideThePublicRoots() {
        String pem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----";

        List<String> probe = HostJoin.registryProbe("registry.qits.qits-dev.eu", pem);

        assertThat(probe).containsSubsequence("--dns", "100.96.0.1")
                .contains("QITS_PLATFORM_ANCHORS=" + pem).contains("sh");
        assertThat(probe.getLast()).contains("cat /etc/ssl/certs/ca-certificates.crt > /tmp/qits-ca.pem")
                .contains("--cacert /tmp/qits-ca.pem")
                .contains("'https://registry.qits.qits-dev.eu/v2/'");
        assertThat(HostJoin.registryProbe("registry.qits.qits-dev.eu", ""))
                .isEqualTo(HostJoin.registryProbe("registry.qits.qits-dev.eu"))
                .doesNotContain("--cacert");
    }

    /** No target of this installation's, no node to join as: skipped, and no docker at all. */
    @Test
    void noTargetMeansNoJoin() throws Exception {
        ScriptedRunner runner = hostDocker(false, ScriptedRunner.ok(), REACHED, "401");
        Boot boot = joinBoot(runner);
        boot.state.targetId = null;

        assertThatThrownBy(() -> new PipelinePhases(boot).hostJoin().action()
                .run(new Recorder()))
                .isInstanceOf(PhaseSkipped.class);
        assertThat(runner.lines()).isEmpty();
    }

    /** The line qits-system pins its runner in. */
    private static void writeRunnerPin(Boot boot, String version) throws Exception {
        Path pins = boot.state.repoDir("system").resolve(SeedPhases.SYSTEM_PINS_FILE);
        Files.createDirectories(pins.getParent());
        Files.writeString(pins, "ARG SYSTEM_RUNNER=registry.qits.${QITS_DOMAIN}/"
                + SeedPhases.SYSTEM_RUNNER_IMAGE + ":" + version + "\n", StandardCharsets.UTF_8);
    }

    /** The boot a target phase runs in, with qits-system's runner pin. */
    private Boot tgPhaseBoot(ScriptedRunner runner, CannedHttp http) throws Exception {
        Boot boot = runnerPhaseBoot(runner, http, Map.of());
        writeRunnerPin(boot, TG_PIN);
        return boot;
    }

    /**
     * Every call but the bootstrap's own token mint: qits-system is dialled with that bearer alone
     * (qits-1333), so minting it is the one call besides the targets doors' own.
     */
    private static List<String> beyondTheBearer(CannedHttp http) {
        return http.calls.stream()
                .filter(call -> !call.equals("FORM http://prod-qits-idp-goservice:8080/idp/token")).toList();
    }

    private static List<String> tgCalls(CannedHttp http) {
        return http.calls.stream().filter(call -> call.contains("-qits-system-go:")).toList();
    }

    /**
     * <b>A COLD PLATFORM, whole.</b> The store answers for the pinned image, the host pulls it with
     * this run's own client, the three shared volumes are made sure of, the target is declared with
     * its reservations and recorded before anything else, the stale client goes, and the container
     * starts on the line's contract with this host's computed slots and the token from the
     * answer's own field.
     */
    @Test
    void aColdPlatformGetsItsTargetDeclaredRecordedAndStarted() throws Exception {
        List<String> configs = new ArrayList<>();
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            ProcessResult edge = edgeAndCreate(line);
            if (edge != null) {
                return edge;
            }
            if (line.startsWith("docker ps -a") || line.startsWith("docker image inspect")
                    || line.startsWith("docker volume inspect")) {
                return line.startsWith("docker ps -a") ? ScriptedRunner.ok()
                        : ScriptedRunner.failed("absent");
            }
            if (command.contains("pull")) {
                try {
                    configs.add(Files.readString(Path.of(command.get(2)).resolve("config.json")));
                } catch (java.io.IOException e) {
                    configs.add("unreadable: " + e);
                }
            }
            return ScriptedRunner.ok();
        });
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, 200, tgListing())
                .answer(TG_MANIFEST, 200, "")
                .answer("POST " + TARGETS, 201, tgRegistration(RUNNER_ID, TOKEN));
        Boot boot = tgPhaseBoot(runner, http);
        Recorder ctx = new Recorder();

        startTarget(boot, ctx);

        int slots = eu.wohlben.qits.cli.bootstrap.platform.TargetSlots.targetSlotsFor(
                16L << 30, 2);
        assertThat(http.bodies.get("POST " + TARGETS))
                .isEqualTo("{\"name\":\"platform-host\",\"description\":\"this platform's own host,"
                        + " declared by qits-bootstrap\",\"reservations\":{\"workspace\":1,"
                        + "\"desk\":1}}");
        assertThat(http.headers.get("POST " + TARGETS))
                .containsEntry("Authorization", "Bearer bootstrap-bearer");
        assertThat(Files.readString(temp.resolve(".qits-bootstrap.env")))
                .contains("LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n");

        // Release memory, which the create cannot set, and before the runner's first ack.
        assertThat(http.bodies.get(OFFER)).isEqualTo("{\"releaseMemory\":10240}");
        assertThat(http.headers.get(OFFER)).containsEntry("Authorization", "Bearer bootstrap-bearer");
        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS, "POST " + TARGETS, OFFER);

        // The pull: by the host's daemon, over the public registry name, with a config of its own.
        assertThat(runner.lines()).anyMatch(line -> line.startsWith("docker --config ")
                && line.endsWith(" pull " + TG_IMAGE_REF));
        assertThat(configs).singleElement().asString().contains("registry.qits.qits-dev.eu");
        // The external volumes exist before the runner that may only mount them starts.
        assertThat(runner.lines()).containsSubsequence(
                "docker volume create qits_shared_dot_claude",
                "docker volume create qits_shared_m2",
                "docker volume create qits_shared_pnpm",
                String.join(" ", runOf(runner)));

        List<String> expected = new ArrayList<>(List.of(
                "docker", "create",
                "--name", TG_CONTAINER,
                "--restart", "unless-stopped",
                "--label", "qits.system.runner.process=" + RUNNER_ID,
                "--label", "qits.system.runner.version=" + TG_PIN,
                "-v", "/var/run/docker.sock:/var/run/docker.sock",
                "-v", "qits-system-runner-state-7c1d2f0e:/var/lib/qits-system-runner",
                "-e", "QITS_SYSTEM_RUNNER_ID=" + RUNNER_ID,
                "-e", "QITS_SYSTEM_RUNNER_SLOTS=" + slots,
                "-e", "QITS_SYSTEM_RUNNER_URL=https://system.qits.qits-dev.eu",
                "-e", "QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN"));
        expected.addAll(TG_SHARED);
        expected.addAll(List.of("--dns", EDGE_VIP, "--dns", "1.1.1.1", "--dns", "9.9.9.9"));
        expected.add(TG_IMAGE_REF);
        assertThat(runOf(runner)).containsExactlyElementsOf(expected);
        // qits-2775's three steps, by the id the create printed: joined to qits-private BEFORE
        // the runner's process ever runs, then started.
        assertThat(runner.lines()).containsSubsequence(String.join(" ", runOf(runner)),
                "docker network connect qits-private " + CREATED_ID,
                "docker start " + CREATED_ID);
        assertThat(runner.lines()).containsSubsequence(
                "docker run --rm --entrypoint rm -v qits-system-runner-state-7c1d2f0e:"
                        + "/var/lib/qits-system-runner " + TG_IMAGE_REF
                        + " -f /var/lib/qits-system-runner/client.json",
                String.join(" ", runOf(runner)));
        Cmd run = runner.cmds.stream().filter(cmd -> cmd.command().equals(runOf(runner)))
                .findFirst().orElseThrow();
        assertThat(run.environment())
                .containsEntry("QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN", TOKEN);
        assertThat(runner.lines()).noneMatch(line -> line.contains(TOKEN));
        assertThat(ctx.logs).noneMatch(line -> line.contains(TOKEN));

        assertThat(boot.state.targetId).isEqualTo(RUNNER_ID);
        assertThat(boot.state.targetContainer).isEqualTo(TG_CONTAINER);
    }

    /**
     * <b>THE DECLARATION PULLS NOTHING AND STARTS NOTHING</b> (qits-2830): {@code target-localhost}
     * asks the store and declares, and the runner's pull — a host pull of the private registry —
     * and its start are {@code target-runner}'s, after {@code host-join}.
     */
    @Test
    void theDeclarationPullsNothingAndTheRunnerPhasePullsAndStarts() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            ProcessResult edge = edgeAndCreate(line);
            if (edge != null) {
                return edge;
            }
            if (line.startsWith("docker image inspect") || line.startsWith("docker volume inspect")) {
                return ScriptedRunner.failed("absent");
            }
            return ScriptedRunner.ok();
        });
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, 200, tgListing())
                .answer(TG_MANIFEST, 200, "")
                .answer("POST " + TARGETS, 201, tgRegistration(RUNNER_ID, TOKEN));
        Boot boot = tgPhaseBoot(runner, http);
        PipelinePhases phases = new PipelinePhases(boot);
        Recorder ctx = new Recorder();

        phases.localhostTarget().action().run(ctx);

        assertThat(boot.state.targetId).isEqualTo(RUNNER_ID);
        assertThat(boot.state.targetContainer).isNull();
        assertThat(runner.lines()).noneMatch(line -> line.contains(" pull "));
        assertThat(runOf(runner)).isNull();

        phases.localhostRunner().action().run(ctx);

        assertThat(runner.lines()).anyMatch(line -> line.endsWith(" pull " + TG_IMAGE_REF));
        assertThat(runOf(runner)).isNotNull();
        assertThat(boot.state.targetContainer).isEqualTo(TG_CONTAINER);
        // A second instance knows nothing of what the first declared: it starts no runner.
        assertThatThrownBy(() -> new PipelinePhases(boot).localhostRunner().action().run(ctx))
                .isInstanceOf(PhaseSkipped.class);
    }

    /**
     * <b>THE HARD RULE, on the live estate</b>: its targets are somebody's, so nothing is started
     * — no store read, no create, no docker — and the wait skips with it.
     */
    @Test
    void aPlatformWhoseTargetsAreSomebodyElsesGetsNoTarget() throws Exception {
        ScriptedRunner runner = docker(List.of(), true, true);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing(TG_EXTERNAL));
        Boot boot = tgPhaseBoot(runner, http);
        boot.state.targetId = "left-by-an-earlier-phase";

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("somebody's");
        assertThat(beyondTheBearer(http)).containsExactly("GET " + TARGETS);
        assertThat(runner.argv).isEmpty();
        assertThat(boot.state.targetId).isNull();
        assertThat(temp.resolve(".qits-bootstrap.env")).doesNotExist();

        assertThatThrownBy(() -> new PipelinePhases(boot).localhostTargetConnected()
                .action().run(new Recorder()))
                .isInstanceOf(PhaseSkipped.class)
                .hasMessageContaining("started no runner");
        assertThat(beyondTheBearer(http)).containsExactly("GET " + TARGETS);
    }

    /** A listing that does not answer starts nothing: not knowing whose targets there are. */
    @Test
    void aListingThatDoesNotAnswerStartsNothing() throws Exception {
        ScriptedRunner runner = docker(List.of(), true, true);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 503, "down");
        Boot boot = tgPhaseBoot(runner, http);

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("did not list its targets");
        assertThat(runner.argv).isEmpty();
    }

    /** The seed's own build, under its bare name, is tagged under the public name and started. */
    @Test
    void theSeedBuiltRunnerImageIsTaggedRatherThanPulled() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean tagged =
                new java.util.concurrent.atomic.AtomicBoolean();
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            ProcessResult edge = edgeAndCreate(line);
            if (edge != null) {
                return edge;
            }
            if (line.startsWith("docker tag ")) {
                tagged.set(true);
            }
            if (line.startsWith("docker image inspect")) {
                boolean held = line.contains(TG_IMAGE_REF) ? tagged.get()
                        : line.contains("qits/qits-system-runner-go:" + TG_PIN);
                return held ? ScriptedRunner.ok("sha256:abc") : ScriptedRunner.failed("absent");
            }
            if (line.startsWith("docker volume inspect")) {
                return ScriptedRunner.failed("absent");
            }
            return ScriptedRunner.ok();
        });
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, 200, tgListing())
                .answer("POST " + TARGETS, 201, tgRegistration(RUNNER_ID, TOKEN));
        Boot boot = tgPhaseBoot(runner, http);

        startTarget(boot, new Recorder());

        assertThat(runner.lines()).contains("docker tag qits/qits-system-runner-go:" + TG_PIN + " "
                + TG_IMAGE_REF);
        assertThat(runner.lines()).noneMatch(line -> line.contains(" pull "));
        assertThat(http.calls).noneMatch(call -> call.contains("/manifests/"));
        assertThat(runOf(runner)).endsWith(TG_IMAGE_REF);
    }

    /** Our target's runner, stopped: it is started again, and nothing is minted. */
    @Test
    void ourTargetsStoppedContainerIsStartedAndNothingIsMinted() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
        ScriptedRunner runner = docker(List.of(TG_CONTAINER + " exited"), true, true);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing(TG_EXTERNAL,
                tgRow(RUNNER_ID, "localhost", true, false, "2026-10-23T10:00:00Z", null)));
        Boot boot = tgPhaseBoot(runner, http);

        startTarget(boot, new Recorder());

        assertThat(runner.lines()).contains("docker ps -a --filter label=qits.system.runner.process="
                + RUNNER_ID + " --format {{.Names}} {{.State}}", "docker start " + TG_CONTAINER);
        assertThat(runOf(runner)).isNull();
        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS);
        assertThat(boot.state.targetContainer).isEqualTo(TG_CONTAINER);
    }

    /** Our target's runner, running under a successor's name: left exactly as it is. */
    @Test
    void ourTargetsRunningContainerIsLeftAlone() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
        String successor = "qits-system-runner-7c1d2f0e-2026.1101.90000";
        ScriptedRunner runner = docker(List.of(successor + " running", TG_CONTAINER + " exited"),
                true, true);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing(
                tgRow(RUNNER_ID, "localhost", true, true, "2026-10-23T10:00:00Z", null)));
        Boot boot = tgPhaseBoot(runner, http);

        startTarget(boot, new Recorder());

        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker start")
                || line.startsWith("docker create"));
        assertThat(boot.state.targetContainer).isEqualTo(successor);
    }

    /**
     * Ours, registered, its container gone and its volume kept: started WITHOUT a token, on the
     * client the volume holds — which is not cleared, being the only credential it has.
     */
    @Test
    void ourRegisteredTargetIsRestartedOnItsVolumeWithNoToken() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
        ScriptedRunner runner = docker(List.of(), true, true);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing(
                tgRow(RUNNER_ID, "localhost", true, false, "2026-10-23T10:00:00Z", null)));
        Boot boot = tgPhaseBoot(runner, http);

        startTarget(boot, new Recorder());

        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS);
        assertThat(runOf(runner)).isNotNull()
                .doesNotContain("QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN")
                .contains("QITS_SYSTEM_RUNNER_ID=" + RUNNER_ID)
                .endsWith(TG_IMAGE_REF);
        assertThat(runner.lines()).noneMatch(line -> line.contains("client.json"));
    }

    /** A rotation answered 409 registered meanwhile: the registered arm, not a failure. */
    @Test
    void aTargetThatRegisteredMeanwhileIsStartedWithNoToken() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
        ScriptedRunner runner = docker(List.of(), true, true);
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, 200, tgListing(
                        tgRow(RUNNER_ID, "localhost", false, false, null, null)))
                .answer("POST " + TARGETS + "/" + RUNNER_ID + "/registration-token", 409, "{}");
        Boot boot = tgPhaseBoot(runner, http);

        startTarget(boot, new Recorder());

        assertThat(runOf(runner)).isNotNull()
                .doesNotContain("QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN");
    }

    /** With the machine gate off a runner registers and can never connect: said, not waited out. */
    @Test
    void withTheMachineGateOffTheTargetPhaseStopsTheBoot() throws Exception {
        ScriptedRunner runner = docker(List.of(), true, false);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing());
        Boot boot = runnerPhaseBoot(runner, http, Map.of("QITS_MACHINE_AUTH", "0"));

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QITS_MACHINE_AUTH=0");
        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS);
        assertThat(runner.argv).isEmpty();
    }

    /**
     * A refused create stops the boot in qits-system's own words, and a create that answered no
     * token stops it without printing the answer.
     */
    @Test
    void aRefusedOrTokenlessCreateStopsTheBoot() throws Exception {
        ScriptedRunner runner = docker(List.of(), true, false);
        CannedHttp refused = new CannedHttp().answer("GET " + TARGETS, 200, tgListing())
                .answer("POST " + TARGETS, 503, "This qits-system commissions no credentials");
        Boot boot = tgPhaseBoot(runner, refused);

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("503").hasMessageContaining("commissions no credentials");
        assertThat(runOf(runner)).isNull();

        CannedHttp tokenless = new CannedHttp().answer("GET " + TARGETS, 200, tgListing())
                .answer("POST " + TARGETS, 201, "{\"target\":" + tgRow(RUNNER_ID, "localhost",
                        false, false, null, null) + ",\"installLine\":\"secret-looking-body\"}");
        Boot second = tgPhaseBoot(runner, tokenless);

        assertThatThrownBy(() -> startTarget(second, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no registration token")
                .hasMessageNotContaining("secret-looking-body");
        assertThat(runOf(runner)).isNull();
    }

    /** No image in the store, no target — and nothing declared for a runner that cannot start. */
    @Test
    void aTargetRunnerImageTheStoreDoesNotHoldStopsThePhaseNamingIt() throws Exception {
        ScriptedRunner runner = docker(List.of(), false, false);
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, 200, tgListing())
                .answer(TG_MANIFEST, 404, "");
        Boot boot = tgPhaseBoot(runner, http);

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits/qits-system-runner-go:" + TG_PIN)
                .hasMessageContaining("rerun without QITS_SKIP_BUILD");
        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS);
        assertThat(runOf(runner)).isNull();
    }

    /**
     * Ours by the recorded id, registered, with no container and a gone volume: the CI runner's arm,
     * naming qits-system's target and its door.
     */
    @Test
    void ourRegisteredTargetWithNoVolumeStopsTheBootNamingTheTarget() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
        ScriptedRunner runner = docker(List.of(), true, false);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing(
                tgRow(RUNNER_ID, "localhost", true, false, "2026-10-23T10:00:00Z", null)));
        Boot boot = tgPhaseBoot(runner, http);

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("target localhost (" + RUNNER_ID)
                .hasMessageContaining("qits-system-runner-state-7c1d2f0e")
                .hasMessageContaining("DELETE /system/api/targets/" + RUNNER_ID);
        assertThat(runOf(runner)).isNull();
    }

    /** Ours, unregistered, no container: a fresh token from the rotation's own field. */
    @Test
    void ourUnregisteredTargetIsGivenAFreshTokenAndStarted() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
        ScriptedRunner runner = docker(List.of(), true, true);
        String rotate = "POST " + TARGETS + "/" + RUNNER_ID + "/registration-token";
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, 200, tgListing(
                        tgRow(RUNNER_ID, "localhost", false, false, null, null)))
                .answer(rotate, 200, tgRegistration(RUNNER_ID, "qits_tok_rotated789"));
        Boot boot = tgPhaseBoot(runner, http);

        startTarget(boot, new Recorder());

        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS, OFFER, rotate);
        assertThat(http.headers.get(rotate))
                .containsEntry("Authorization", "Bearer bootstrap-bearer");
        Cmd run = runner.cmds.stream().filter(cmd -> cmd.command().equals(runOf(runner)))
                .findFirst().orElseThrow();
        assertThat(run.environment())
                .containsEntry("QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN", "qits_tok_rotated789");
        assertThat(runner.lines()).noneMatch(line -> line.contains("qits_tok_rotated789"));
    }

    /**
     * <b>Declared, and no install line yet</b> (qits-4784): qits-system answers 503 when it cannot
     * reach qits-onboarding for the line's token, and the target is declared all the same. It is
     * recorded as ours, and the runner phase asks for a token again. A 503 without a target stays a
     * failure.
     */
    @Test
    void aTargetDeclaredWithoutAnInstallLineIsRecordedAndGivenItsTokenLater() throws Exception {
        ScriptedRunner runner = docker(List.of(), true, true);
        String rotate = "POST " + TARGETS + "/" + RUNNER_ID + "/registration-token";
        int[] listings = {0};
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, () -> new Http.Response(200, ++listings[0] == 1
                        ? tgListing()
                        : tgListing(tgRow(RUNNER_ID, HOST_NAME, false, false, null, null))))
                .answer("POST " + TARGETS, 503, "{\"code\":\"ONBOARDING_UNAVAILABLE\","
                        + "\"message\":\"declared, and qits-onboarding did not answer\"}")
                .answer(rotate, 200, tgRegistration(RUNNER_ID, "qits_tok_rotated789"));

        startTarget(tgPhaseBoot(runner, http), new Recorder());

        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS, "POST " + TARGETS,
                "GET " + TARGETS, OFFER, rotate);
        assertThat(Files.readString(temp.resolve(".qits-bootstrap.env")))
                .contains("LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n");
        assertThat(runOf(runner)).isNotNull();

        Files.delete(temp.resolve(".qits-bootstrap.env"));
        CannedHttp none = new CannedHttp().answer("GET " + TARGETS, 200, tgListing())
                .answer("POST " + TARGETS, 503, "{\"code\":\"IDP_UNAVAILABLE\"}");
        assertThatThrownBy(() -> startTarget(tgPhaseBoot(docker(List.of(), true, true), none),
                new Recorder())).hasMessageContaining("declaring target platform-host answered");
    }

    /**
     * <b>No qits-dns, no runner — and nothing declared for one</b> (qits-2811): the lookup is
     * awaited, bounded, before the target is declared, and its miss is the phase's failure. Never
     * a bridge-only runner that could not reach qits-system.
     */
    @Test
    void withoutAResolverEdgeTheTargetPhaseFailsNamingTheMissAndDeclaresNothing() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker image inspect")) {
                return ScriptedRunner.ok("sha256:abc");
            }
            ProcessResult edge = line.startsWith("docker service") ? null : edgeAndCreate(line);
            return edge != null ? edge : ScriptedRunner.ok();
        });
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing())
                .answer("POST " + TARGETS, 201, tgRegistration(RUNNER_ID, TOKEN));
        Boot boot = runnerPhaseBoot(runner, http, Map.of("QITS_EDGE_READY_TIMEOUT", "PT0.2S",
                "QITS_POLL_INTERVAL", "PT0.001S"));

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no resolver is deployed yet")
                .hasMessageContaining("qits-dns")
                .hasMessageContaining("This host's target runner and its leases need qits-dns");
        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS);
        assertThat(runOf(runner)).isNull();
        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker run -d")
                || line.startsWith("docker start") || line.startsWith("docker network connect"));
        assertThat(temp.resolve(".qits-bootstrap.env")).doesNotExist();
    }

    /**
     * A runner a dead run CREATED and never started may never have been joined to qits-private: it
     * is removed, never started as it is, and the runner is created, joined and started afresh.
     */
    @Test
    void aRunnerCreatedAndNeverStartedIsRemovedAndStartedAfresh() throws Exception {
        Files.writeString(temp.resolve(".qits-bootstrap.env"),
                "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
        ScriptedRunner runner = docker(List.of(TG_CONTAINER + " created"), true, true);
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing(
                tgRow(RUNNER_ID, "localhost", true, false, "2026-10-23T10:00:00Z", null)));
        Boot boot = tgPhaseBoot(runner, http);

        startTarget(boot, new Recorder());

        List<String> lines = runner.lines();
        int removed = lines.indexOf(lines.stream().filter(line -> line.startsWith("docker rm ")
                && line.endsWith(" " + TG_CONTAINER)).findFirst().orElseThrow());
        assertThat(lines.subList(removed, lines.size())).containsSubsequence(
                String.join(" ", runOf(runner)),
                "docker network connect qits-private " + CREATED_ID,
                "docker start " + CREATED_ID);
        assertThat(lines).doesNotContain("docker start " + TG_CONTAINER);
        assertThat(boot.state.targetContainer).isEqualTo(TG_CONTAINER);
    }

    /**
     * A join that fails starts nothing: the created container is removed, so its restart policy
     * never brings an unjoined runner up behind the boot's back.
     */
    @Test
    void aRunnerThatCannotJoinQitsPrivateIsRemovedUnstarted() throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker network connect")) {
                return ScriptedRunner.failed("Error response from daemon: network qits-private"
                        + " not found");
            }
            ProcessResult edge = edgeAndCreate(line);
            if (edge != null) {
                return edge;
            }
            if (line.startsWith("docker image inspect")) {
                return ScriptedRunner.ok("sha256:abc");
            }
            return line.startsWith("docker volume inspect") ? ScriptedRunner.failed("absent")
                    : ScriptedRunner.ok();
        });
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing())
                .answer("POST " + TARGETS, 201, tgRegistration(RUNNER_ID, TOKEN));
        Boot boot = tgPhaseBoot(runner, http);

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("joining the target container to qits-private failed");
        assertThat(runner.lines()).anyMatch(line -> line.startsWith("docker rm ")
                && line.endsWith(" " + CREATED_ID));
        assertThat(runner.lines()).noneMatch(line -> line.startsWith("docker start"));
        assertThat(runner.lines()).noneMatch(line -> line.contains(TOKEN));
    }

    /**
     * Connected, quarantined, greenlit with the bootstrap's own bearer — no forwarded identity
     * pair (qits-1333) — then proven in service.
     */
    @Test
    void aConnectedQuarantinedTargetIsGreenlit() throws Exception {
        List<String> listings = new ArrayList<>(List.of(
                tgListing(tgRow(RUNNER_ID, "localhost", true, true, "2026-10-23T10:00:00Z",
                        QUARANTINED)),
                tgListing(tgRow(RUNNER_ID, "localhost", true, true, "2026-10-23T10:00:00Z",
                        "\"quarantined\":false"))));
        String greenlight = "POST " + TARGETS + "/" + RUNNER_ID + "/greenlight";
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, () -> new Http.Response(200, listings.size() > 1
                        ? listings.removeFirst() : listings.getFirst()))
                .answer(greenlight, 200, "{}");
        Boot boot = tgPhaseBoot(docker(List.of(), true, true), http);
        boot.state.targetId = RUNNER_ID;

        new PipelinePhases(boot).localhostTargetConnected().action()
                .run(new Recorder());

        assertThat(beyondTheBearer(http)).containsExactly("GET " + TARGETS, greenlight,
                "GET " + TARGETS);
        assertThat(http.headers.get(greenlight))
                .containsEntry("Authorization", "Bearer bootstrap-bearer")
                .doesNotContainKey("X-Qits-User")
                .doesNotContainKey("X-Qits-Roles");
    }

    /** <b>A slow start is waited out like its neighbours'</b> (qits-4849): not QITS_HEALTH_TIMEOUT. */
    @Test
    void aTargetHasTheEdgesTimeToConnect() throws Exception {
        int[] reads = {0};
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, () -> new Http.Response(200,
                tgListing(tgRow(RUNNER_ID, "localhost", true, ++reads[0] > 3, "2026-10-23T10:00:00Z",
                        "\"quarantined\":false"))));
        Boot boot = runnerPhaseBoot(docker(List.of(), true, true), http, Map.of("QITS_HEALTH_TIMEOUT",
                "PT0S", "QITS_POLL_INTERVAL", "PT0.001S", "QITS_EDGE_READY_TIMEOUT", "PT5S"));
        boot.state.targetId = RUNNER_ID;

        new PipelinePhases(boot).localhostTargetConnected().action().run(new Recorder());

        assertThat(reads[0]).isEqualTo(4);
    }

    /** A target already in service is not greenlit again: its health is qits-system's to keep. */
    @Test
    void aTargetAlreadyInServiceIsNotGreenlitAgain() throws Exception {
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing(tgRow(RUNNER_ID,
                "localhost", true, true, "2026-10-23T10:00:00Z", "\"quarantined\":false")));
        Boot boot = tgPhaseBoot(docker(List.of(), true, true), http);
        boot.state.targetId = RUNNER_ID;

        new PipelinePhases(boot).localhostTargetConnected().action()
                .run(new Recorder());

        assertThat(beyondTheBearer(http)).containsExactly("GET " + TARGETS);
    }

    /** Still quarantined after the greenlight: the boot stops, naming the target's own reason. */
    @Test
    void aTargetStillQuarantinedAfterTheGreenlightStopsTheBoot() throws Exception {
        String greenlight = "POST " + TARGETS + "/" + RUNNER_ID + "/greenlight";
        CannedHttp http = new CannedHttp()
                .answer("GET " + TARGETS, 200, tgListing(tgRow(RUNNER_ID, "localhost", true, true,
                        "2026-10-23T10:00:00Z", QUARANTINED)))
                .answer(greenlight, 200, "{}");
        Boot boot = tgPhaseBoot(docker(List.of(), true, true), http);
        boot.state.targetId = RUNNER_ID;

        assertThatThrownBy(() -> new PipelinePhases(boot).localhostTargetConnected().action()
                .run(new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("still quarantined")
                .hasMessageContaining("awaiting its first health check");
    }

    /**
     * <b>A rerun keeps what a person set</b> (qits-4827): only a target that never registered and
     * offers nothing is offered memory. Zero is a setting too, and a registered target without any
     * is a person's decision, which target-mirrors names.
     */
    @Test
    void aRerunOffersReleaseMemoryOnlyWhereNobodyDecided() throws Exception {
        Map<String, Boolean> offered = Map.of(
                tgRow(RUNNER_ID, "localhost", false, false, null, "\"releaseMemory\":null"), true,
                tgRow(RUNNER_ID, "localhost", false, false, null,
                        "\"releaseMemory\":{\"total\":0}"), false,
                tgRow(RUNNER_ID, "localhost", false, false, null,
                        "\"releaseMemory\":{\"total\":13000}"), false,
                tgRow(RUNNER_ID, "localhost", true, true, "2026-10-23T10:00:00Z",
                        "\"releaseMemory\":null"), false);
        for (Map.Entry<String, Boolean> row : offered.entrySet()) {
            Files.writeString(temp.resolve(".qits-bootstrap.env"),
                    "LOCALHOST_TARGET_ID=" + RUNNER_ID + "\n", StandardCharsets.UTF_8);
            CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200,
                    tgListing(row.getKey()));

            new PipelinePhases(tgPhaseBoot(docker(List.of(), true, true), http)).localhostTarget()
                    .action().run(new Recorder());

            assertThat(http.calls.contains(OFFER)).as(row.getKey()).isEqualTo(row.getValue());
        }
    }

    /** qits-system's refusal stops the boot here, not at the train's first release. */
    @Test
    void aRefusedReleaseMemoryStopsTheBoot() throws Exception {
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing())
                .answer("POST " + TARGETS, 201, tgRegistration(RUNNER_ID, TOKEN));
        ScriptedRunner runner = docker(List.of(), true, true);
        Boot boot = tgPhaseBoot(runner, http);
        http.answer(OFFER, 403, "{\"message\":\"insufficient roles\"}");

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .hasMessageContaining("offering 10240 MB of release memory on target platform-host")
                .hasMessageContaining("insufficient roles");
        assertThat(runOf(runner)).isNull();
    }

    /** A machine too small for the train is refused before anything is declared on it. */
    @Test
    void aMachineTooSmallForTheTrainDeclaresNoTarget() throws Exception {
        CannedHttp http = new CannedHttp().answer("GET " + TARGETS, 200, tgListing());
        Boot boot = tgPhaseBoot(docker(List.of(), true, true), http);
        boot.hostMemory = () -> 8L << 30;

        assertThatThrownBy(() -> startTarget(boot, new Recorder()))
                .hasMessageContaining("this machine is too small for a bootstrap: host 8.0 GiB");
        assertThat(tgCalls(http)).containsExactly("GET " + TARGETS);
    }

    private static final String OFFERING = tgRow(RUNNER_ID, "localhost", true, true,
            "2026-10-23T10:00:00Z", "\"releaseMemory\":{\"total\":10240}");

    private static String mirrorHealth(String requestId, String routing, boolean artifacts,
                                       String detail) {
        return "{\"requestId\":\"" + requestId + "\",\"checks\":[{\"name\":\"docker\"},"
                + "{\"name\":\"nodeMirror\",\"ok\":true,\"detail\":\"" + detail + "\",\"data\":"
                + "{\"routing\":\"" + routing + "\",\"artifacts\":{\"routed\":" + artifacts
                + "}}}]}";
    }

    /** The target's doors with a runner whose health answers are {@code health}, the last for good. */
    private static CannedHttp mirrorHttp(String listing, String... health) {
        List<String> answers = new ArrayList<>(List.of(health));
        return new CannedHttp().answer("GET " + TARGETS, 200, listing)
                .answer("POST " + TARGETS + "/" + RUNNER_ID + "/healthcheck", 202,
                        "{\"requestId\":\"mine\"}")
                .answer("GET " + TARGETS + "/" + RUNNER_ID + "/health", () -> new Http.Response(200,
                        answers.size() > 1 ? answers.removeFirst() : answers.getFirst()));
    }

    private void awaitMirrors(CannedHttp http, Recorder ctx) throws Exception {
        Boot boot = runnerPhaseBoot(docker(List.of(), true, true), http, Map.of(
                "QITS_POLL_INTERVAL", "PT0.001S", "QITS_EDGE_READY_TIMEOUT", "PT0.2S"));
        boot.state.targetId = RUNNER_ID;
        boot.state.targetName = "localhost";
        new PipelinePhases(boot).localhostTargetMirrors().action().run(ctx);
    }

    /** The train starts once git AND artifacts are routed, by a check this phase asked for. */
    @Test
    void theTrainWaitsForTheNodesMirrors() throws Exception {
        CannedHttp http = mirrorHttp(tgListing(OFFERING),
                mirrorHealth("before-the-restart", "mirror", true, "old"),
                mirrorHealth("mine", "githost", false, "starting"),
                mirrorHealth("mine", "mirror", false, "git only"),
                mirrorHealth("mine", "mirror", true, "both"));

        awaitMirrors(http, new Recorder());

        assertThat(http.calls.stream().filter(call -> call.endsWith("/health"))).hasSize(4);
    }

    /** A mirror that never serves ends the wait, saying what the runner said is missing. */
    @Test
    void aMirrorThatNeverServesIsNamed() {
        assertThatThrownBy(() -> awaitMirrors(mirrorHttp(tgListing(OFFERING), mirrorHealth("mine",
                "unwritten", false, "node mirror on, qits-system-runner-mirror-7c1d2f0e absent")),
                new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gave up waiting for the node mirror of target localhost")
                .hasMessageContaining("qits-system-runner-mirror-7c1d2f0e absent")
                .hasMessageContaining("No release step starts on this host");
    }

    /** Without release memory anywhere the train would wait for ever; with it elsewhere it runs. */
    @Test
    void aTargetWithoutReleaseMemoryStopsTheBootUnlessAnotherOffersSome() {
        String none = tgRow(RUNNER_ID, "localhost", true, true, null, "\"releaseMemory\":null");
        assertThatThrownBy(() -> awaitMirrors(mirrorHttp(tgListing(none), "{}"), new Recorder()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits targets update --target localhost "
                        + "--release-memory 10240");
        assertThatThrownBy(() -> awaitMirrors(mirrorHttp(tgListing(none, tgRow(OTHER_ID, "node-2",
                true, true, null, "\"releaseMemory\":{\"total\":13000}")), "{}"), new Recorder()))
                .isInstanceOf(PhaseSkipped.class);
    }

    /** One poll: only OUR target, and only once connected. */
    @Test
    void theTargetConnectionPollWaitsForOurConnectedTarget() {
        assertThat(PipelinePhases.targetConnection(new Http.Response(200, tgListing()),
                RUNNER_ID).observed()).isEqualTo("qits-system lists no target " + RUNNER_ID);
        assertThat(PipelinePhases.targetConnection(new Http.Response(200, tgListing(
                tgRow(OTHER_ID, "localhost", true, true, null, null))), RUNNER_ID).observed())
                .isEqualTo("qits-system lists no target " + RUNNER_ID);
        assertThat(PipelinePhases.targetConnection(new Http.Response(200, tgListing(
                tgRow(RUNNER_ID, "localhost", true, false, null, null))), RUNNER_ID).observed())
                .isEqualTo("registered, not connected");
        assertThat(PipelinePhases.targetConnection(new Http.Response(200, tgListing(
                tgRow(RUNNER_ID, "localhost", true, true, null, null))), RUNNER_ID).value())
                .isNotNull();
    }

    // --- the workspace-side images and the deferred list (qits-889) -------------------------------

    /** The workspace-side images are pushed after the step and runner images, in the order given. */
    @Test
    void theWorkspaceImagesArePushedAfterTheStepAndRunnerImages() {
        List<PipelinePhases.StoreImage> images = PipelinePhases.storeImages(TG_PIN, List.of(
                new PipelinePhases.StoreImage("qits/workspace-base", "1"),
                new PipelinePhases.StoreImage("qits/workspace", "10")));

        assertThat(images.stream().map(image -> image.repository() + ":" + image.tag()))
                .endsWith("qits/qits-system-runner-go:" + TG_PIN, "qits/workspace-base:1", "qits/workspace:10");
        // The step images, then release-tools (qits-4061), then the runner.
        assertThat(PipelinePhases.storeImages(TG_PIN)).hasSize(SeedPhases.STEP_IMAGES.size() + 2);
    }

    /**
     * The summary states what phase 1 did not build, every entry with its reason — what the
     * train deployed under its own heading, what this boot never releases under another.
     */
    @Test
    void theSummaryNamesWhatPhaseOneDeferred() {
        List<String> lines = PipelinePhases.deferredLines();

        assertThat(lines.getFirst()).startsWith("deferred:").contains("the train");
        // The train cannot release what the boot only reads (qits-4841).
        assertThat(lines.indexOf("not built: this boot built and deployed none of these:"))
                .isPositive().isLessThan(lines.indexOf("             qits-landing-app — "
                        + PlatformModel.NOT_BUILT.get("landing-app")));
        assertThat(lines).hasSize(
                PlatformModel.DEFERRED_TO_PHASE_4.size() + PlatformModel.NOT_BUILT.size() + 2);
        assertThat(lines).anyMatch(line -> line.startsWith("not built:"));
        assertThat(lines).anyMatch(line -> line.contains("qits-stt-goservice — speech-to-text"))
                .anyMatch(line -> line.contains("qits-landing-app — "))
                .anyMatch(line -> line.contains("qits-orchestrator-goservice — "))
                .anyMatch(line -> line.contains("qits-workspace-editor-oci — "));
        // The retired runner and client left the wrapper, so the boot clones them no more and the
        // summary has nothing to say about them.
        assertThat(lines).noneMatch(line -> line.contains("qits-workspaces-runner-daemon")
                || line.contains("qits-workspaces-frontend"));
    }
}

package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.api.Json;
import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>{@code certificate-ready}: nothing is deployed before the Let's Encrypt certificate is held</b>
 * (qits-4836). The log lines are what qits-certificates-goservice prints, behind docker's prefix.
 */
class CertificateReadyTest {

    private static final String STATUS = "GET http://prod-qits-certificates-goservice:8080"
            + "/certificates/api/public-certificate/status";
    private static final String SERVICE = "qits_prod-qits-certificates-goservice";
    private static final String TASK = SERVICE + ".1.x1@node    | ";
    private static final String TEMPORARY = status("\"qits-dev.eu\",\"*.qits-dev.eu\",\"*.qits.qits-dev.eu\"",
            true, false, "2099-01-01T00:00:00Z");
    private static final String HELD = status("\"qits-dev.eu\",\"*.qits-dev.eu\",\"*.qits.qits-dev.eu\"",
            false, false, "2099-01-01T00:00:00Z");
    private static final String RATE_LIMITED = "acme: authorize order: 429 "
            + "urn:ietf:params:acme:error:rateLimited: too many certificates (5) already issued for "
            + "this exact set of identifiers, retry after 2026-12-24 09:00:00 UTC";

    @TempDir
    Path temp;

    /** What the service's log holds; a test adds to it when the phase restarts the service. */
    private final List<String> log = new ArrayList<>();
    private int restarts;

    private static String status(String names, boolean temporary, boolean staging, String until) {
        return "{\"serial\":\"ab12\",\"names\":[" + names + "],\"notBefore\":\"2026-01-01T00:00:00Z\","
                + "\"notAfter\":\"" + until + "\",\"staging\":" + staging + ",\"mode\":\"writer\","
                + "\"holders\":[],\"temporary\":" + temporary + ",\"ownSets\":[]}";
    }

    private static String ordering(Instant at) {
        return TASK + "time=" + at + " level=INFO msg=\"ordering public certificate via ACME\" "
                + "mode=production reason=\"no trusted certificate\" names=3";
    }

    private static String failed(Instant at, String error) {
        return TASK + "time=" + at + " level=ERROR msg=\"public certificate ACME order failed\" "
                + "mode=production reason=\"no trusted certificate\" err=\""
                + error.replace("\"", "\\\"") + "\"";
    }

    private ScriptedRunner run(Supplier<String> status, Runnable onRestart, Map<String, String> more)
            throws Exception {
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker service ls")) {
                return ScriptedRunner.ok(SERVICE);
            }
            if (line.startsWith("docker service logs") && line.endsWith(" " + SERVICE)) {
                return ScriptedRunner.ok(log.toArray(String[]::new));
            }
            if (line.equals("docker service update --detach --force " + SERVICE)) {
                restarts++;
                onRestart.run();
            }
            return ScriptedRunner.ok();
        });
        CannedHttp http = PipelinePhasesTest.commissioning(new CannedHttp())
                .answer(STATUS, () -> new Http.Response(200, status.get()));
        Map<String, String> env = new HashMap<>(Map.of("QITS_DOMAIN", "qits-dev.eu",
                "QITS_PUBLIC_IP", "203.0.113.7", "QITS_ACME_MODE", "production",
                "QITS_SRC", temp.resolve("src").toString(), "QITS_POLL_INTERVAL", "PT0.001S",
                "QITS_EDGE_READY_TIMEOUT", "PT0.3S"));
        env.putAll(more);
        Boot boot = new Boot(TestConfig.from(env), new RunLog(temp.resolve("run.log")), runner, http);
        boot.state.bootstrapClientId = "prod-qits-bootstrap";
        boot.state.bootstrapSecret = "boot";
        new PipelinePhases(boot).certificateReady().action().run(new Recorder());
        assertThat(http.headers.get(STATUS)).containsEntry("Authorization", "Bearer publish-token");
        return runner;
    }

    /** From an earlier run's volume: one question, and nothing asked of docker. */
    @Test
    void aCertificateHeldFromBeforePassesAtOnce() throws Exception {
        assertThat(run(() -> HELD, () -> { }, Map.of()).argv).isEmpty();
    }

    /** The temporary certificate is waited through while the service's own order runs. */
    @Test
    void aRunningOrderIsWaitedForAndNeverRestarted() throws Exception {
        log.add(ordering(Instant.now()));
        int[] polls = {0};
        run(() -> ++polls[0] < 5 ? TEMPORARY : HELD, () -> { }, Map.of());
        assertThat(polls[0]).isEqualTo(5);

        assertThatThrownBy(() -> run(() -> TEMPORARY, () -> { }, Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("last seen: no Let's Encrypt certificate is held yet; "
                        + "ordering public certificate via ACME");
        assertThat(restarts).isZero();
    }

    /** An order that failed before the phase: the service would order again in 12 h, so it restarts. */
    @Test
    void aFailedOrderGetsANewOneByARestart() throws Exception {
        log.add(ordering(Instant.now().minusSeconds(900)));
        log.add(failed(Instant.now().minusSeconds(300), RATE_LIMITED));
        int[] after = {0};
        // The old failure is still in the log while the new order runs, and counts no more.
        run(() -> restarts == 0 || ++after[0] < 5 ? TEMPORARY : HELD, () -> { }, Map.of());
        assertThat(restarts).isEqualTo(1);
    }

    /** Two new orders and no third, whatever the time left: then the service's own words. */
    @Test
    void theOrdersOfOneRunAreBoundedAndTheServicesWordsAreShown() {
        String error = "acme: dns propagation timed out for _acme-challenge.qits-dev.eu: "
                + "context deadline exceeded (\"127.0.0.1:53\" refused)";
        log.add(failed(Instant.now().minusSeconds(300), error));
        assertThatThrownBy(() -> run(() -> TEMPORARY,
                () -> log.add(failed(Instant.now().plusMillis(5), error)),
                Map.of("QITS_EDGE_READY_TIMEOUT", "PT20S")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(error).hasMessageContaining("nameservers");
        assertThat(restarts).isEqualTo(2);
    }

    /** A rate limit and a refused token fail at once: another order meets the same answer. */
    @Test
    void aFailureAnotherOrderCannotMendFailsAtOnce() {
        for (Map.Entry<String, String> refused : Map.of(RATE_LIMITED, "rerun after that, not before",
                "acme: present dns-01 for _acme-challenge.qits-dev.eu: hetzner dns: GET "
                        + "zones/qits-dev.eu answered HTTP 401: unauthorized",
                "QITS_DNS_HETZNER_TOKEN").entrySet()) {
            log.clear();
            assertThatThrownBy(() -> run(() -> {
                if (log.isEmpty()) {
                    log.add(failed(Instant.now().plusMillis(5), refused.getKey()));
                }
                return TEMPORARY;
            }, () -> { }, Map.of("QITS_EDGE_READY_TIMEOUT", "PT20S")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(refused.getKey()).hasMessageContaining(refused.getValue());
        }
        assertThat(restarts).isZero();
    }

    /** An order with no end after its lease was killed with its task: only a restart orders again. */
    @Test
    void anOrderOlderThanItsLeaseIsOver() throws Exception {
        log.add(ordering(Instant.now().minusSeconds(3600)));
        run(() -> restarts == 0 ? TEMPORARY : HELD, () -> { }, Map.of());
        assertThat(restarts).isEqualTo(1);
    }

    /** Staging and off give a certificate nothing here trusts: refused before a call. */
    @Test
    void aModeWithoutATrustedCertificateIsRefused() {
        for (String mode : List.of("staging", "off")) {
            assertThatThrownBy(() -> run(() -> HELD, () -> { }, Map.of("QITS_ACME_MODE", mode)))
                    .hasMessageContaining("'" + mode + "'").hasMessageContaining("'production'");
        }
    }

    @Test
    void whatACertificateLacksIsNamed() {
        List<String> names = List.of("qits-dev.eu", "*.qits.qits-dev.eu");
        Instant now = Instant.parse("2026-12-23T00:00:00Z");
        String both = "\"qits-dev.eu\",\"*.qits.qits-dev.eu\"";
        assertThat(PipelinePhases.certificateLacks(Json.parse(status(both, false, false,
                "2027-01-23T00:00:00Z")), names, now)).isNull();
        assertThat(PipelinePhases.certificateLacks(Json.parse(status(both, false, false,
                "2026-12-23T12:00:00Z")), names, now)).contains("ends at 2026-12-23T12:00:00Z");
        assertThat(PipelinePhases.certificateLacks(Json.parse(status("\"qits-dev.eu\"", false, false,
                "2027-01-23T00:00:00Z")), names, now)).endsWith("does not name *.qits.qits-dev.eu");
        assertThat(PipelinePhases.certificateLacks(Json.parse(status(both, false, true,
                "2027-01-23T00:00:00Z")), names, now)).contains("staging");
        // What the service answers before it holds any.
        assertThat(PipelinePhases.certificateLacks(Json.parse("{\"serial\":null,\"names\":null,"
                + "\"notAfter\":null,\"staging\":null,\"temporary\":null}"), names, now))
                .contains("no Let's Encrypt certificate");
    }
}

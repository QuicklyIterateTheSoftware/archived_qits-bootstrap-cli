package eu.wohlben.qits.cli.bootstrap.phases;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The commands run on the host and cannot be run here, so what is tested is what they SAY —
 * {@code PipelinePhasesTest} runs the phase over them against a scripted docker.
 */
class HostJoinTest {

    private static final String ID = "7c1d2f0e-5a8b-4c3d-9e1f-0a2b3c4d5e6f";

    /** The helper takes the short host name the same way: to the first dot, lower case. */
    @Test
    void theNameIsTheHostsShortName() {
        assertThat(HostJoin.shortName("Platform-Host.example.org")).isEqualTo("platform-host");
        assertThat(HostJoin.shortName(" lab \n")).isEqualTo("lab");
        assertThat(HostJoin.shortName(null)).isEmpty();
    }

    /** A target id reaches a host command line only in the shape qits-system writes one. */
    @Test
    void anIdThatIsNoTargetIdIsRefused() {
        for (String id : new String[] {null, "", "a b", "x;rm -rf /", "$(id)", "a/b"}) {
            assertThatThrownBy(() -> HostJoin.joinedCheck(id))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(HostJoin.join(ID, "lab")).containsSubsequence("--target", ID, "--name", "lab");
    }

    /** The bearer is a NAME on every command line, expanded by the script or read by the helper. */
    @Test
    void noCommandCarriesTheBearerValue() {
        for (List<String> command : List.of(HostJoin.fetchHelper(), HostJoin.join(ID, "lab"))) {
            assertThat(command).contains("-e", HostJoin.TOKEN_ENV)
                    .noneMatch(argument -> argument.startsWith(HostJoin.TOKEN_ENV + "="));
        }
        for (List<String> command : List.of(HostJoin.joinedCheck(ID), HostJoin.recordTarget(ID),
                HostJoin.reachCheck(), HostJoin.registryProbe("registry.qits.example.org"),
                HostJoin.forwardCreate("dev"))) {
            assertThat(command).doesNotContain(HostJoin.TOKEN_ENV);
        }
    }

    /**
     * <b>Neither the wait nor the proof dials the private edge</b> (qits-3261, qits-3284): the wait
     * connects to the tunnel's resolver on 53, which the gateway forwards to qits-dns, and the
     * probe lets that resolver answer the registry's name instead of pinning it to 100.96.0.1:443.
     */
    @Test
    void theWaitAndTheProofGoThroughTheTunnelsResolverOnly() {
        String reach = String.join(" ", HostJoin.reachCheck());
        assertThat(reach).contains("nc -z -w 3 100.96.0.1 53").doesNotContain(" 443");
        assertThat(HostJoin.registryProbe("registry.qits.example.org"))
                .containsSubsequence("--dns", "100.96.0.1", "curlimages/curl")
                .contains("https://registry.qits.example.org/v2/")
                .doesNotContain("--resolve", "--network");
    }

    /** The forward is temporary, so the sweep finds it, and binds the host's loopback only. */
    @Test
    void theForwardIsTemporaryAndLoopbackOnly() {
        assertThat(String.join(" ", HostJoin.forwardCreate("dev"))).isEqualTo("docker create "
                + "--name qits-bootstrap-host-join --label qits.bootstrap.temporary=true "
                + "--network qits-private -p 127.0.0.1:18090:8080 alpine/socat "
                + "TCP-LISTEN:8080,fork,reuseaddr TCP:dev-qits-network-access-goservice:8080");
    }

    /**
     * Each script is run once, on a host, after the platform is up. {@code sh -n} is the cheapest
     * thing that reads it the way that host will.
     */
    @Test
    void everyScriptParsesAsPosixShell() throws Exception {
        for (List<String> command : List.of(HostJoin.fetchHelper(), HostJoin.joinedCheck(ID),
                HostJoin.recordTarget(ID), HostJoin.reachCheck())) {
            String script = command.get(command.indexOf("-c") + 1);
            Path file = Files.createTempFile("qits-host-join", ".sh");
            Files.writeString(file, script);
            Process sh = new ProcessBuilder("/bin/sh", "-n", file.toString())
                    .redirectErrorStream(true).start();
            String said = new String(sh.getInputStream().readAllBytes());
            assertThat(sh.waitFor()).as(script + "\n" + said).isZero();
            Files.delete(file);
        }
    }
}

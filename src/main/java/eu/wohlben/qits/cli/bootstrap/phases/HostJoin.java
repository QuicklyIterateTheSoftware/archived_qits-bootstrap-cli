package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.platform.Docker;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;

import java.util.List;
import java.util.regex.Pattern;

/**
 * <b>The platform host joining its own private network, as the docker runs that do it</b>
 * (qits-2830). It is qits-network-access-service's README "Joining by hand", automated:
 * <ol>
 *   <li>a throwaway {@code alpine/socat} on {@code qits-private} publishes
 *       {@code 127.0.0.1:<port>} on the host and forwards it to {@code <env>-qits-network-access:8080}
 *       — the host namespace cannot resolve that alias, and network-access is private, so there is
 *       no public name to dial instead;
 *   <li>the helper is fetched through it with the bootstrap's own bearer and installed at
 *       {@code /usr/local/bin/qits-node-tunnel};
 *   <li>{@code qits-node-tunnel join} runs in the host's namespaces, as root, where systemd and
 *       {@code /dev/net/tun} are the host's own;
 *   <li>the forward is removed again — {@code qits-node-tunnel up} dials only the edge endpoint the
 *       join answered, never the join URL, so a temporary URL is enough.
 * </ol>
 * <b>The bearer is an environment NAME on every command line here</b> ({@code -e NAME}, the value
 * in the docker client's own environment), the way the target runner's registration token is
 * passed: never in argv, never in a log.
 * <p>
 * Pure, so every command is provable without a daemon; {@code PipelinePhases.hostJoin} runs them.
 */
final class HostJoin {

    private HostJoin() {
    }

    /** The environment name the helper reads its bearer from (join.go's {@code tokenEnv}). */
    static final String TOKEN_ENV = "QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN";

    /** The forward's name, so a run that died with it standing removes it before starting again. */
    static final String FORWARD_CONTAINER = "qits-bootstrap-host-join";

    /** The README's image for the forward. */
    static final String FORWARD_IMAGE = "alpine/socat";

    /**
     * The host loopback port the forward publishes. Not the README's 18080, so a by-hand
     * {@code na-join} left standing does not take it from the boot.
     */
    static final int FORWARD_PORT = 18090;

    /** Where qits-network-access listens on its alias: Quarkus' default. */
    static final int SERVICE_PORT = 8080;

    /** The helper's own install path (join.go's {@code binPath}); its unit runs it from there. */
    static final String HELPER_PATH = "/usr/local/bin/qits-node-tunnel";

    /** The systemd unit the join installs and enables. */
    static final String UNIT = "qits-node-tunnel";

    /** The helper's state directory: its key, its {@code tunnel.json}. */
    static final String STATE_DIR = "/etc/qits/node-tunnel";

    /**
     * <b>Which target this host joined as, written by this program after a join succeeded.</b>
     * {@code tunnel.json} names the peer and the edge but not the target, so without this a rerun
     * could not tell this target's tunnel from somebody else's. A host joined by hand has none and
     * is joined once more: the helper keeps its key, so the door answers the same peer.
     */
    static final String TARGET_FILE = STATE_DIR + "/bootstrap-target";

    /**
     * <b>The tunnel's own address, and its resolver</b> (qits-3259, qits-3284). qits-gateway holds
     * it: port 53 goes to qits-dns's tunnel view, which answers every platform name. Ports 80 and
     * 443 there go to the private edge only while it exists (qits-3261 retires it), so nothing here
     * dials them.
     */
    static final String TUNNEL_RESOLVER = "100.96.0.1";

    /** The one-shot helper image: busybox's wget and nc, and nsenter. */
    static final String HELPER_IMAGE = "alpine:3";

    /** The registry probe's image: curl. */
    static final String PROBE_IMAGE = "curlimages/curl";

    /** A target id as qits-system writes one; anything else is refused before it reaches a script. */
    private static final Pattern TARGET_ID = Pattern.compile("[A-Za-z0-9-]+");

    static String requireTargetId(String targetId) {
        if (targetId == null || !TARGET_ID.matcher(targetId).matches()) {
            throw new IllegalStateException("qits-system's target id '" + targetId + "' is not "
                    + "one this program puts on a host command line");
        }
        return targetId;
    }

    /** {@code http://127.0.0.1:<port>/network-access}: the join URL, through the forward. */
    static String baseUrl() {
        return "http://127.0.0.1:" + FORWARD_PORT + "/network-access";
    }

    /** The helper's download door, which admits {@code qits:system}. */
    static String helperUrl() {
        return baseUrl() + "/api/nodes/qits-node-tunnel";
    }

    /**
     * {@code docker create} of the forward: temporary, on {@code qits-private}, the host's loopback
     * only. Created and then started, so its id is known before anything can fail.
     */
    static List<String> forwardCreate(String envName) {
        String alias = PlatformModel.wireAlias(PlatformModel.NETWORK_ACCESS, envName);
        return Docker.argv(SeedPhases.temporary(FORWARD_IMAGE)
                .name(FORWARD_CONTAINER)
                .network(PlatformModel.PRIVATE_NETWORK)
                .publish("127.0.0.1:" + FORWARD_PORT + ":" + SERVICE_PORT)
                .args("TCP-LISTEN:" + SERVICE_PORT + ",fork,reuseaddr",
                        "TCP:" + alias + ":" + SERVICE_PORT)
                .build());
    }

    /**
     * A one-shot in the host's namespaces, as {@link SeedPhases#onHost} is, carrying the bearer by
     * name when {@code withToken}. {@code --pid host} is what makes pid 1 the host's init.
     */
    private static HostRunSpec.Builder hostHelper(boolean withToken) {
        HostRunSpec.Builder spec = HostRunSpec.removed(HELPER_IMAGE)
                .privileged().pidHost().network("host");
        if (withToken) {
            spec.envName(TOKEN_ENV);
        }
        return spec;
    }

    /**
     * <b>Already joined as this target?</b> The unit active and {@link #TARGET_FILE} naming it.
     * The id is a positional parameter, never part of the script.
     */
    static List<String> joinedCheck(String targetId) {
        return Docker.argv(hostHelper(false)
                .args("nsenter", "-t", "1", "-m", "-n", "--", "sh", "-c",
                        "systemctl is-active --quiet " + UNIT + " && [ \"$(cat " + TARGET_FILE
                                + " 2>/dev/null)\" = \"$1\" ]",
                        "sh", requireTargetId(targetId))
                .build());
    }

    /**
     * <b>The helper, fetched and installed.</b> busybox's wget in the helper's own filesystem —
     * the host need not have a client — then written into the host's mount namespace through a
     * temporary name and renamed, so a running helper is never written over in place. The bearer
     * is expanded by the script from the environment: the command line carries its NAME.
     */
    static List<String> fetchHelper() {
        String script = "set -eu\n"
                + "wget -q -O /tmp/qits-node-tunnel --header \"Authorization: Bearer $" + TOKEN_ENV
                + "\" '" + helperUrl() + "'\n"
                + "nsenter -t 1 -m -- sh -c 'mkdir -p /usr/local/bin && cat > " + HELPER_PATH
                + ".new && chmod 0755 " + HELPER_PATH + ".new && mv -f " + HELPER_PATH + ".new "
                + HELPER_PATH + "' < /tmp/qits-node-tunnel\n";
        return Docker.argv(hostHelper(true).args("sh", "-c", script).build());
    }

    /**
     * <b>The join</b>, in the host's mount and network namespaces, as plain argv: no shell, so
     * nothing in the target id or the name is ever read as script. The helper reads the bearer
     * from {@link #TOKEN_ENV}, which {@code nsenter} hands on.
     */
    static List<String> join(String targetId, String name) {
        return Docker.argv(hostHelper(true)
                .args("nsenter", "-t", "1", "-m", "-n", "--", HELPER_PATH, "join",
                        "--url", baseUrl(), "--target", requireTargetId(targetId),
                        "--name", name)
                .build());
    }

    /** The helper's words for a join that qits-network-access answered with a 409 (join.go). */
    private static final String CONFLICT = "refused the join: 409";

    /** Whether this join came before the tunnel's holder reported itself, so it is worth repeating. */
    static boolean tooEarly(ProcessResult join) {
        return !join.ok() && join.tailText(20).contains(CONFLICT);
    }

    /** Records which target this host joined as — see {@link #TARGET_FILE}. */
    static List<String> recordTarget(String targetId) {
        return Docker.argv(hostHelper(false)
                .args("nsenter", "-t", "1", "-m", "-n", "--", "sh", "-c",
                        "mkdir -p " + STATE_DIR + " && printf '%s\\n' \"$1\" > " + TARGET_FILE,
                        "sh", requireTargetId(targetId))
                .build());
    }

    /**
     * <b>One poll of the wait</b>: the unit active (asked of the host's systemd), then a TCP connect
     * to the tunnel's resolver from the host's network namespace. The gateway accepts that connect
     * only once its own dial to qits-dns succeeded, so a pass is the tunnel and qits-dns both up.
     * Each failure says which half it was.
     */
    static List<String> reachCheck() {
        String script = "nsenter -t 1 -m -- systemctl is-active --quiet " + UNIT
                + " || { echo '" + UNIT + " is not active'; exit 1; }\n"
                + "nc -z -w 3 " + TUNNEL_RESOLVER + " 53"
                + " || { echo 'no TCP connect to " + TUNNEL_RESOLVER + ":53'; exit 1; }\n"
                + "echo 'reached " + TUNNEL_RESOLVER + ":53'\n";
        return Docker.argv(hostHelper(false).args("sh", "-c", script).build());
    }

    /**
     * <b>The purpose, proved</b>: {@code https://registry.qits.<domain>/v2/}, with the name resolved
     * by the tunnel's resolver, printing the status alone. 401 is the registry asking for the
     * credential every pull presents; {@code 000} is no answer at all.
     * <p>
     * Resolved, not pinned to an address: qits-dns answers the private edge while the registry is
     * served there and the store's own address once it is {@code ingress: direct}, so the probe
     * follows whichever holds the name (qits-3261). On docker's default bridge with
     * {@code --dns} at the tunnel, so both the lookup and the connect leave through the host's
     * routes into {@code qits0}, as the host's pulls do. The host's dockerd resolves through the
     * split DNS the join sets up.
     */
    static List<String> registryProbe(String registryHost) {
        return registryProbe(registryHost, "");
    }

    /** Where the probe's CA bundle is written inside its container: the public roots and the CA. */
    static final String PROBE_BUNDLE = "/tmp/qits-ca.pem";

    /**
     * The same, trusting the platform CA besides the public roots (qits-3273), as the host's docker
     * daemon does once {@code docker-anchor} has written it: the registry serves the temporary
     * platform-CA certificate until the Let's Encrypt one exists. The anchors travel by
     * environment, so nothing is written on the host.
     *
     * @param anchorsPem the platform CA bundle, or blank for the public roots alone
     */
    static List<String> registryProbe(String registryHost, String anchorsPem) {
        List<String> curl = List.of("curl", "-s", "-o", "/dev/null", "-w", "%{http_code}",
                "--connect-timeout", "5", "--max-time", "20");
        String url = "https://" + registryHost + "/v2/";
        if (anchorsPem == null || anchorsPem.isBlank()) {
            return Docker.argv(HostRunSpec.removed(PROBE_IMAGE).dns(TUNNEL_RESOLVER)
                    .args(java.util.stream.Stream.concat(curl.stream().skip(1),
                            java.util.stream.Stream.of(url)).toList())
                    .build());
        }
        String script = "cat /etc/ssl/certs/ca-certificates.crt > " + PROBE_BUNDLE
                + " && printf '%s\\n' \"$" + PlatformTrustEnv.NAME + "\" >> " + PROBE_BUNDLE
                + " && exec " + String.join(" ", curl.stream().map(HostJoin::quoted).toList())
                + " --cacert " + PROBE_BUNDLE + " " + quoted(url);
        return Docker.argv(HostRunSpec.removed(PROBE_IMAGE).dns(TUNNEL_RESOLVER)
                .env(PlatformTrustEnv.NAME, anchorsPem)
                .entrypoint("sh")
                .args("-c", script)
                .build());
    }

    private static String quoted(String word) {
        return "'" + word.replace("'", "'\\''") + "'";
    }

    /** The variable the probe reads the anchors from: the one {@code HttpProbe} reads too. */
    private static final class PlatformTrustEnv {
        static final String NAME = eu.wohlben.qits.cli.bootstrap.api.PlatformTrust.ANCHORS_ENV;
    }

    /**
     * The host's short name, as the helper itself would take it: up to the first dot, lower case.
     * Asked of the daemon, because this program's own hostname is its container's id.
     */
    static String shortName(String hostName) {
        String name = hostName == null ? "" : hostName.strip();
        int dot = name.indexOf('.');
        return (dot < 0 ? name : name.substring(0, dot)).toLowerCase(java.util.Locale.ROOT);
    }
}

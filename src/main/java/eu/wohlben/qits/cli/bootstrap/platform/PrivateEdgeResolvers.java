package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.engine.PhaseContext;
import eu.wohlben.qits.cli.bootstrap.engine.Waiter;
import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.ContainersIdentifiers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <b>The resolvers a container needs to reach a PRIVATE application by its public name</b>
 * (qits-2811): qits-dns's VIP on {@code qits-private} first, then the upstreams that answer
 * every other name. It is a copy of one lookup, and it is a copy on purpose: there is no
 * shared code to call. qits-system-runner-daemon's {@code PrivateEdge.lookup()} (which qits-2775
 * starts the platform host's runner successor with) and qits-deployments'
 * {@code SwarmDeploymentDriver.resolverVip()} each restate it, and none of
 * their jars is on this classpath. Walk the same order as they do, or a container started here
 * resolves through a different resolver than its successor will.
 * <p>
 * <b>Why the boot needs it at all.</b> Nearly every application the seed deploys is
 * {@code exposure: private}. qits-dns's overlay view answers {@code system.qits.<domain>} and its
 * siblings with each service's VIP on {@code qits-private} (qits-3256). The payload container's own
 * resolv.conf was fixed when it was created, before qits-dns existed, so what needs this is
 * everything the boot STARTS after qits-dns is up: this host's runner ({@code target-localhost})
 * and the helper {@code names-ready} probes
 * through, each created with {@code --dns <vip> --dns <upstream>…} and connected to
 * {@code qits-private}.
 * <p>
 * The steps, read-only:
 * <ol>
 *   <li>{@code docker network inspect --format {{.Id}} qits-private} — the overlay's id;
 *   <li>{@link #APPLICATIONS} — {@code qits-dns} alone since qits-3261 retired the edges:
 *       {@code docker service ls -q --filter label=qits.platform.deployments.app-name=<app>}. No
 *       service is a miss that names the phase that brings one; two services, a refused listing or
 *       no VIP on the overlay is a miss with its reason;
 *   <li>{@code docker service inspect --format} over {@code .Endpoint.VirtualIPs}: the one entry on
 *       the overlay's id is the VIP, its {@code /prefix} stripped;
 *   <li>the upstreams, from the resolv.conf text the caller hands in ({@link #upstreams}): the
 *       {@code # ExtServers:} line docker writes on a user-defined network, else the
 *       {@code nameserver} lines — less loopback, less the VIP, and less every address inside
 *       {@code qits-private}'s own subnet ({@code docker network inspect} over
 *       {@code .IPAM.Config}), because an address there is a former VIP that {@code ExtServers}
 *       never ages out (qits-2588). An IPv4 CIDR test; a subnet that does not parse drops nothing.
 * </ol>
 * <p>
 * <b>All or nothing, and it never throws.</b> Only the overlay, exactly one VIP and at least one
 * upstream make an answer: {@code --dns} REPLACES the resolvers rather than prepending, so a
 * VIP-only list would answer every public name with qits-dns's REFUSED. Anything else is a
 * {@link Lookup#miss} carrying the reason in words a person can act on — the caller fails its phase
 * with it; it never falls back to a container without qits-dns.
 */
public final class PrivateEdgeResolvers {

    /**
     * The resolvers, in order of preference: {@code qits-dns} alone (qits-3256, qits-3270). The
     * two edges that used to follow it are retired (qits-3261). The same list as the deployer's
     * {@code qits.deployments.swarm.private-edge.resolver-applications}.
     */
    public static final List<String> APPLICATIONS = List.of("qits-dns");

    /** qits-deployments' {@code DeploymentDriver.APP_NAME_LABEL}: every swarm service it deploys carries it. */
    public static final String APP_NAME_LABEL = "qits.platform.deployments.app-name";

    /** Where {@link #lookup()} reads the upstreams: this container's own resolv.conf. */
    public static final Path RESOLV_CONF = Path.of("/etc/resolv.conf");

    /** The comment docker writes into a container's resolv.conf naming the real upstreams. */
    static final String EXT_SERVERS = "# ExtServers:";

    /** The service inspect's template: one {@code <NetworkID> <Addr>} line per virtual IP. */
    static final String VIPS_FORMAT =
            "{{range .Endpoint.VirtualIPs}}{{.NetworkID}} {{.Addr}}{{\"\\n\"}}{{end}}";

    /** The network inspect's template for the overlay's subnets, space-separated. */
    static final String SUBNETS_FORMAT = "{{range .IPAM.Config}}{{.Subnet}} {{end}}";

    /** Each docker read is bounded: a lookup that hangs is a phase that hangs silently. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);

    /** A docker object id as {@code network inspect} and {@code service ls -q} print one. */
    private static final Pattern DOCKER_ID = Pattern.compile("[0-9a-z]{1,128}");

    /** The {@code host(x)} spelling docker uses for a server reached from the host's namespace. */
    private static final Pattern HOST_FORM = Pattern.compile("host\\((.*)\\)");

    /**
     * <b>What a container on qits-private is started with</b>: {@link #dns()} as its
     * {@code --dns} list, in order, and {@link #network} as the network it is connected to.
     *
     * @param vip       qits-dns's virtual IP on {@code qits-private}
     * @param upstreams the resolvers for every other name, never empty
     * @param network   {@code qits-private}
     */
    public record Resolvers(String vip, List<String> upstreams, String network) {

        public Resolvers {
            upstreams = List.copyOf(upstreams);
        }

        /** The VIP, then the upstreams: one {@code --dns} each, in this order. */
        public List<String> dns() {
            List<String> dns = new ArrayList<>();
            dns.add(vip);
            dns.addAll(upstreams);
            return List.copyOf(dns);
        }
    }

    /** One lookup's answer: the resolvers, or why there are none. Exactly one of the two is set. */
    public record Lookup(Resolvers resolvers, String why) {

        static Lookup found(Resolvers resolvers) {
            return new Lookup(resolvers, null);
        }

        static Lookup miss(String why) {
            return new Lookup(null, why);
        }

        public boolean found() {
            return resolvers != null;
        }

        public Optional<Resolvers> value() {
            return Optional.ofNullable(resolvers);
        }
    }

    private final Docker docker;
    private final String network;

    /** On {@link PlatformModel#PRIVATE_NETWORK}, through this run's docker facade. */
    public PrivateEdgeResolvers(Docker docker) {
        this(docker, PlatformModel.PRIVATE_NETWORK);
    }

    PrivateEdgeResolvers(Docker docker, String network) {
        this.docker = docker;
        this.network = network;
    }

    /**
     * The lookup with this container's own {@link #RESOLV_CONF} as the upstreams' source. The
     * payload container is on qits-net, a user-defined network, so docker wrote the host's real
     * upstreams into its {@code # ExtServers:} line — the right ones for a container started on
     * this host. A file that cannot be read is a miss naming it. Never throws.
     */
    public Lookup lookup() {
        String text;
        try {
            text = ownResolvConf();
        } catch (RuntimeException e) {
            return Lookup.miss(unreadable(e));
        }
        return lookup(text);
    }

    /**
     * This container's own {@link #RESOLV_CONF}, as {@link #lookup()} reads it — the source a phase
     * hands {@link #await} by default. An unreadable file throws {@link UncheckedIOException};
     * {@link #await} reports it as the poll's miss.
     */
    public static String ownResolvConf() {
        try {
            return Files.readString(RESOLV_CONF, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String unreadable(RuntimeException e) {
        return RESOLV_CONF + " could not be read (" + e.getMessage()
                + "), so there is no upstream resolver to follow qits-dns's VIP";
    }

    /** The class javadoc's steps, with the upstreams read from {@code resolvConf}. Never throws. */
    public Lookup lookup(String resolvConf) {
        try {
            return resolve(resolvConf == null ? "" : resolvConf);
        } catch (RuntimeException e) {
            return Lookup.miss("the resolver lookup failed: " + e.getMessage());
        }
    }

    /**
     * <b>Waits, bounded, until qits-dns answers the lookup</b> — it comes up at
     * {@code seed-deploy-dns}, and a phase after it may still be early. Through {@link Waiter#await}, so the wait shows what it polls
     * and the last reason it missed; a timeout throws {@link java.util.concurrent.TimeoutException}
     * naming that reason. Part of the {@code QITS_EDGE_READY_TIMEOUT} budget, by the caller's choice.
     *
     * @param resolvConf the resolv.conf text, asked per poll
     */
    public Resolvers await(PhaseContext ctx, Duration timeout, Duration interval,
                           Supplier<String> resolvConf) throws Exception {
        return await(ctx, timeout, interval, resolvConf, System::currentTimeMillis, Thread::sleep);
    }

    /** The same, with the clock and the sleep given — a test runs the wait in no time. */
    public Resolvers await(PhaseContext ctx, Duration timeout, Duration interval,
                           Supplier<String> resolvConf, Waiter.Clock clock,
                           Waiter.Sleeper sleeper) throws Exception {
        return Waiter.await(ctx, "the resolver on " + network, timeout, interval, () -> {
            String text;
            try {
                text = resolvConf.get();
            } catch (RuntimeException e) {
                return Waiter.Poll.pending(unreadable(e));
            }
            Lookup lookup = lookup(text);
            return lookup.found()
                    ? Waiter.Poll.done(lookup.resolvers(), "VIP " + lookup.resolvers().vip())
                    : Waiter.Poll.pending(lookup.why());
        }, clock, sleeper);
    }

    private Lookup resolve(String resolvConf) {
        ProcessResult inspected = read(SwarmArgv.networkInspect(Docker.BIN, network, "{{.Id}}"));
        String networkId = inspected.ok() ? lastLine(inspected) : "";
        if (!DOCKER_ID.matcher(networkId).matches()) {
            return Lookup.miss("there is no " + network + " network on this host's daemon"
                    + (inspected.ok() ? "" : " (" + brief(inspected) + ")")
                    + " — the network phase creates it, and the deployer joins every private"
                    + " service to it");
        }

        List<String> absentFrom = new ArrayList<>();
        for (String application : APPLICATIONS) {
            VipLookup found = vipOf(application, networkId);
            if (found.vip() != null) {
                List<String> upstreams = upstreams(resolvConf, found.vip(), subnets());
                if (upstreams.isEmpty()) {
                    return Lookup.miss("the resolv.conf names no upstream resolver besides the"
                            + " resolver's VIP " + found.vip() + ", loopback and " + network
                            + "'s own subnet — and a resolver list holding only the VIP would"
                            + " answer every public name REFUSED");
                }
                return Lookup.found(new Resolvers(found.vip(), upstreams, network));
            }
            if (!found.absent()) {
                return Lookup.miss(found.why());
            }
            absentFrom.add(application);
        }
        return Lookup.miss("no resolver is deployed yet: no swarm service labelled "
                + APP_NAME_LABEL + "=<application> for any of " + absentFrom
                + " — qits-dns comes up at seed-deploy-dns");
    }

    /**
     * One application's virtual IP on {@code qits-private}: {@code address}, or {@code why} there is
     * none. Exactly one of the two is set.
     */
    public record Vip(String address, String why) {
    }

    /**
     * <b>The VIP on {@code qits-private} of the one swarm service labelled
     * {@code app-name=<application>}</b> (qits-3261): the address qits-dns answers that
     * application's private name with, read the same way. Never throws.
     */
    public Vip vip(String application) {
        try {
            ProcessResult inspected = read(SwarmArgv.networkInspect(Docker.BIN, network, "{{.Id}}"));
            String networkId = inspected.ok() ? lastLine(inspected) : "";
            if (!DOCKER_ID.matcher(networkId).matches()) {
                return new Vip(null, "there is no " + network + " network on this host's daemon");
            }
            VipLookup found = vipOf(application, networkId);
            if (found.vip() != null) {
                return new Vip(found.vip(), null);
            }
            return new Vip(null, found.absent() ? "no swarm service labelled " + APP_NAME_LABEL
                    + "=" + application : found.why());
        } catch (RuntimeException e) {
            return new Vip(null, "the VIP lookup of " + application + " failed: " + e.getMessage());
        }
    }

    /** The same for a service by its own name: a seed stack service, which carries no such label. */
    public Vip serviceVip(String service) {
        try {
            ProcessResult inspected = read(SwarmArgv.networkInspect(Docker.BIN, network, "{{.Id}}"));
            VipLookup found = vipOfService(service, service,
                    inspected.ok() ? lastLine(inspected) : "");
            return new Vip(found.vip(), found.why());
        } catch (RuntimeException e) {
            return new Vip(null, "the VIP lookup of " + service + " failed: " + e.getMessage());
        }
    }

    /** One preference's VIP, or {@code absent} for no service at all — the one skippable answer. */
    private record VipLookup(String vip, boolean absent, String why) {

        static VipLookup noServiceAtAll() {
            return new VipLookup(null, true, null);
        }

        static VipLookup none(String why) {
            return new VipLookup(null, false, why);
        }
    }

    private VipLookup vipOf(String application, String networkId) {
        ProcessResult listed = read(SwarmArgv.serviceLsQuiet(Docker.BIN,
                List.of(SwarmArgv.labelFilter(APP_NAME_LABEL, application))));
        if (!listed.ok()) {
            return VipLookup.none("docker service ls for " + application + " answered "
                    + brief(listed));
        }
        List<String> services = lines(listed);
        if (services.isEmpty()) {
            return VipLookup.noServiceAtAll();
        }
        if (services.size() != 1 || !DOCKER_ID.matcher(services.getFirst()).matches()) {
            return VipLookup.none("expected exactly one swarm service labelled " + APP_NAME_LABEL
                    + "=" + application + ", found " + services.size());
        }
        return vipOfService(services.getFirst(), application, networkId);
    }

    private VipLookup vipOfService(String service, String application, String networkId) {
        ProcessResult inspected = read(SwarmArgv.serviceInspect(Docker.BIN, service, VIPS_FORMAT));
        if (!inspected.ok()) {
            return VipLookup.none("docker service inspect " + service + " (" + application
                    + ") answered " + brief(inspected));
        }
        Optional<String> vip = vipOn(lines(inspected), networkId);
        if (vip.isEmpty()) {
            return VipLookup.none("the service " + service + " (" + application + ") has no single"
                    + " virtual IP on " + network + " (" + networkId + ")");
        }
        return new VipLookup(vip.get(), false, null);
    }

    /** {@code qits-private}'s subnets, or none when the inspect fails — which then drops nothing. */
    private List<String> subnets() {
        ProcessResult inspected = read(SwarmArgv.networkInspect(Docker.BIN, network, SUBNETS_FORMAT));
        List<String> subnets = new ArrayList<>();
        for (String line : lines(inspected)) {
            for (String subnet : line.split("\\s+")) {
                if (!subnet.isBlank()) {
                    subnets.add(subnet);
                }
            }
        }
        return subnets;
    }

    /**
     * The {@code Addr} of the one line whose {@code NetworkID} is the overlay's, without its prefix;
     * empty when no line or more than one names it, or the address is no literal.
     */
    static Optional<String> vipOn(List<String> vipLines, String networkId) {
        List<String> found = new ArrayList<>();
        for (String line : vipLines) {
            String[] fields = line.strip().split("\\s+");
            if (fields.length == 2 && fields[0].equals(networkId)) {
                int slash = fields[1].indexOf('/');
                found.add(slash < 0 ? fields[1] : fields[1].substring(0, slash));
            }
        }
        return found.size() == 1 ? dnsServer(found.getFirst()) : Optional.empty();
    }

    /**
     * The upstream resolvers in {@code resolvConf}: the servers of the first
     * {@code # ExtServers: [a b host(c)]} line ({@code host(x)} is {@code x}) when there is one,
     * else every {@code nameserver} line's, in order — less anything that is no address literal,
     * loopback, {@code vip}, and every address inside one of {@code subnets}; repeats kept once.
     * On a user-defined network the {@code nameserver} is docker's embedded {@code 127.0.0.11} and
     * the comment holds the real upstreams; on {@code bridge} there is no comment.
     */
    static List<String> upstreams(String resolvConf, String vip, List<String> subnets) {
        List<String> lines = resolvConf.lines().map(String::strip).toList();
        List<String> candidates = new ArrayList<>();
        Optional<String> ext = lines.stream().filter(l -> l.startsWith(EXT_SERVERS)).findFirst();
        if (ext.isPresent()) {
            String rest = ext.get().substring(EXT_SERVERS.length()).strip();
            if (rest.startsWith("[")) {
                rest = rest.substring(1);
            }
            int close = rest.lastIndexOf(']');
            if (close >= 0) {
                rest = rest.substring(0, close);
            }
            for (String token : rest.strip().split("\\s+")) {
                Matcher host = HOST_FORM.matcher(token);
                candidates.add(host.matches() ? host.group(1) : token);
            }
        } else {
            for (String line : lines) {
                String[] fields = line.split("\\s+");
                if (fields.length >= 2 && fields[0].equals("nameserver")) {
                    candidates.add(fields[1]);
                }
            }
        }
        List<String> servers = new ArrayList<>();
        for (String candidate : candidates) {
            dnsServer(candidate)
                    .filter(s -> !loopback(s) && !s.equals(vip) && !servers.contains(s)
                            && subnets.stream().noneMatch(subnet -> inside(s, subnet)))
                    .ifPresent(servers::add);
        }
        return List.copyOf(servers);
    }

    /**
     * Whether an IPv4 literal lies inside an IPv4 CIDR. An IPv6 address, or a subnet that does not
     * parse as {@code a.b.c.d/n}, is never inside — so a bad subnet drops nothing.
     */
    static boolean inside(String address, String cidr) {
        int slash = cidr.indexOf('/');
        if (slash < 0) {
            return false;
        }
        try {
            int prefix = Integer.parseInt(cidr.substring(slash + 1).strip());
            if (prefix < 0 || prefix > 32) {
                return false;
            }
            InetAddress net = InetAddress.ofLiteral(cidr.substring(0, slash).strip());
            InetAddress addr = InetAddress.ofLiteral(address);
            if (!(net instanceof Inet4Address) || !(addr instanceof Inet4Address)) {
                return false;
            }
            long mask = prefix == 0 ? 0 : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
            return (toLong(net.getAddress()) & mask) == (toLong(addr.getAddress()) & mask);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static long toLong(byte[] octets) {
        long value = 0;
        for (byte octet : octets) {
            value = (value << 8) | (octet & 0xFF);
        }
        return value;
    }

    private static Optional<String> dnsServer(String candidate) {
        try {
            return Optional.of(ContainersIdentifiers.requireDnsServer(candidate));
        } catch (IllegalArgumentException | NullPointerException e) {
            return Optional.empty();
        }
    }

    /** 127.0.0.0/8 or ::1, of a value {@link ContainersIdentifiers#requireDnsServer} passed. */
    private static boolean loopback(String literal) {
        try {
            // ofLiteral parses and nothing else: a literal never reaches a resolver.
            return InetAddress.ofLiteral(literal).isLoopbackAddress();
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private ProcessResult read(List<String> argv) {
        return docker.run(Cmd.of(argv).timeout(READ_TIMEOUT), null);
    }

    /** The output lines, without the runner's {@code $ } echo or blanks. */
    private static List<String> lines(ProcessResult result) {
        if (!result.ok()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String line : result.captured()) {
            if (!line.isBlank() && !line.startsWith("$ ")) {
                out.add(line.strip());
            }
        }
        return out;
    }

    private static String lastLine(ProcessResult result) {
        List<String> lines = lines(result);
        return lines.isEmpty() ? "" : lines.getLast();
    }

    private static String brief(ProcessResult result) {
        return (result.timedOut() ? "nothing before its deadline" : "exit " + result.exitCode())
                + (result.tailText(1).isBlank() ? "" : ": " + result.tailText(1).strip());
    }
}

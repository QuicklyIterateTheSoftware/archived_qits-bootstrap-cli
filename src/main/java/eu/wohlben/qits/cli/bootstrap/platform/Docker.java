package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.containers.driver.docker.ComposeArgv;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * The docker CLI, driving the HOST's daemon through the socket mounted into this container.
 * <p>
 * Nearly every path this class puts on a command line is read by the CLIENT — {@code docker cp}
 * reads the source here, and {@code docker compose -f} parses the file here. So the run's own
 * working directory is the only place those paths have to be right, and the script's {@code /out}
 * mount and gitdir contortions stay retired even though the socket came back.
 * <p>
 * <b>The image builds are the exception, and {@link #buildScratch} is where that is paid for.</b>
 * They no longer go to the daemon at all: they go to a buildkitd container through a buildctl
 * container, and the {@code -v} paths of that second container are resolved by the DAEMON. Those
 * are the paths that have to mean the same thing on both sides. The others the daemon resolves are
 * the ones this program hands it deliberately: named volumes, and {@code /var/run/docker.sock} for
 * the services that need it.
 * <p>
 * <b>Every argv here is qits-containers-driver's</b> (qits-2212): this class names WHAT to run and
 * the library's builders ({@code DockerArgv}, {@code SwarmArgv}, {@code ComposeArgv},
 * {@code HostRunArgv}) spell it and belt every name, path and reference on it, so a value read
 * back from docker's own output can never smuggle a flag in. The process itself runs through
 * {@link ProcessRunner}, which is the library's {@code ContainerProcess.stream} plus this
 * program's masking and log. Nothing outside this class spells a docker verb; a phase that needs
 * one the class does not offer builds it with the library and hands it to {@link #run(Cmd,
 * Consumer)}.
 */
public class Docker {
    /** The docker CLI, as every builder takes it: first, and the only binary named here. */
    public static final String BIN = "docker";

    /**
     * <b>The platform host's BuildKit daemon, created here.</b> The bootstrap has to build the seed
     * images before any platform exists, so it makes the container itself. The container
     * orchestrator used to re-ensure the same name, image and state volume for the CI builds; it is
     * retired (epic qits-3745), and every release build now runs on a target's own buildkitd. The
     * run's last phase still leaves it standing, so a rerun's seed builds find the warm cache in
     * {@link #BUILDKIT_STATE_VOLUME}.
     */
    public static final String BUILDKITD = "qits-buildkitd";

    /**
     * The pin, in the one place this program reads it. During a bootstrap the host daemon resolves
     * it through its own {@code registry-mirrors}, which is what makes an unqualified Hub name work
     * before the platform's mirror exists.
     */
    public static final String BUILDKIT_IMAGE = "moby/buildkit:v0.33.0";

    /** Where the build cache lives, so it survives the container and the run. */
    public static final String BUILDKIT_STATE_VOLUME = "qits-buildkitd-state";

    /**
     * What the client dials. The daemon runs on the HOST's network namespace, so the loopback the
     * buildctl container sees under {@code --network host} is the same loopback buildkitd listens
     * on.
     */
    public static final String BUILDKIT_ADDR = "tcp://127.0.0.1:1234";

    /**
     * What buildkitd binds. Bind-all rather than loopback: the client reaches it on 127.0.0.1
     * either way, and 0.0.0.0 kept the SAME container usable once the retired container
     * orchestrator re-ensured it onto qits-net, where its consumers dialled the
     * {@code qits-buildkitd} alias instead.
     */
    public static final String BUILDKIT_LISTEN = "tcp://0.0.0.0:1234";

    /**
     * What every buildx builder this program EVER created is named after, and nothing creates one
     * any more. It is kept as the whole test for "ours" in the legacy sweep: a builder outside this
     * prefix belongs to somebody else on a shared host and is never touched.
     */
    public static final String BUILDER_PREFIX = "qits-bootstrap-builder";

    /** Long enough for a cold GraalVM native build, which is what most of these are. */
    public static final Duration BUILD_TIMEOUT = Duration.ofHours(4);

    /** The name the rewritten Dockerfile is written under, and what {@code --opt filename} names. */
    private static final String DOCKERFILE = "Dockerfile";

    /** Where buildctl writes the image, inside its own container. */
    private static final String IMAGE_TAR = "image.tar";

    /** The only driver a network of this platform has: see {@link #ensureNetwork}. */
    public static final String OVERLAY = "overlay";

    /**
     * Where a container learns its own id. Docker sets the hostname to the container's short id
     * unless it is given another one, and both are names the daemon resolves.
     */
    private static final Path SELF = Path.of("/etc/hostname");

    private final ProcessRunner runner;
    private boolean buildkitdReady;

    /**
     * <b>Where the scratch directories of a build are made, and it cannot be this container's
     * {@code /tmp}.</b>
     * <p>
     * The buildctl client runs as a container, so the paths it is given with {@code -v} are
     * resolved by the HOST's daemon and not by this process — the one place in this facade where
     * that is true. A {@code Files.createTempDirectory()} under the payload container's own
     * {@code /tmp} names a directory the host has never heard of, and docker would silently create
     * an empty root-owned one in its place. So the scratch root is a path the launcher already
     * bind-mounts at its own name, which makes it the same directory on both sides;
     * {@code Boot} sets it to the run's sources directory. The default below is for the HOST half,
     * which builds nothing through buildkitd.
     */
    private Path buildScratch = Path.of(System.getProperty("java.io.tmpdir", "/tmp"));

    private Path selfFile = SELF;

    public Docker(ProcessRunner runner) {
        this.runner = runner;
    }

    /** Where a build's scratch directories go: a path the host daemon knows by the same name. */
    public Docker withBuildScratch(Path directory) {
        this.buildScratch = directory;
        return this;
    }

    /** Where {@link #selfName()} reads this container's name. Tests point it at their own file. */
    public Docker withSelfFile(Path file) {
        this.selfFile = file;
        return this;
    }

    /**
     * Runs an argv a library builder made, for the shapes that need a mask, stdin, a timeout or an
     * environment of their own. It is not a passthrough: a hand-spelled docker argv has no business
     * here (qits-2212).
     */
    public ProcessResult run(Cmd cmd, Consumer<String> out) {
        return runner.run(cmd, out);
    }

    /** {@code docker run|create} of a spec, rendered by the library. */
    public static List<String> argv(HostRunSpec spec) {
        return HostRunArgv.render(BIN, spec);
    }

    public boolean daemonReachable() {
        return runner.run(Cmd.of(DockerArgv.version(BIN, null)), null).ok();
    }

    public boolean composePluginPresent() {
        return runner.run(Cmd.of(ComposeArgv.version(BIN)), null).ok();
    }

    /**
     * The daemon's swarm state, and whether this node is a MANAGER. Both halves decide something:
     * {@code active} alone is a node that may be a worker, and a worker creates no overlay network
     * and runs no service — every command this program issues needs the control plane.
     *
     * @param state {@code active}, {@code inactive}, {@code pending}, {@code locked}, {@code error}
     *              or {@code unknown} when the daemon did not answer
     */
    public record Swarm(String state, boolean manager) {

        public boolean inactive() {
            return "inactive".equals(state);
        }

        /** Active AND a manager: the only state this program can work in. */
        public boolean ready() {
            return "active".equals(state) && manager;
        }
    }

    /** One {@code docker info} for both halves of the answer. */
    public Swarm swarm() {
        ProcessResult info = runner.run(Cmd.of(DockerArgv.info(BIN,
                "{{.Swarm.LocalNodeState}} {{.Swarm.ControlAvailable}}")), null);
        String[] answer = info.ok() ? info.trimmed().split("\\s+") : new String[0];
        String state = answer.length > 0 && !answer[0].isBlank() ? answer[0] : "unknown";
        return new Swarm(state, answer.length > 1 && "true".equals(answer[1]));
    }

    /** The state alone, for the host half's one report line. */
    public String swarmState() {
        return swarm().state();
    }

    /**
     * <b>The {@code registry-mirrors} this daemon pulls Docker Hub through.</b> Asked of the DAEMON
     * rather than read out of {@code /etc/docker/daemon.json}: the file is on the host and this
     * program is a container, the path is not the only place the setting can come from, and a
     * daemon that has not been restarted since the file changed would answer differently from it —
     * which is exactly the state worth catching. Empty when the daemon does not answer.
     */
    public List<String> registryMirrors() {
        ProcessResult info = runner.run(Cmd.of(DockerArgv.info(BIN,
                "{{range .RegistryConfig.Mirrors}}{{.}} {{end}}")), null);
        if (!info.ok()) {
            return List.of();
        }
        return Arrays.stream(info.trimmed().split("\\s+"))
                .map(String::trim)
                .filter(name -> !name.isBlank())
                .toList();
    }

    /**
     * <b>The host's name, as the daemon knows it</b> ({@code docker info}'s {@code Name}) — this
     * program runs in a container, so its own hostname is that container's id. Empty when the
     * daemon does not answer.
     */
    public String hostName() {
        ProcessResult info = runner.run(Cmd.of(DockerArgv.info(BIN, "{{.Name}}")), null);
        return info.ok() ? info.trimmed() : "";
    }

    /** Where the daemon keeps images, containers and volumes, or blank when it does not say. */
    public String rootDir() {
        ProcessResult info = runner.run(Cmd.of(DockerArgv.info(BIN, "{{.DockerRootDir}}")), null);
        return info.ok() ? info.trimmed() : "";
    }

    public boolean swarmActive() {
        return swarm().ready();
    }

    /**
     * Puts this single-node machine in a swarm of its own. Called only when the daemon says
     * {@code inactive} — every other state is somebody else's swarm, and initialising over it is a
     * migration rather than a preflight repair.
     * <p>
     * No {@code --advertise-addr}: on a host with one route the daemon picks the address itself, and
     * on a host with several this program cannot pick it — see {@link
     * eu.wohlben.qits.cli.bootstrap.phases.SeedPhases#ensureSwarm}.
     */
    public ProcessResult initSwarm(Consumer<String> out) {
        return runner.run(Cmd.of(SwarmArgv.swarmInit(BIN)), out);
    }

    /** Whether an image reference is already on this daemon. */
    public boolean imageExists(String reference) {
        return runner.run(Cmd.of(DockerArgv.imageInspect(BIN, reference, "{{.Id}}")), null).ok();
    }

    /**
     * The docker socket's group. The seed services that hold the socket — the deployer and
     * qits-system — join it rather than running as root.
     */
    public String socketGroupId() {
        Path socket = Path.of("/var/run/docker.sock");
        try {
            Object gid = Files.getAttribute(socket, "unix:gid");
            if (gid != null) {
                return gid.toString();
            }
        } catch (IOException | UnsupportedOperationException e) {
            // Fall through to stat, then to 0 — a group that does not exist is better than a crash.
        }
        ProcessResult stat = runner.run(Cmd.of("stat", "-c", "%g", socket.toString()), null);
        return stat.ok() && !stat.trimmed().isEmpty() ? stat.trimmed() : "0";
    }

    /**
     * The name this process's own container answers to, or null when the file cannot be read. It
     * is not proof of a container — a host's {@code /etc/hostname} is a hostname too — so the
     * caller asks the daemon whether it knows the name before trusting it.
     */
    public String selfName() {
        try {
            String name = Files.readString(selfFile).trim();
            return name.isBlank() ? null : name;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * The NAME the daemon knows this process's own container by, or null when this is not one.
     * <p>
     * {@link #selfName()} answers with the id, and every sweep in this program lists names — so a
     * phase that must not touch the container it is running in has to compare like with like. That
     * is {@code unwrap}'s {@code containers} phase, which would otherwise {@code docker rm -f}
     * itself.
     */
    public String selfContainerName() {
        String self = selfName();
        if (self == null) {
            return null;
        }
        ProcessResult name = runner.run(Cmd.of(
                DockerArgv.inspectTypeContainer(BIN, self, "{{.Name}}")), null);
        if (!name.ok()) {
            return null;
        }
        // docker reports it with a leading slash; `docker ps --format {{.Names}}` does not.
        String text = name.trimmed();
        return text.startsWith("/") ? text.substring(1) : text.isEmpty() ? null : text;
    }

    /** The exact payload image this bootstrap is running from, for a sibling with identical code. */
    public String selfImage() {
        String self = selfName();
        if (self == null) {
            return null;
        }
        ProcessResult image = runner.run(Cmd.of(
                DockerArgv.inspectTypeContainer(BIN, self, "{{.Config.Image}}")), null);
        return image.ok() && !image.trimmed().isBlank() ? image.trimmed() : null;
    }

    public boolean containerExists(String nameOrId) {
        return runner.run(Cmd.of(DockerArgv.inspectTypeContainer(BIN, nameOrId, "{{.Id}}")),
                null).ok();
    }

    /** The networks a container is an endpoint on. */
    public List<String> networksOf(String nameOrId) {
        ProcessResult result = runner.run(Cmd.of(DockerArgv.inspect(BIN, nameOrId,
                "{{range $net, $_ := .NetworkSettings.Networks}}{{$net}} {{end}}")), null);
        List<String> networks = new ArrayList<>();
        for (String line : lines(result)) {
            for (String name : line.split("\\s+")) {
                if (!name.isBlank()) {
                    networks.add(name);
                }
            }
        }
        return networks;
    }

    /** The driver of a network, or an empty string when there is no network by that name. */
    public String networkDriver(String name) {
        ProcessResult driver = runner.run(Cmd.of(
                DockerArgv.networkInspect(BIN, name, "{{.Driver}}")), null);
        return driver.ok() ? driver.trimmed() : "";
    }

    /**
     * Creates the network unless it is there, as an <b>attachable overlay</b>. The deployer and
     * compose both adopt an existing one.
     * <p>
     * Overlay because a swarm service cannot attach a local bridge — measured: {@code service create
     * --network qits-net} answers "network qits-net not found". Attachable because plain
     * {@code docker run} containers live on the same network and must keep doing so: the ci steps,
     * the workspace and agent containers, and this run itself. Both directions of DNS were measured
     * to work there, which is what makes one network enough.
     * <p>
     * <b>A bridge of the same name is refused rather than adopted.</b> It cannot be converted in
     * place, and the platform is re-bootstrapped rather than migrated — so the honest answer is to
     * name the network and the way out, not to carry on and fail later at the first service.
     */
    public void ensureNetwork(String name, Consumer<String> out) {
        String driver = networkDriver(name);
        if (OVERLAY.equals(driver)) {
            return;
        }
        if (!driver.isEmpty()) {
            throw new IllegalStateException(name + " already exists as a " + driver + " network, and "
                    + "a swarm service cannot attach one. It cannot be converted either: remove it "
                    + "and let this run make it again — `unwrap` does that, or stop everything on it "
                    + "and run `docker network rm " + name + "`");
        }
        ProcessResult created = runner.run(Cmd.of(
                SwarmArgv.overlayNetworkCreate(BIN, name, true, false, null, List.of())), out);
        // Two creators between the inspect and the create is the ordinary race here — ci and the
        // deployer ensure this network too — and whoever won made the same one.
        if (!created.ok() && !created.out().contains("already exists")) {
            throw new IllegalStateException("the overlay network " + name + " could not be created: "
                    + created.tailText(3));
        }
    }

    /**
     * The private overlay's subnet — the deployer's {@code qits.deployments.swarm.private-network
     * .subnet}, {@code 10.231.0.0/20} shipped. Fixed rather than drawn from docker's pool because
     * the private edge's allow-list names it: an overlay on any other range is one whose members
     * the private edge refuses.
     */
    public static final String PRIVATE_SUBNET = "10.231.0.0/20";

    /**
     * The label the deployer finds its networks by ({@code DeploymentDriver.NETWORK_LABEL}), and
     * the value it puts on the private overlay. Restated: the deployer's jar is not on this
     * classpath.
     */
    public static final String NETWORK_LABEL = "qits.platform.deployments.network";

    /**
     * <b>Creates the PRIVATE overlay unless a network of that name is there, exactly as
     * qits-deployments creates it</b> ({@code SwarmDeploymentDriver.buildNetworkCreateArgv},
     * qits-2811): attachable, so this run and the containers it starts can join it;
     * {@code --opt encrypted} from birth, because a swarm network cannot be switched to encrypted
     * without detaching everything on it; on {@link #PRIVATE_SUBNET}; labelled
     * {@code <NETWORK_LABEL>=private}, the label the deployer finds it by.
     * <p>
     * <b>An existing network is adopted, whatever it is, and never refused or recreated</b> — the
     * deployer's own rule. It is the estate's network, not this run's: on a warm rerun every
     * private service stands on it, and recreating it would cut every one of them off. Unlike
     * {@link #ensureNetwork}, then, a non-overlay of that name is named in one line and kept: the
     * run that follows will fail where it fails, with the network as the deployer left it.
     */
    public void ensurePrivateNetwork(String name, Consumer<String> out) {
        String driver = networkDriver(name);
        if (!driver.isEmpty()) {
            if (!OVERLAY.equals(driver) && out != null) {
                out.accept("  " + name + " is a " + driver + " network rather than the deployer's "
                        + "encrypted overlay; adopted as it is");
            }
            return;
        }
        ProcessResult created = runner.run(Cmd.of(SwarmArgv.overlayNetworkCreate(BIN, name, true,
                true, PRIVATE_SUBNET, List.of(NETWORK_LABEL + "=private"))), out);
        // The deployer ensures it too, on the first private deploy, and whoever won made the same
        // one.
        if (!created.ok() && !created.out().contains("already exists")) {
            throw new IllegalStateException("the encrypted overlay network " + name
                    + " could not be created: " + created.tailText(3));
        }
    }

    public ProcessResult ensureVolume(String name, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.volumeCreate(BIN, name)), out);
    }

    /** Whether a volume of that name exists — {@code volume inspect}'s exit code. */
    public boolean volumeExists(String name) {
        return runner.run(Cmd.of(DockerArgv.volumeInspect(BIN, name)), null).ok();
    }

    /** {@code volume ls -q}: every volume's name. Raw, as the runner captured it. */
    public ProcessResult volumeNames() {
        return runner.run(Cmd.of(DockerArgv.volumeLs(BIN, Map.of())), null);
    }

    // --- the seed stack -----------------------------------------------------------------------

    /** The seed's stack name, and the compose project name before it. */
    public static final String STACK = "qits";

    /**
     * Deploys the seed stack.
     * <p>
     * <b>{@code --resolve-image never} is not optional here.</b> Every image in the file is a local
     * tag this bootstrap built — {@code qits/ci:latest} and its neighbours — and the default
     * ({@code always}) asks a registry to resolve each one to a digest, which no registry can do.
     * The flag is spelled {@code --resolve-image never} on {@code stack deploy}; the same idea is
     * {@code --no-resolve-image} on {@code service create}, and neither spelling works for the
     * other command.
     * <p>
     * No {@code --prune}: a service the deployer has taken over is left out of the FILE, and prune
     * would then remove it from the stack — which is a removal this program has no business making
     * on a running platform. What the file names is updated; everything else is left alone.
     */
    public ProcessResult stackDeploy(Path file, String stack, Duration timeout,
                                     Consumer<String> out) {
        return runner.run(Cmd.of(SwarmArgv.stackDeploy(BIN, file.toString(), stack))
                .timeout(timeout), out);
    }

    public ProcessResult stackRm(String stack, Consumer<String> out) {
        return runner.run(Cmd.of(SwarmArgv.stackRm(BIN, stack)), out);
    }

    /** {@code compose -p <project> -f <file> down}: what a pre-swarm platform is taken down by. */
    public ProcessResult composeDown(String project, Path file, Duration timeout,
                                     Consumer<String> out) {
        return runner.run(Cmd.of(ComposeArgv.down(BIN, project, file.toString())).timeout(timeout),
                out);
    }

    /**
     * {@code service update --env-add K=V... <service>}: one variable added to a running service,
     * which swarm rolls out as a new task.
     */
    public ProcessResult serviceEnvAdd(String service, List<String> env, Duration timeout,
                                       Consumer<String> out) {
        return runner.run(Cmd.of(SwarmArgv.serviceEnvAdd(BIN, service, env)).timeout(timeout),
                out);
    }

    /** {@code service logs --tail <n> <service>}: every task's lines, a replaced one's too. */
    public List<String> serviceLogsTail(String service, int lines) {
        return lines(runner.run(Cmd.of(SwarmArgv.serviceLogsTail(BIN, service, lines)), null));
    }

    /** {@code service update --force <service>}: a new task of the same spec, which is a restart. */
    public ProcessResult serviceRestart(String service, Duration timeout, Consumer<String> out) {
        return runner.run(Cmd.of(SwarmArgv.serviceForceUpdate(BIN, service)).timeout(timeout), out);
    }

    /** {@code secret inspect <name>}: whether the swarm holds a secret by that name. */
    public ProcessResult secretInspect(String name, Consumer<String> out) {
        return runner.run(Cmd.of(SwarmArgv.secretInspect(BIN, name)), out);
    }

    /**
     * {@code secret create <name> -}, the value fed on stdin and masked: it is never an argument,
     * so it never reaches a process listing.
     */
    public ProcessResult secretCreate(String name, String value, Consumer<String> out) {
        return runner.run(Cmd.of(SwarmArgv.secretCreateFromStdin(BIN, name)).stdin(value)
                .mask(value), out);
    }

    /**
     * The name of every swarm service on this node's swarm.
     * <p>
     * <b>This is what {@code docker ps} used to answer.</b> A stack ignores {@code container_name}
     * and names the container {@code <stack>_<service>.<slot>.<taskid>}, so every check that asked
     * for a container by the name a service answers to now asks here instead.
     */
    public List<String> serviceNames() {
        return lines(runner.run(Cmd.of(SwarmArgv.serviceLs(BIN, List.of(), "{{.Name}}")), null));
    }

    /** Service names carrying a label, which is how the deployer's own services are found. */
    public List<String> serviceNames(String filter) {
        return lines(runner.run(Cmd.of(SwarmArgv.serviceLs(BIN, List.of(filter), "{{.Name}}")),
                null));
    }

    /**
     * Removes services, in one call: {@code service rm} takes as many names as it is given. Each
     * name is belted as a reference: these are read back off {@code service ls}.
     */
    public ProcessResult serviceRm(List<String> names, Consumer<String> out) {
        return runner.run(Cmd.of(SwarmArgv.serviceRmReferences(BIN, names)), out);
    }

    /**
     * The two names a stack service answers to, and both are addresses on the network: the
     * qualified {@code <stack>_<service>} and the bare short name — measured, on an external
     * network too. So a check for "is this alias already a service" has to ask for both.
     */
    public static String stackService(String stack, String service) {
        return stack + "_" + service;
    }

    /** Names of the running containers. */
    public List<String> runningNames() {
        return ps("{{.Names}}");
    }

    /** Names of every container, running or not. */
    public List<String> allNames() {
        return lines(runner.run(Cmd.of(DockerArgv.ps(BIN, true, false, "{{.Names}}")), null));
    }

    /** "name image" per running container — how a platform service's live sha is read. */
    public List<String> runningNamesAndImages() {
        return ps("{{.Names}} {{.Image}}");
    }

    public List<String> ps(String format) {
        return lines(runner.run(Cmd.of(DockerArgv.ps(BIN, false, false, format)), null));
    }

    /**
     * {@code ps -a (--filter F)* --format T}, RAW: every container a filter picks, stopped ones
     * too. Raw because some callers read the exit code before the lines.
     */
    public ProcessResult psAll(List<String> filters, String format) {
        return runner.run(Cmd.of(DockerArgv.ps(BIN, true, filters, format)), null);
    }

    /**
     * {@code rm -f <name>}. The name is belted as a REFERENCE — docker's own name charset, which a
     * swarm task ({@code qits_x.1.abc}) and a versioned runner ({@code …-2026.1023.1}) both fit —
     * because it is as often read off {@code ps} as written here.
     */
    public ProcessResult removeContainer(String name, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.rm(BIN, List.of(name))), out);
    }

    /** {@code rm <container>}, unforced: a created helper that has already run to its end. */
    public ProcessResult removeStopped(String container, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.rmStopped(BIN, container)), out);
    }

    /** {@code start <container>}; the name may be one read off {@code ps}, so it is a reference. */
    public ProcessResult start(String container, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.startByReference(BIN, container)), out);
    }

    /**
     * {@code start -a <container>}: a created helper run to its end, its output streamed — a seed
     * build, so it gets {@link #BUILD_TIMEOUT}.
     */
    public ProcessResult startAttached(String container, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.startAttached(BIN, container)).timeout(BUILD_TIMEOUT),
                out);
    }

    /** {@code cp <host path> <container>:<path>}. */
    public ProcessResult copyIn(String hostPath, String container, String containerPath,
                                Duration timeout, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.cpIn(BIN, hostPath, container, containerPath))
                .timeout(timeout), out);
    }

    /** {@code cp <container>:<path> <host path>}. */
    public ProcessResult copyOut(String container, String containerPath, String hostPath,
                                 Duration timeout, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.cpOut(BIN, container, containerPath, hostPath))
                .timeout(timeout), out);
    }

    /** {@code tag <source> <target>}. */
    public ProcessResult tag(String source, String target, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.tag(BIN, source, target)), out);
    }

    /** {@code network connect <network> <container>}. */
    public ProcessResult networkConnect(String network, String container, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.networkConnect(BIN, network, container)), out);
    }

    /** {@code network disconnect <network> <container>}. */
    public ProcessResult networkDisconnect(String network, String container,
                                           Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.networkDisconnect(BIN, network, container)), out);
    }

    /** {@code network ls (--filter F)* --format {{.Name}}}, RAW. */
    public ProcessResult networkNames(List<String> filters) {
        return runner.run(Cmd.of(SwarmArgv.networkLs(BIN, filters, "{{.Name}}")), null);
    }

    /** {@code network rm <name>}, the name belted: it is read back off {@code network ls}. */
    public ProcessResult removeNetwork(String name, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.networkRm(BIN, name)), out);
    }

    /** {@code images --format <template>}, RAW. */
    public ProcessResult images(String format) {
        return runner.run(Cmd.of(DockerArgv.images(BIN, format)), null);
    }

    /** {@code rmi -f <image>}: forced, because unwrap means to win. */
    public ProcessResult removeImage(String reference, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.rmiForce(BIN, List.of(reference))), out);
    }

    /** {@code logs --tail <n> <container>}. */
    public ProcessResult logsTail(String container, int lines) {
        return runner.run(Cmd.of(DockerArgv.logsTailByReference(BIN, container, lines)), null);
    }

    /**
     * A container's log since an RFC3339 moment, each line led by docker's own timestamp — which is
     * what lets the caller ask only for what is new. stderr rides along: the runner merges the
     * streams, and a container's log arrives on both.
     */
    public List<String> logsSince(String container, String since) {
        return lines(runner.run(Cmd.of(DockerArgv.logsSince(BIN, container, since)), null));
    }

    /**
     * Builds an image from a Dockerfile this program holds in memory, which is how the seed builds
     * get the mirror-free FROM lines without touching the checkout.
     * <p>
     * <b>It is written to a directory of its own rather than fed on stdin.</b> buildctl has no
     * {@code -f -}: the dockerfile frontend reads a named file out of a local mount, so the text has
     * to be a file somewhere. A scratch directory beside the context keeps the checkout untouched,
     * which was the whole point of the stdin form.
     */
    public ProcessResult buildFromStdin(String tag, String dockerfile, Path context,
                                        List<String> extraBuildArgs, Consumer<String> out) {
        return buildFromStdin(tag, dockerfile, context, extraBuildArgs, Map.of(), out);
    }

    /**
     * The same, with NAMED CONTEXTS read out of docker volumes — what a seed build resolves its
     * local stores through rather than through any server.
     * <p>
     * Each entry is {@code name -> volume}. The buildctl client mounts the volume read-only at
     * {@code /named/<name>} and hands it to the frontend as {@code --local <name>=…} plus
     * {@code --opt context:<name>=local:<name>}, so a Dockerfile reads it as
     * {@code COPY --from=<name>} or {@code RUN --mount=type=bind,from=<name>}. A volume is resolved
     * by the DAEMON like every other {@code -v} of that container, which is why it is named here
     * and not a path: a named volume means the same thing on both sides by construction.
     *
     * @param volumeContexts named contexts by name, each read from the docker volume it maps to
     */
    public ProcessResult buildFromStdin(String tag, String dockerfile, Path context,
                                        List<String> extraBuildArgs,
                                        Map<String, String> volumeContexts, Consumer<String> out) {
        Path dockerfileDir = null;
        try {
            dockerfileDir = Files.createTempDirectory(scratchRoot(), "dockerfile-");
            Files.writeString(dockerfileDir.resolve(DOCKERFILE), dockerfile, StandardCharsets.UTF_8);
            return buildkitBuild(tag, dockerfileDir, DOCKERFILE, context, extraBuildArgs,
                    volumeContexts, List.of(), null, null, out);
        } catch (IOException e) {
            return failed("the Dockerfile for " + tag + " could not be written: " + e.getMessage());
        } finally {
            deleteTree(dockerfileDir);
        }
    }

    /**
     * Builds an image from a Dockerfile that IS in the checkout — the step images, whose context is
     * the repository and whose Dockerfile is a file inside it.
     * <p>
     * The two paths are named rather than handed over as a free argv: buildctl takes the directory
     * and the file name apart ({@code --local dockerfile=<dir>} plus {@code --opt filename=}), and
     * a caller that assembled {@code -f <path>} would have to be parsed back.
     */
    public ProcessResult buildWithFile(String tag, Path dockerfile, Path context,
                                       List<String> extraBuildArgs, Consumer<String> out) {
        return buildWithFile(tag, dockerfile, context, extraBuildArgs, null, out);
    }

    /**
     * The same, exporting one named STAGE rather than the file's last — {@code --opt target=}.
     * The ci-slot image needs it: its last stage is the tool check, which nothing exports.
     *
     * @param target the stage to build, or null for the last one
     */
    public ProcessResult buildWithFile(String tag, Path dockerfile, Path context,
                                       List<String> extraBuildArgs, String target,
                                       Consumer<String> out) {
        return buildkitBuild(tag, dockerfile.getParent(), dockerfile.getFileName().toString(),
                context, extraBuildArgs, Map.of(), List.of(), null, target, out);
    }

    /**
     * The same, and also exported as a layout into {@link #OCI_SEED_VOLUME} for a later build to
     * start from (qits-4061: ci-slot, which release-tools starts from).
     *
     * @param exportLayout the layout to export the image to, or null for none
     */
    public ProcessResult buildWithFile(String tag, Path dockerfile, Path context,
                                       List<String> extraBuildArgs, String target,
                                       String exportLayout, Consumer<String> out) {
        if (exportLayout != null) {
            ensureVolume(OCI_SEED_VOLUME, out);
            ProcessResult cleared = runner.run(Cmd.of(clearLayoutCommand(exportLayout)), out);
            if (!cleared.ok()) {
                return cleared;
            }
        }
        return buildkitBuild(tag, dockerfile.getParent(), dockerfile.getFileName().toString(),
                context, extraBuildArgs, Map.of(), List.of(), exportLayout, target, out);
    }

    /**
     * <b>The run's store of PLATFORM-BUILT BASE images</b> (qits-889), one OCI image layout per
     * image under {@code /<layout>}. qits-buildkitd is a daemon of its own: it cannot read the host
     * daemon's image store, so an image this run built and {@code docker load}ed is invisible to a
     * second build's {@code FROM} — that would be a pull from Docker Hub, or from the live
     * registry the committed default names. A base is therefore exported a second time, as a
     * layout into this volume, and a dependent build reads it back through
     * {@code --oci-layout}. Run-scoped like {@code qits-maven-seed}: what it holds is this run's
     * bytes.
     */
    public static final String OCI_SEED_VOLUME = "qits-oci-seed";

    /**
     * One platform-built base a build takes from {@link #OCI_SEED_VOLUME}: the reference its
     * Dockerfile's {@code FROM} names (after {@code SeedDockerfile.localBase}), the layout it was
     * exported to, and that layout's manifest digest.
     */
    public record LocalBase(String reference, String layout, String digest) {
    }

    /**
     * <b>A seed image whose bases are this run's own builds, and which may be one itself.</b> The
     * text is written to a scratch directory like {@link #buildFromStdin}; each base is a named
     * context {@code context:<reference>=oci-layout://base<i>@<digest>} over
     * {@code --oci-layout base<i>=/layouts/<layout>}, and {@code exportLayout}, when set, writes the
     * image as a layout there as well as into the host daemon.
     *
     * @param bases        the platform-built images the file's FROMs name
     * @param exportLayout the layout to export this image to for a later build, or null
     * @param target       the stage to build, or null for the last one
     */
    public ProcessResult buildSeedImage(String tag, String dockerfile, Path context,
                                        List<String> extraBuildArgs,
                                        Map<String, String> volumeContexts, List<LocalBase> bases,
                                        String exportLayout, String target, Consumer<String> out) {
        Path dockerfileDir = null;
        try {
            dockerfileDir = Files.createTempDirectory(scratchRoot(), "dockerfile-");
            Files.writeString(dockerfileDir.resolve(DOCKERFILE), dockerfile, StandardCharsets.UTF_8);
            if (exportLayout != null) {
                ensureVolume(OCI_SEED_VOLUME, out);
                // A layout directory is a content store with an index; one left from an earlier
                // run would be merged into rather than replaced.
                ProcessResult cleared = runner.run(Cmd.of(clearLayoutCommand(exportLayout)), out);
                if (!cleared.ok()) {
                    return cleared;
                }
            }
            return buildkitBuild(tag, dockerfileDir, DOCKERFILE, context, extraBuildArgs,
                    volumeContexts, bases, exportLayout, target, out);
        } catch (IOException e) {
            return failed("the Dockerfile for " + tag + " could not be written: " + e.getMessage());
        } finally {
            deleteTree(dockerfileDir);
        }
    }

    /** The throwaway container that empties one layout directory of the volume. */
    static List<String> clearLayoutCommand(String layout) {
        return argv(HostRunSpec.removed(BUILDKIT_IMAGE)
                .volume(OCI_SEED_VOLUME + ":/layouts")
                .entrypoint("rm")
                .args("-rf", "/layouts/" + layout)
                .build());
    }

    /** The throwaway container that prints one layout's {@code index.json}. */
    static List<String> layoutIndexCommand(String layout) {
        return argv(HostRunSpec.removed(BUILDKIT_IMAGE)
                .volume(OCI_SEED_VOLUME + ":/layouts:ro")
                .entrypoint("cat")
                .args("/layouts/" + layout + "/index.json")
                .build());
    }

    private static final java.util.regex.Pattern INDEX_DIGEST =
            java.util.regex.Pattern.compile("\"digest\"\\s*:\\s*\"(sha256:[0-9a-f]{64})\"");

    /** The first manifest digest an OCI {@code index.json} names, or null. */
    static String indexDigest(String indexJson) {
        java.util.regex.Matcher digest = INDEX_DIGEST.matcher(indexJson == null ? "" : indexJson);
        return digest.find() ? digest.group(1) : null;
    }

    /**
     * The manifest digest of one layout in {@link #OCI_SEED_VOLUME}, or null when the volume holds
     * no such layout — which is how a phase knows its base was not built by this run or an earlier
     * one on this host.
     */
    public String layoutDigest(String layout) {
        ProcessResult result = runner.run(Cmd.of(layoutIndexCommand(layout)).captureLimit(200),
                null);
        return result.ok() ? indexDigest(String.join("\n", result.captured())) : null;
    }

    /**
     * <b>One build, through the platform's buildkitd, landing in the host daemon's image store.</b>
     * <p>
     * The host has no {@code buildctl} binary and this program will not install one, so the client
     * is the same pinned image the daemon runs, with its entrypoint replaced. {@code --network host}
     * on the client is how it reaches the daemon's loopback address.
     * <p>
     * <b>No build argument and no secret rides along that the caller did not name.</b> A seed build
     * resolves the platform's own jars and the musl toolchain out of the {@code qits-maven-seed}
     * volume, handed in as a named context, so there is no server address to pass and no
     * credential to present.
     * <p>
     * <b>{@code --output type=docker} plus {@code docker load} is what replaces buildx's
     * {@code --load}.</b> The image lands in the host daemon's store under the same tag it always
     * did, so the {@code docker tag}, {@code docker create} and
     * {@code stack deploy --resolve-image never} that follow a build need to know nothing about any
     * of this.
     */
    private ProcessResult buildkitBuild(String tag, Path dockerfileDir, String dockerfileName,
                                        Path context, List<String> extraBuildArgs,
                                        Map<String, String> volumeContexts, List<LocalBase> bases,
                                        String exportLayout, String target,
                                        Consumer<String> out) {
        ProcessResult ready = ensureBuildkitd(out);
        if (!ready.ok()) {
            return ready;
        }
        Path outDir = null;
        try {
            outDir = Files.createTempDirectory(scratchRoot(), "image-");
            // Sorted, so the argv is the same on every run whatever map the caller built.
            Map<String, String> named = new TreeMap<>(volumeContexts);
            HostRunSpec.Builder client = HostRunSpec.removed(BUILDKIT_IMAGE)
                    .network("host")
                    .volume(context + ":/ctx:ro")
                    .volume(dockerfileDir + ":/dfdir:ro")
                    .volume(outDir + ":/out");
            named.forEach((name, volume) -> client.volume(volume + ":/named/" + name + ":ro"));
            // The layouts are read — and one is written — by the CLIENT, which streams them to the
            // daemon over the build's session, so the volume is mounted here and nowhere else.
            if (!bases.isEmpty() || exportLayout != null) {
                client.volume(OCI_SEED_VOLUME + ":/layouts" + (exportLayout == null ? ":ro" : ""));
            }
            client.entrypoint("buildctl");
            // buildctl's own arguments, after the image: payload of the client, not docker's.
            List<String> buildctl = new ArrayList<>(List.of(
                    "--addr", BUILDKIT_ADDR,
                    "build", "--frontend", "dockerfile.v0",
                    "--local", "context=/ctx",
                    "--local", "dockerfile=/dfdir",
                    "--opt", "filename=" + dockerfileName));
            named.keySet().forEach(name -> {
                buildctl.add("--local");
                buildctl.add(name + "=/named/" + name);
                buildctl.add("--opt");
                buildctl.add("context:" + name + "=local:" + name);
            });
            for (int i = 0; i < bases.size(); i++) {
                LocalBase base = bases.get(i);
                buildctl.add("--oci-layout");
                buildctl.add("base" + i + "=/layouts/" + base.layout());
                buildctl.add("--opt");
                buildctl.add("context:" + base.reference() + "=oci-layout://base" + i + "@"
                        + base.digest());
            }
            if (target != null) {
                buildctl.add("--opt");
                buildctl.add("target=" + target);
            }
            for (String arg : extraBuildArgs) {
                buildctl.add("--opt");
                buildctl.add("build-arg:" + arg);
            }
            buildctl.add("--output");
            buildctl.add("type=docker,name=" + tag + ",dest=/out/" + IMAGE_TAR);
            if (exportLayout != null) {
                buildctl.add("--output");
                buildctl.add("type=oci,name=" + tag + ",tar=false,dest=/layouts/" + exportLayout);
            }
            List<String> command = argv(client.args(buildctl).build());
            Cmd cmd = Cmd.of(command).timeout(BUILD_TIMEOUT);
            ProcessResult built = runner.run(cmd, out);
            if (!built.ok()) {
                return built;
            }
            // The tar is read by the CLIENT, so this path is this container's own — the one place
            // the mounts above and this line mean the same directory for two different reasons.
            return runner.run(Cmd.of(DockerArgv.load(BIN, outDir.resolve(IMAGE_TAR).toString()))
                    .timeout(BUILD_TIMEOUT), out);
        } catch (IOException e) {
            return failed("the build of " + tag + " could not be set up: " + e.getMessage());
        } finally {
            deleteTree(outDir);
        }
    }

    /**
     * Builds an image on the host daemon's own default builder, and it is the ONE build that does.
     * <p>
     * This is the launcher's payload image — this CLI itself — built on the HOST half, before any
     * phase has run and therefore before any buildkitd exists to build it. It resolves nothing of
     * the platform and needs no buildx either: plain {@code docker build} with whatever builder the
     * daemon has is exactly right, and routing it through buildkitd would be a chicken-and-egg.
     */
    public ProcessResult buildOnHostDaemon(String tag, Path dockerfile, Path context,
                                           Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.build(BIN, dockerfile.toString(), tag,
                context.toString())).timeout(BUILD_TIMEOUT), out);
    }

    /**
     * <b>The buildkitd container, made on the first build of a run and left standing at the end of
     * it.</b>
     * <p>
     * It is host-network because the buildctl client above reaches the daemon on the host's
     * loopback, and because a build's {@code RUN} and {@code ADD} reach the internet through the
     * host's own network — upstream base layers, Maven Central and nodejs.org. Nothing of this
     * platform is reached over the network by a seed build: its own jars and the musl toolchain
     * arrive as named contexts (see {@link #buildFromStdin(String, String, Path, List, Map,
     * Consumer)}). {@code --privileged} is what BuildKit's own
     * container needs to run builds; the memory and cpu bounds are the ones the buildx driver-opts
     * carried, spelled as docker run flags now that there is no driver to hold them.
     * <p>
     * <b>Rerun-safe like every other phase.</b> A container of this name that is already running is
     * adopted — on an older host it may be the retired container orchestrator's own, re-ensured
     * onto qits-net, and it answers the same address — and a stopped one is started rather than
     * replaced, because
     * its state volume is the cache.
     */
    private synchronized ProcessResult ensureBuildkitd(Consumer<String> out) {
        if (buildkitdReady) {
            return new ProcessResult(0, List.of(), List.of(), false, false);
        }
        // EVERY BUILDX BUILDER THIS PROGRAM EVER MADE, on the first build of the run. The builder
        // name was bumped whenever a driver-opt changed — buildx keeps the options a builder was
        // created with and reuses an existing one as it stands — and each bump left its
        // predecessor's container and its multi-gigabyte state volume behind, referenced by nothing
        // and swept by nobody. Nothing creates one any more, so the sweep now takes them all.
        for (String stale : staleBuilders(builderRows(), "")) {
            log(out, "  removing the legacy buildx builder " + stale
                    + " — the bootstrap builds through " + BUILDKITD + " now");
            removeBuilder(stale, out);
        }
        ProcessResult ready;
        if (containerExists(BUILDKITD)) {
            if (runningNames().contains(BUILDKITD)) {
                log(out, "  " + BUILDKITD + " is already running — adopted");
                ready = new ProcessResult(0, List.of(), List.of(), false, false);
            } else {
                log(out, "  starting the existing " + BUILDKITD + " and its warm cache");
                ready = runner.run(Cmd.of(DockerArgv.start(BIN, BUILDKITD)), out);
            }
        } else {
            ensureVolume(BUILDKIT_STATE_VOLUME, out);
            ready = runner.run(Cmd.of(argv(HostRunSpec.detached(BUILDKITD, BUILDKIT_IMAGE)
                    .privileged()
                    .network("host")
                    .restart("unless-stopped")
                    // So the kernel takes buildkitd before it takes a platform service.
                    .oomScoreAdj(500)
                    .memory("9g").cpuQuota(400000).cpusetCpus("0-3")
                    .volume(BUILDKIT_STATE_VOLUME + ":/var/lib/buildkit")
                    // The image entrypoints to buildkitd, so these ride as its arguments.
                    // --oci-worker-net=host puts every RUN in the container's own network
                    // namespace — the machine's, since this container is host-net — because the
                    // default sandbox namespace has no DNS and no route anywhere: a seed build's
                    // RUN that resolves Maven Central would die on name resolution before its
                    // first request. Measured on the platform's first converted release run
                    // (there against the qits-net namespace; the failure mode is the worker's, not
                    // the network's).
                    // The default unix socket rides beside the tcp listen: a gc sweep prunes
                    // this cache with `docker exec buildctl`, which knows no tcp address —
                    // measured missing on the platform builder's first live dry-run.
                    .args("--addr", "unix:///run/buildkit/buildkitd.sock",
                            "--addr", BUILDKIT_LISTEN, "--oci-worker-net=host")
                    .build())), out);
        }
        buildkitdReady = ready.ok();
        return ready;
    }

    private Path scratchRoot() throws IOException {
        return Files.createDirectories(buildScratch);
    }

    /** Best effort: a scratch directory left behind is untidy, never a failed build. */
    private static void deleteTree(Path dir) {
        if (dir == null) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    // Left behind, and said nothing: see above.
                }
            });
        } catch (IOException e) {
            // Same.
        }
    }

    /** What a failure this program decided itself looks like, in the shape a command's would. */
    private static ProcessResult failed(String message) {
        return new ProcessResult(1, List.of(message), List.of(message), false, false);
    }

    private static void log(Consumer<String> out, String line) {
        if (out != null) {
            out.accept(line);
        }
    }

    /**
     * {@code docker buildx ls}, RAW: builder rows and the node rows under them, with the leading
     * whitespace kept. It deliberately does not go through {@link #lines}, which trims — and the
     * indent is half of what tells a node from a builder. See {@link #staleBuilders}.
     */
    public List<String> builderRows() {
        ProcessResult result = runner.run(Cmd.of(DockerArgv.buildxLs(BIN)), null);
        if (!result.ok()) {
            return List.of();
        }
        List<String> rows = new ArrayList<>();
        for (String line : result.captured()) {
            if (!line.isBlank() && !line.startsWith("$ ")) {
                rows.add(line);
            }
        }
        return rows;
    }

    /**
     * <b>The builders this program left behind, out of {@code docker buildx ls}' own table.</b>
     * <p>
     * That table interleaves two kinds of row: a BUILDER at column zero, then its nodes indented
     * under {@code \_}. A docker-container builder names its node after itself with an index
     * appended — {@code qits-bootstrap-builder-v5} has the node {@code qits-bootstrap-builder-v50}
     * — so a sweep that read every row would ask buildx to remove a node as if it were a builder.
     * A node row is marked twice over, and BOTH are checked because either one alone has been
     * wrong here: it is indented, and its first token is {@code \_}. The indent is the natural
     * test and it does not survive a caller that trimmed — which is exactly what this class's own
     * {@code lines} helper does to every other command's output.
     * <p>
     * Only names under {@link #BUILDER_PREFIX} are ours. {@code current} is what to leave alone,
     * and it is EMPTY at every caller now: nothing creates a buildx builder any more, so every one
     * of ours that is still on a host is a leftover of the buildx era.
     */
    public static List<String> staleBuilders(List<String> rows, String current) {
        List<String> stale = new ArrayList<>();
        for (String row : rows) {
            if (row.isBlank() || Character.isWhitespace(row.charAt(0))
                    || row.trim().startsWith("\\_")) {
                continue;
            }
            String name = row.trim().split("\\s+")[0];
            if (name.endsWith("*")) {
                name = name.substring(0, name.length() - 1);
            }
            if (name.startsWith(BUILDER_PREFIX) && !name.equals(current) && !stale.contains(name)) {
                stale.add(name);
            }
        }
        return List.copyOf(stale);
    }

    /**
     * Removes a builder, ITS CONTAINER AND ITS STATE VOLUME — which is the whole point: the volume
     * is where the multi-gigabyte cache lives, and {@code buildx rm} is the only command that knows
     * the name it was given ({@code buildx_buildkit_<builder>0_state}).
     */
    public ProcessResult removeBuilder(String name, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.buildxRm(BIN, name)), out);
    }

    /**
     * <b>A removal that found nothing is a removal that succeeded.</b> A run that never built, or a
     * second run of this phase, has no builder to remove, and buildx says so on the error stream
     * rather than with a status of its own.
     */
    public static boolean alreadyGone(ProcessResult result) {
        String said = result.tailText(5).toLowerCase();
        return said.contains("no builder") || said.contains("not found")
                || said.contains("no such");
    }

    /** The volumes no container holds — the only ones this program will consider removing. */
    public List<String> danglingVolumes() {
        return lines(runner.run(Cmd.of(DockerArgv.volumeLsDanglingShort(BIN)), null));
    }

    public ProcessResult removeVolume(String name, Consumer<String> out) {
        return runner.run(Cmd.of(DockerArgv.volumeRm(BIN, name)), out);
    }

    private static List<String> lines(ProcessResult result) {
        // A COMMAND THAT FAILED LISTED NOTHING. Docker writes its refusal on the same stream the
        // runner captures, so without this a `service ls` on a daemon in no swarm answers one
        // "name" reading "This node is not a swarm manager" — and a sweep would try to remove it.
        if (!result.ok()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String line : result.captured()) {
            if (!line.isBlank() && !line.startsWith("$ ")) {
                out.add(line.trim());
            }
        }
        return out;
    }
}

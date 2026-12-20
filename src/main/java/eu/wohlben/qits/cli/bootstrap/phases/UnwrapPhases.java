package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.config.WrapperDir;
import eu.wohlben.qits.cli.bootstrap.engine.Phase;
import eu.wohlben.qits.cli.bootstrap.host.HostLauncher;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseContext;
import eu.wohlben.qits.cli.bootstrap.platform.Docker;
import eu.wohlben.qits.cli.bootstrap.proc.Cmd;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Unwrap: take the platform off this machine again.
 * <p>
 * What is "qits-marked" is what the platform actually marks — the deployer's own container labels,
 * the seed's stack namespace and the compose project before it, the {@code qits-} name prefixes and
 * the images published under {@code qits/} or the local registry host. There is no single unified
 * label to sweep by, and inventing one here would only be true of the containers this program
 * removed.
 * <p>
 * <b>Services before containers.</b> The seed is a swarm stack, so removing a container removes
 * nothing: swarm starts another one. Every sweep that took a container has a sibling that takes a
 * service, and the service goes first.
 * <p>
 * <b>Two label namespaces, both forever.</b> {@code qits.deployments.*} is what
 * qits-deployments writes; {@code qits.cd.*} is what the retired qits-cd wrote. Unwrap is how a
 * pre-v3 platform is taken off a machine, and a machine that has not been bootstrapped since the
 * merge-back carries only the old labels — so the old patterns stay, and dropping them would leave
 * containers running that this command reported as removed.
 * <p>
 * <b>Two container-name shapes too, for the same reason.</b> Every container the platform ever
 * started used to begin {@code qits-}. Since 2026-08-08 an environment service is named after its
 * wire alias — {@code prod-qits-ci}, {@code prod-qits-workspaces} — which begins with the environment
 * name instead. So the sweep asks for {@code qits-} at the START or {@code -qits-} ANYWHERE, which
 * covers both shapes and every environment name, not only the one this run is configured with. A
 * name is added here; none is ever taken away.
 * <p>
 * Volumes are the one guarded decision: they hold the platform's databases, and since the byte plane
 * moved into postgres that is every blob on this machine too — the registry's packages, the caches
 * and the git host's repositories all live in the postgres volume now. They stay unless
 * {@code --with-volumes} says otherwise.
 * <p>
 * <b>Nothing here names a volume, and that is what makes a retired one harmless.</b> The sweeps
 * match {@code qits-*-data} rather than a list, so a volume a service stopped mounting is simply not
 * there to remove, and a volumes-kept run counts what stands rather than what it expected.
 * <p>
 * <b>{@code --with-data-volumes} is the middle answer, and it exists for the re-bootstrap.</b>
 * Moving a service onto another database starts that service's data, and only that, from nothing,
 * so the data volumes go. There is no config volume to keep any more: {@code qits-deployments-config},
 * {@code qits-system-config} and the retired container orchestrator's held only the seed pullers'
 * docker {@code config.json}, and each of those services wrote its own under
 * {@code /tmp/qits-docker} from its {@code QITS_RESOURCE_IDP_CLIENT_ID}/{@code _SECRET} pair at boot
 * (qits-2266) — so a leftover one on an old host holds nothing and is ordinary removable platform
 * state, taken by {@code --with-data-volumes} like any other data volume and by {@code --with-volumes}
 * like any other platform volume. Keep-patterns are therefore
 * checked FIRST and win, and a volume matching neither set is kept — a sweep that guesses about a
 * volume it has never heard of is how someone's data goes.
 * <p>
 * <b>A CACHE is not data either.</b> {@code qits-maven-cache} holds third-party jars pulled from
 * Maven Central, which belong to nobody here and are the same bytes after any reset. It is kept by
 * {@code --with-data-volumes} and removed by {@code --with-volumes}: the middle answer is about
 * this platform's state, the full one is about this machine.
 */
public class UnwrapPhases {

    /**
     * Kept whatever else matches, and checked before anything is deleted.
     * <p>
     * <b>{@code qits-maven-cache} is here because it is not this platform's data.</b> It holds
     * third-party jars the bootstrap's own maven containers downloaded from Maven Central, and a
     * database reset is no reason to fetch the dependency world again — four cold runs in one
     * evening is what got this host throttled and killed a bootstrap on a 502. Naming it rather
     * than letting it fall between the two patterns: it is a volume this program creates, so what
     * happens to it is a decision, and it stays one if someone widens {@link #DATA}.
     */
    private static final List<String> KEEP = List.of("qits-maven-cache");

    /**
     * Deleted by {@code --with-data-volumes}. {@code qits-maven-seed} is the temporary Maven
     * repository the first-boot dependency cycle is broken with — rebuilt by the next bootstrap,
     * so it is data in every sense that matters here. {@code qits-npm-seed} is its npm twin: the
     * {@code @qits} tarballs and client bundles phase 1 built (qits-889), and {@code qits-oci-seed}
     * its image twin: the platform-built bases phase 1 exported as OCI layouts for the builds that
     * start from them. The cache above is their opposite: qits bytes that this platform published
     * against third-party bytes that it did not. {@code qits-*-config} is a fourth, different kind
     * of removable: not rebuilt data but dead weight — the three seed pullers' docker
     * {@code config.json} volumes this program no longer writes (qits-2266), left behind only on a
     * host bootstrapped before the change.
     */
    private static final List<String> DATA = List.of("qits-*-data", "qits-*-config",
            "qits-maven-seed", "qits-npm-seed", "qits-oci-seed");

    private final Boot boot;
    private final boolean withVolumes;
    private final boolean withDataVolumes;
    private final boolean dryRun;

    public UnwrapPhases(Boot boot, boolean withVolumes, boolean withDataVolumes, boolean dryRun) {
        this.boot = boot;
        this.withVolumes = withVolumes;
        this.withDataVolumes = withDataVolumes;
        this.dryRun = dryRun;
    }

    public List<Phase> build() {
        List<Phase> phases = new ArrayList<>();
        phases.add(stackDown());
        phases.add(composeDown());
        phases.add(services());
        phases.add(containers());
        if (withVolumes) {
            phases.add(volumes());
        } else if (withDataVolumes) {
            phases.add(dataVolumes());
        } else {
            phases.add(volumesKept());
        }
        phases.add(selfDetach());
        phases.add(networks());
        phases.add(images());
        return List.copyOf(phases);
    }

    /** The seed stack, through swarm, so its own bookkeeping goes with it. */
    private Phase stackDown() {
        return new Phase("stack-rm", "remove the seed stack", ctx -> {
            if (dryRun) {
                ctx.log("  would run: docker stack rm " + Docker.STACK);
                return;
            }
            ProcessResult result = boot.docker.stackRm(Docker.STACK, ctx::log);
            // "Nothing found in stack: qits" is the ordinary answer on a machine that never ran
            // one, and it is not a failure — a pre-stack platform is exactly what the phase below
            // is for. Anything else is worth the operator's eyes, and the sweeps after this one
            // still run: what stack rm misses, the label and name sweeps take.
            if (!result.ok()) {
                ctx.warn("docker stack rm " + Docker.STACK + ": " + result.tailText(1));
            }
        });
    }

    /**
     * The compose-era seed stack, which is what a platform bootstrapped before the swarm cutover
     * has. Patterns are added here and never taken away: a machine still carrying that platform is
     * the whole reason unwrap exists.
     */
    private Phase composeDown() {
        return new Phase("compose-down", "stop a pre-swarm compose seed stack", ctx -> {
            WrapperDir.Resolved wrapper =
                    WrapperDir.resolve(boot.config.wrapperDir(), Path.of("").toAbsolutePath());
            ctx.log("  wrapper: " + wrapper.path() + "  (" + wrapper.how() + ")");
            Path compose = wrapper.path().resolve("docker-compose.qits.yml");
            if (!Files.isRegularFile(compose)) {
                ctx.skip("no generated compose file at " + compose);
            }
            if (dryRun) {
                ctx.log("  would run: docker compose -p qits -f " + compose + " down");
                return;
            }
            boot.docker.composeDown("qits", compose, Duration.ofMinutes(10), ctx::log);
        });
    }

    /**
     * <b>Swarm services, and the sweep below cannot reach them.</b> Removing a task's container is
     * not removing anything: swarm starts another one, and the container sweep would report a
     * platform it left running. So services go first and by their own vocabulary.
     * <p>
     * Three ways in, for the same reason the container sweep has three: the seed stack's own
     * namespace label, the deployer's two label namespaces — which is what a service created by a
     * swarm deployment driver carries — and the name shapes this platform uses, {@code qits-…} at
     * the start, {@code -qits-} anywhere and the {@code qits_} a stack prefixes its own with.
     */
    private Phase services() {
        return new Phase("services", "remove the platform's swarm services", ctx -> {
            Set<String> names = new LinkedHashSet<>();
            for (String namespace : List.of("qits.platform.deployments", "qits.cd")) {
                names.addAll(boot.docker.serviceNames("label=" + namespace + ".environment"));
                names.addAll(boot.docker.serviceNames("label=" + namespace + ".app-name"));
                names.addAll(boot.docker.serviceNames("label=" + namespace + ".target"));
            }
            names.addAll(boot.docker.serviceNames(
                    "label=com.docker.stack.namespace=" + Docker.STACK));
            names.addAll(boot.docker.serviceNames().stream()
                    .filter(UnwrapPhases::isPlatformName).toList());
            names.removeIf(String::isBlank);
            if (names.isEmpty()) {
                // Also what a daemon in no swarm answers, which is a machine with no services on it.
                ctx.skip("no qits services");
            }
            ctx.log("  " + names.size() + " service(s)");
            remove(ctx, new ArrayList<>(names),
                    name -> SwarmArgv.serviceRmReferences(Docker.BIN, List.of(name)));
            ctx.note(done(names.size()));
        });
    }

    /** Everything either deployer deployed, plus anything left of the compose project. */
    private Phase containers() {
        return new Phase("containers", "remove the platform's containers", ctx -> {
            Set<String> ids = new LinkedHashSet<>();
            for (String namespace : List.of("qits.platform.deployments", "qits.cd")) {
                ids.addAll(byFilter("label=" + namespace + ".environment"));
                ids.addAll(byFilter("label=" + namespace + ".app-name"));
                ids.addAll(byFilter("label=" + namespace + ".target"));
            }
            ids.addAll(byFilter("label=com.docker.compose.project=qits"));
            ids.addAll(byFilter("label=qits.bootstrap.temporary=true"));
            ids.addAll(namedQits());
            // NOT THIS ONE. The CLI runs as a container called qits-bootstrap-cli, which the sweep
            // above matches like any other — and removing it is `docker rm -f` on the process doing
            // the removing. unwrap would die here, leaving the networks, the images and every phase
            // after this one undone, and the failure would read as the daemon going away.
            //
            // Excluded rather than named out of the pattern: the pattern is what a machine's qits
            // containers look like and must keep matching, and the exclusion holds for whatever
            // name this container was started under, including one a person chose.
            String self = boot.docker.selfContainerName();
            if (self != null && ids.remove(self)) {
                ctx.log("  keeping " + self + ", which is this run");
            }
            if (ids.remove(HostLauncher.SUPERVISOR)) {
                ctx.log("  keeping " + HostLauncher.SUPERVISOR
                        + ", which serves this run's progress");
            }
            if (ids.isEmpty()) {
                ctx.skip("no qits containers");
            }
            ctx.log("  " + ids.size() + " container(s)");
            remove(ctx, new ArrayList<>(ids), id -> DockerArgv.rm(Docker.BIN, List.of(id)));
            ctx.note(done(ids.size()));
        });
    }

    private Phase volumes() {
        return new Phase("volumes", "remove the qits-* volumes (ALL local state)", ctx -> {
            List<String> names = volumeNames();
            if (names.isEmpty()) {
                ctx.skip("no qits-* volumes");
            }
            ctx.log("  " + String.join(", ", names));
            remove(ctx, names, name -> DockerArgv.volumeRm(Docker.BIN, name));
            ctx.note(done(names.size()));
        });
    }

    /**
     * The re-bootstrap's sweep: a service's data goes, and so does the dead {@code qits-*-config}
     * weight left by an old host — only {@code qits-maven-cache} stays.
     * <p>
     * Both name lists are printed in full. This is the toggle a person reaches for when they are
     * about to lose data on purpose, and the only way to check the sweep agreed with them is to
     * read what it kept beside what it removed.
     */
    private Phase dataVolumes() {
        return new Phase("volumes-data",
                "remove the qits-*-data and qits-*-config volumes, keep the maven cache", ctx -> {
            List<String> all = volumeNames();
            List<String> kept = all.stream().filter(name -> !isData(name)).toList();
            List<String> going = all.stream().filter(UnwrapPhases::isData).toList();
            ctx.log("  keeping " + kept.size() + ": "
                    + (kept.isEmpty() ? "nothing" : String.join(", ", kept)));
            if (going.isEmpty()) {
                ctx.skip("no data volumes; " + kept.size() + " kept");
            }
            ctx.log("  removing " + going.size() + ": " + String.join(", ", going));
            remove(ctx, going, name -> DockerArgv.volumeRm(Docker.BIN, name));
            ctx.note(done(going.size()) + ", " + kept.size() + " kept");
        });
    }

    /**
     * Data, and therefore removable — but only after the keep list has had its say. A volume that
     * matches neither list is kept: this program did not create it and does not know what it is.
     */
    static boolean isData(String name) {
        if (KEEP.stream().anyMatch(pattern -> matches(pattern, name))) {
            return false;
        }
        return DATA.stream().anyMatch(pattern -> matches(pattern, name));
    }

    /** A pattern is a literal with one optional {@code *}, which is all these names need. */
    private static boolean matches(String pattern, String name) {
        int star = pattern.indexOf('*');
        if (star < 0) {
            return name.equals(pattern);
        }
        String head = pattern.substring(0, star);
        String tail = pattern.substring(star + 1);
        return name.length() >= head.length() + tail.length()
                && name.startsWith(head) && name.endsWith(tail);
    }

    private List<String> volumeNames() {
        return boot.docker.volumeNames()
                .captured().stream().map(String::trim)
                .filter(UnwrapPhases::isPlatformVolume).toList();
    }

    /**
     * What {@code --with-volumes} takes: every volume the platform named, the keep list included.
     * The full teardown asks no questions — {@link #isData} is the middle answer's test and this
     * one is the total one, so a volume kept by {@code --with-data-volumes} still goes here.
     */
    static boolean isPlatformVolume(String name) {
        return name.startsWith("qits-");
    }

    private Phase volumesKept() {
        return new Phase("volumes-kept", "keep the qits-* volumes", ctx -> {
            List<String> names = volumeNames();
            ctx.log("  " + names.size() + " volume(s) kept: databases (every blob included — the"
                    + " registry, the caches and the git host), and the maven download cache");
            ctx.log("  add --with-data-volumes to reset the databases and keep the maven cache");
            ctx.log("  add --with-volumes for the full clean slate");
            ctx.note(names.size() + " kept");
        });
    }

    /**
     * <b>An attached container is an endpoint, and docker refuses to remove a network that has
     * one.</b> This CLI runs as a container and joins qits-net to reach the platform's addresses at
     * all, so without this the phase below would fail on the single endpoint this program put
     * there itself. It is qits-deployments' own order when it deletes an environment: disconnect
     * the services, then remove the networks.
     * <p>
     * Every platform network this container is on, by the same name test the removal uses — the
     * two cannot drift apart. On none of them it skips, which is what a run started with no
     * {@code --network} looks like.
     */
    private Phase selfDetach() {
        return new Phase("self-detach", "leave the platform's networks", ctx -> {
            String self = boot.docker.selfName();
            List<String> occupants = new ArrayList<>();
            if (self != null && boot.docker.containerExists(self)) occupants.add(self);
            if (boot.docker.containerExists(HostLauncher.SUPERVISOR)) {
                occupants.add(HostLauncher.SUPERVISOR);
            }
            List<String> attached = occupants.stream()
                    .flatMap(container -> boot.docker.networksOf(container).stream()
                            .filter(UnwrapPhases::isPlatformNetwork)
                            .map(network -> container + "|" + network))
                    .toList();
            if (attached.isEmpty()) {
                ctx.skip("this run is on none of the platform's networks");
            }
            ctx.log("  " + attached.size() + " bootstrap endpoint(s) to detach");
            int left = 0;
            for (String endpoint : attached) {
                String[] pair = endpoint.split("\\|", 2);
                String container = pair[0];
                String network = pair[1];
                if (dryRun) {
                    ctx.log("  would disconnect " + container + " from " + network);
                    continue;
                }
                ProcessResult result = boot.docker.run(Cmd.of(
                        DockerArgv.networkDisconnect(Docker.BIN, network, container))
                        .timeout(Duration.ofMinutes(1)), null);
                if (result.ok()) {
                    left++;
                    ctx.log("  disconnected " + container + " from " + network);
                } else {
                    ctx.warn(container + " is still on " + network + ", which cannot be removed: "
                            + result.tailText(1));
                }
            }
            ctx.note(dryRun ? attached.size() + " would go" : left + " left");
        });
    }

    /**
     * qits-net is the shared legacy network; qits-platform is where platform services run;
     * qits-env-&lt;env&gt; is an environment's bundle and qits-env-&lt;env&gt;-&lt;app&gt; one
     * service's own network; qits_* is what a compose project would have named.
     */
    private static boolean isPlatformNetwork(String name) {
        return name.equals("qits-net") || name.equals("qits-platform")
                || name.startsWith("qits-env-") || name.startsWith("qits_");
    }

    private Phase networks() {
        return new Phase("networks", "remove the platform's networks", ctx -> {
            Set<String> names = new LinkedHashSet<>();
            for (String line : boot.docker.networkNames(List.of()).captured()) {
                String name = line.trim();
                if (isPlatformNetwork(name)) {
                    names.add(name);
                }
            }
            for (String label : List.of("qits.platform.deployments.network", "qits.cd.network")) {
                for (String line : boot.docker.networkNames(List.of("label=" + label))
                        .captured()) {
                    names.add(line.trim());
                }
            }
            names.removeIf(String::isBlank);
            if (names.isEmpty()) {
                ctx.skip("no qits networks");
            }
            ctx.log("  " + String.join(", ", names));
            remove(ctx, new ArrayList<>(names), NETWORK_ATTEMPTS,
                    name -> DockerArgv.networkRm(Docker.BIN, name));
            ctx.note(done(names.size()));
        });
    }

    /**
     * The platform's own images: qits/* and everything published to this platform's registry, under
     * every name the registry has ever answered to.
     * <p>
     * <b>Four spellings, and a pattern is added here rather than replaced</b> — the same rule the
     * container and network sweeps follow. A machine carries images from whichever topology it was
     * last bootstrapped on: {@code localhost:8081/…} and {@code 127.0.0.1:8081/…} from the days
     * the store published a host port, {@code registry.<env>.localhost:<port>/…} from when
     * unify-ingress put it behind the edge under a machine name, and {@code registry.qits.<domain>/…},
     * the only name a bootstrap tags under since qits-1433. The
     * vhost test is deliberately not tied to THIS run's environment name or port: unwrap cleans a
     * machine, and the machine may carry tiers this run has never heard of.
     * <p>
     * The payload image this run is executing from is {@code qits-bootstrap:<content sha>} and
     * matches no pattern, which is why it is spelled that way rather than {@code qits/…}.
     * Docker refuses to remove an image a running container holds, so sweeping it in would end
     * every unwrap with a failure it could do nothing about — and keeping it is what makes the
     * unwrap-then-bootstrap cycle start in seconds.
     */
    private Phase images() {
        return new Phase("images", "remove the platform's images", ctx -> {
            List<String> refs = new ArrayList<>();
            for (String line : boot.docker.images("{{.Repository}}:{{.Tag}}").captured()) {
                String ref = line.trim();
                if (ref.startsWith("qits/") || isLegacyRegistryPortRef(ref)
                        || isRegistryVhostRef(ref) || isPublicRegistryRef(ref)) {
                    refs.add(ref);
                }
            }
            if (refs.isEmpty()) {
                ctx.skip("no qits images");
            }
            ctx.log("  " + refs.size() + " image(s)");
            remove(ctx, refs, ref -> DockerArgv.rmiForce(Docker.BIN, List.of(ref)));
            ctx.note(done(refs.size()));
        });
    }

    /**
     * The registry's old host port, as a literal. Nothing publishes it and no knob names it any
     * more, so the sweep matches the number the store published by default: a machine carrying
     * images from a run that moved it is rare enough to clean by hand.
     */
    static final String LEGACY_REGISTRY_PORT = "8081";

    /** {@code localhost:8081/…} or {@code 127.0.0.1:8081/…}: see {@link #images()}. */
    static boolean isLegacyRegistryPortRef(String ref) {
        return ref.startsWith("localhost:" + LEGACY_REGISTRY_PORT + "/")
                || ref.startsWith("127.0.0.1:" + LEGACY_REGISTRY_PORT + "/");
    }

    /**
     * An image this platform's registry served under its edge name:
     * {@code registry.<env>.localhost[:<port>]/…}.
     * <p>
     * Any tier and any port, for the reason {@link #isPlatformName} takes any environment: what
     * unwrap sweeps is a MACHINE, and the names on it were written by whatever bootstrapped it.
     * Only the {@code registry.} prefix and the {@code .localhost} label are fixed, because they
     * are what the edge routes on.
     */
    /**
     * An image tagged under the registry's PUBLIC name, {@code registry.qits.<domain>/…} — the one
     * name a bootstrap tags and pushes under since qits-1433. Any domain, for the same reason the
     * vhost test takes any tier: unwrap cleans a machine.
     */
    static boolean isPublicRegistryRef(String ref) {
        int slash = ref.indexOf('/');
        return slash > 0 && ref.substring(0, slash).startsWith("registry.qits.");
    }

    static boolean isRegistryVhostRef(String ref) {
        int slash = ref.indexOf('/');
        if (slash < 0 || !ref.startsWith("registry.")) {
            return false;
        }
        String host = ref.substring(0, slash);
        int colon = host.indexOf(':');
        return (colon < 0 ? host : host.substring(0, colon)).endsWith(".localhost");
    }

    /** Names rather than ids, so the same container found by two filters is one entry. */
    private List<String> byFilter(String filter) {
        return boot.docker.psAll(List.of(filter), "{{.Names}}")
                .captured().stream().map(String::trim).filter(name -> !name.isBlank()).toList();
    }

    /**
     * Containers the platform named, in both shapes: {@code qits-…} (the seed's platform services,
     * every {@code qits-pd-…} deployment, the retired {@code qits-cd-…} ones, the bootstrap's own
     * scratch containers) and {@code <env>-qits-…} (a seed environment service, whatever the
     * environment is called). The second test is deliberately not tied to the configured
     * environment name: unwrap cleans a machine, and the machine may carry tiers this run has
     * never heard of.
     */
    private List<String> namedQits() {
        return boot.docker.allNames().stream().filter(UnwrapPhases::isPlatformName).toList();
    }

    /**
     * A name this platform gave something. Three shapes, and each is here because a machine can
     * still be carrying it: {@code qits-…} (the seed's platform services, every {@code qits-pd-…}
     * deployment, the retired {@code qits-cd-…} ones, this program's scratch containers),
     * {@code <env>-qits-…} (a seed environment service, whatever the environment is called) and
     * {@code qits_…} (what a stack or a compose project prefixes its own with).
     */
    static boolean isPlatformName(String name) {
        return name.startsWith("qits-") || name.contains("-qits-") || name.startsWith("qits_");
    }

    private String done(int count) {
        return dryRun ? count + " would go" : count + " removed";
    }

    /**
     * <b>An overlay lets its endpoints go a moment after the containers do.</b> Measured: a network
     * is removable about a second after the stack is down, and until then {@code network rm} answers
     * "has active endpoints". So the network sweep asks a few times over a short window rather than
     * reporting a failure that a person would only repeat by hand. Every attempt is a line.
     */
    static final int NETWORK_ATTEMPTS = 6;

    static final Duration NETWORK_PAUSE = Duration.ofMillis(500);

    /** Retries while the answer is a failure, up to {@code attempts} times, pausing between. */
    static ProcessResult retrying(Supplier<ProcessResult> attempt, int attempts, Runnable pause) {
        ProcessResult result = attempt.get();
        for (int left = attempts - 1; left > 0 && !result.ok(); left--) {
            pause.run();
            result = attempt.get();
        }
        return result;
    }

    /** Removal is best effort per item: one stubborn object must not hide the rest. */
    private void remove(PhaseContext ctx, List<String> items,
                        Function<String, List<String>> command) {
        remove(ctx, items, 1, command);
    }

    /**
     * {@code command} is the library builder for one item's removal (qits-2212). The items are read
     * back off docker's own listings, and a name the builder refuses — one that would read as a
     * flag — is kept and counted, never handed to docker.
     */
    private void remove(PhaseContext ctx, List<String> items, int attempts,
                        Function<String, List<String>> command) {
        int failed = 0;
        for (String item : items) {
            if (dryRun) {
                ctx.log("  would remove " + item);
                continue;
            }
            List<String> args;
            try {
                args = command.apply(item);
            } catch (IllegalArgumentException refused) {
                failed++;
                ctx.log("  kept " + item + ": " + refused.getMessage());
                continue;
            }
            ProcessResult result = retrying(
                    () -> boot.docker.run(Cmd.of(args).timeout(Duration.ofMinutes(5)), null),
                    attempts,
                    () -> {
                        ctx.log("  " + item + " is not free yet; asking again");
                        pause();
                    });
            if (result.ok()) {
                ctx.log("  removed " + item);
            } else {
                failed++;
                ctx.log("  kept " + item + ": " + result.tailText(1));
            }
        }
        if (failed > 0) {
            ctx.warn(failed + " of " + items.size() + " could not be removed");
        }
    }

    private static void pause() {
        try {
            Thread.sleep(NETWORK_PAUSE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

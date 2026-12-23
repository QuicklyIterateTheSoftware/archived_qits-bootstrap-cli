package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.id.Ids;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Which repositories the platform is made of, and what each one is to the bootstrap. Ported from
 * the lists at the top of {@code qits-local-up.sh}, comments included: they are the reason the
 * order is what it is.
 * <p>
 * A <b>name</b> here is the deployer's APPLICATION name without the {@code qits-} prefix —
 * {@code platform-idp} is the application {@code qits-platform-idp}. The 2026-08-08 rename moved
 * the plane INTO the repository names, so a name now says which plane its service is on and nothing
 * else has to. The byte-plane split moved three of them the other way on 2026-08-10:
 * {@code artifacts}, {@code docs} (retired, qits-4628) and {@code githost} are environment
 * services and say so by carrying no plane at all.
 * <p>
 * <b>The repository is a SECOND name now, and {@link #REPOSITORIES} is where the two part
 * company.</b> A name here used to be both — the wire alias, the seed image tag and the deployer's
 * application key on one side, the git-host repository and the wrapper checkout on the other — and
 * the phase-2 renames break that in one direction only: the repository is renamed into the
 * {@code <component>-<role>} grammar while the running platform keeps every name it answers to,
 * which is what {@code deployments.yml}'s {@code application:} key exists to pin. So
 * {@link #application} derives the identity from the name unchanged, {@link #repo} answers the
 * repository, and the two differ for exactly the entries the table lists.
 */
public final class PlatformModel {

    /**
     * <b>The git host's model name: {@code githost-goservice}</b> (qits-3155). The git host is
     * qits-githost-goservice, the Go service, and it deploys as the application its repository
     * derives — {@code qits-githost-goservice}, wire alias {@code <env>-qits-githost-goservice} —
     * and serves the host {@code githost} (qits-3156). Its own
     * {@code deployments.yml} names no other application, and {@link GithostDeclaration} stops the
     * boot the day it does, so this constant and that file cannot drift apart unnoticed.
     */
    public static final String GITHOST = "githost-goservice";

    /**
     * <b>The workspaces service's model name: {@code workspaces-goservice}</b> (qits-3354). It is
     * qits-workspaces-goservice, the Go service that replaced the Java qits-workspaces-service, and
     * it deploys as the application its repository derives — {@code qits-workspaces-goservice},
     * wire alias {@code <env>-qits-workspaces-goservice} — and serves the host {@code workspaces}
     * (qits-3352). Named the way {@link #GITHOST} is.
     */
    public static final String WORKSPACES = "workspaces-goservice";

    /**
     * <b>The registry's model name: {@code artifacts-goservice}</b> (qits-3560). It is
     * qits-artifacts-goservice, the Go service that serves the host {@code registry} in place of
     * the Java qits-artifacts. It deploys as the application its repository derives —
     * {@code qits-artifacts-goservice}, wire alias {@code <env>-qits-artifacts-goservice}. Named
     * the way {@link #GITHOST} is.
     * <p>
     * The Java service is retired and left the wrapper, so the model no longer names it. The seed
     * turns the Go service's copy from it off ({@code QITS_ARTIFACTS_JAVA_ORIGIN=off}).
     */
    public static final String ARTIFACTS = "artifacts-goservice";

    /**
     * <b>The event bus's model name: {@code events-goservice}</b> (qits-3707). It is
     * qits-events-goservice, the Go service that replaced the retired Java qits-events-service; it
     * deploys as the application its repository derives ({@code qits-events-goservice}, wire alias
     * {@code <env>-qits-events-goservice}) and serves the host {@code events}. Named the way
     * {@link #GITHOST} and {@link #WORKSPACES} are.
     */
    public static final String EVENTS = "events-goservice";

    /**
     * <b>The outbound gateway's model name: {@code egress-goservice}</b> (qits-3709). It is
     * qits-egress-goservice, the Go service that replaced the retired Java qits-egress-service; it
     * deploys as the application its repository derives ({@code qits-egress-goservice}, wire alias
     * {@code <env>-qits-egress-goservice}) and serves the host {@code egress}. Named the way
     * {@link #GITHOST}, {@link #WORKSPACES} and {@link #EVENTS} are.
     */
    public static final String EGRESS = "egress-goservice";

    /**
     * <b>The certificates service's model name: {@code certificates-goservice}</b> (qits-3708). It
     * is qits-certificates-goservice, the Go service that replaced the retired Java
     * qits-certificates-service; it deploys as {@code qits-certificates-goservice}, carries the
     * network alias {@code <env>-qits-certificates} for 8443 callers, and serves the host
     * {@code certificates}.
     */
    public static final String CERTIFICATES = "certificates-goservice";

    /**
     * <b>The dependency-maintenance service's model name: {@code maintenance-goservice}</b>
     * (qits-4039). It is qits-maintenance-goservice, the Go service that replaced the retired Java
     * qits-maintenance-service; it deploys as {@code qits-maintenance-goservice} (wire alias
     * {@code <env>-qits-maintenance-goservice}) and serves the host {@code maintenance}.
     */
    public static final String MAINTENANCE = "maintenance-goservice";

    /**
     * <b>The technical-processes orchestrator's model name: {@code orchestrator-goservice}</b>
     * (qits-4212). It is qits-orchestrator-goservice, the Go service that replaced the retired Java
     * qits-orchestrator-service; it deploys as {@code qits-orchestrator-goservice} (wire alias
     * {@code <env>-qits-orchestrator-goservice}) and serves the host {@code orchestrator}.
     */
    public static final String ORCHESTRATOR = "orchestrator-goservice";

    /** qits-release, the release flow the train opens its requests at (qits-4061). */
    public static final String RELEASE = "release";

    /**
     * <b>The projects service's model name: {@code projects-goservice}</b> (qits-3398). It is
     * qits-projects-goservice, the Go service that replaced the retired Java
     * qits-projects-service; it deploys as the application its repository derives
     * ({@code qits-projects-goservice}, wire alias {@code <env>-qits-projects-goservice}) and serves
     * the host {@code projects}. Named the way {@link #GITHOST} and {@link #EVENTS} are.
     */
    public static final String PROJECTS = "projects-goservice";

    /**
     * <b>The unified workspace and project agent daemon's model name: {@code workspace-godaemon}</b>
     * (qits-4214). It is qits-workspace-godaemon, the Go daemon that replaced the retired Java
     * qits-workspace-daemon and qits-projects-daemon; it publishes {@code qits/workspace}.
     */
    public static final String WORKSPACE_DAEMON = "workspace-godaemon";

    /**
     * <b>The network-access service's model name: {@code network-access-goservice}</b> (qits-4248).
     * It is qits-network-access-goservice, the Go service that replaced the retired Java
     * qits-network-access-service; it deploys as the application its repository derives
     * ({@code qits-network-access-goservice}, wire alias {@code <env>-qits-network-access-goservice})
     * and serves the host {@code network-access}.
     */
    public static final String NETWORK_ACCESS = "network-access-goservice";

    /**
     * <b>The deployments service's model name: {@code deployments-goservice}</b> (qits-4273,
     * qits-4281). It is qits-deployments-goservice, the Go service that replaced the retired Java
     * qits-deployments-service; it deploys as the application its repository derives
     * ({@code qits-deployments-goservice}, wire alias {@code <env>-qits-deployments-goservice})
     * and serves the host {@code deployments}.
     */
    public static final String DEPLOYMENTS = "deployments-goservice";

    /**
     * <b>The feature toggles service's model name: {@code toggles-goservice}</b> (qits-4662). It is
     * qits-toggles-goservice, the Go service that replaced the retired Java qits-toggles-service; it
     * deploys as {@code qits-toggles-goservice} (wire alias {@code <env>-qits-toggles-goservice})
     * and serves the host {@code toggles}.
     */
    public static final String TOGGLES = "toggles-goservice";

    /**
     * The seed: hand-built for the FIRST boot only. On later runs any of these already replaced by
     * a qits-deployments deployment is skipped at compose-up, and the deploy loop hands the rest
     * over.
     * <p>
     * qits-platform-idp is in here because every service that enforces machine auth is: a seed
     * service that cannot reach an issuer refuses this bootstrap's very first authenticated call.
     * qits-deployments is in here because it owns the topology AND the docker socket — nothing can
     * create the environment or deploy anything until it answers. It is one component: it replaces
     * the qits-cd and qits-serviceregistry pair the seed used to carry.
     * <p>
     * qits-platform-edge joined on 2026-08-08 and is the reason the set grew rather than moved:
     * the EDGE binds the host's only published port and projects deployment endpoints. The CLI
     * uses fixed service aliases until that projection is authoritative; a browser uses the
     * published edge port.
     * <p>
     * {@code oci-postgresql} is in here because qits-deployments refuses to boot without the
     * database it holds. It is the one member that is not a service of this platform's own making —
     * the image adds nothing to upstream postgres — and it is hand-built like the rest. Since
     * qits-4323 it names the repository and the image only: the one server that runs from them is
     * {@link #PRIVATE_POSTGRES}, hand-started by the seed. Unlike the rest it STAYS the seed service: the train never re-deploys the database,
     * because reading its spec back from qits-githost (whose storage is this database) is a circular
     * dependency that crash-loops it. It is no deploy for that reason ({@link BootOrder#SEED_HELD_RESOURCES}).
     * <p>
     * <b>qits-events joined on 2026-08-10, because it is the BUS and the bus is now the only road a
     * green build takes.</b> The direct build -&gt; deployer announcement is retired; what is left
     * is outbox -&gt; qits-events -&gt; the deployer's durable subscriber. Every hop of that
     * chain has to exist before the FIRST deploy phase, and the pipeline used to bring the bus up
     * at phase 46 — six deployables after the first one announced. A seeded bus is one more seed
     * image and one more database; the alternative is a bootstrap whose first six deployments are
     * announced into nothing.
     * <p>
     * <b>The byte plane split into three on 2026-08-10, and all three are in the seed.</b>
     * qits-artifacts is what qits-platform-artifacts was minus the caches and minus git, and it is
     * an environment service again. qits-platform-mirror holds the pull-through caches, so it is
     * where every third-party byte a build resolves comes from — a seed publish included, which is
     * why it starts before the first one. qits-githost is the git host, and the first push of the
     * boot is a push to it: nothing can be built from a repository nothing hosts.
     * <p>
     * <b>qits-projects joined on 2026-08-21, and it is in the seed because a repository has a
     * NAME.</b> It owns the projects, and {@code /git/<projectId>/<repoName>} — the one clone url
     * there is — names one of them; the registry the url resolves through is the git host's since
     * epic qits-3368. Every repository of this platform is created
     * minutes into the boot, so a qits-projects deployed sixth of seventeen meant every push of the
     * boot's first half was id-addressed, carried no name onto its event, and had to be seeded under
     * a storage id shaped like its own name for anything downstream to match it. Seeded, it answers
     * before the first push: the storage ids are minted UUIDs, each pairing is registered before its
     * bare is pushed to, and every push of the run is name-addressed — see {@link #seedStorageId}.
     * Since qits-3398 it is the Go service, qits-projects-goservice ({@link #PROJECTS}), with two
     * databases.
     * <p>
     * <b>qits-system joined on 2026-10-23 (qits-1547), and it is in the seed because a run needs a
     * TARGET.</b> Since the CI step of epic qits-1481 every CI run is a lease on a qits-system
     * target, so the first release replay of a bootstrap is the localhost target's or nobody's —
     * and the target registers with qits-system, which therefore has to be up with its database,
     * its eventstream outbox and its idp client before it. No deployer exists yet to provision any
     * of the three, so this boot does, as it does for every seed service.
     * <p>
     * <b>qits-workspaces joined on 2026-10-30 (qits-889), because phase 1 builds everything the
     * platform needs.</b> It is not called during the seed window, but the platform runs it in
     * steady state, and step two of the boot is bringing it up as it runs in steady state. Built
     * here, a bootstrap's first workspace no longer waits on a release build of the train; deployed
     * again in the train, from its release run's image, like every other seed service. Since
     * qits-3354 it is the Go service, qits-workspaces-goservice ({@link #WORKSPACES}).
     * qits-configuration joined beside it and left again with its retirement (qits-1396): the
     * deployer reads its settings store and nothing reads qits-configuration, so the boot neither
     * builds, clones nor deploys it.
     * <p>
     * <b>qits-certificates joined on 2026-11-25 (qits-2524, qits-2645), and it is in the seed so
     * that the containers the platform creates from then on can be given its trust anchors.</b> It is
     * the platform's own certificate authority: a {@code resources: idp:client} service with no
     * database, built here like every other CORE entry and seed-deployed directly after the idp —
     * every seed-deployed application that reads its trust bundle comes after it in
     * {@link #SEED_DEPLOYED}. <b>It carries no block in the generated seed STACK, and that is
     * deliberate rather than an oversight</b> ({@code ComposeTemplateTest} and {@code StackFileTest}
     * name the exception where they would otherwise walk every {@code CORE} entry): nothing the
     * compose window brings up dials anything over TLS that needs a trust anchor from it — every
     * address on {@code qits-net} is a plain wire alias, never the public edge — so there is no
     * hand-started container for the deployer to adopt. The deployer creates it fresh, through the
     * manual door, once the images are in the store, exactly the way it creates any other
     * seed-deployed application with nothing running yet.
     * <p>
     * <b>qits-network-access joined on 2026-12-06 (qits-2830), and it is in the seed so that the
     * platform host can join its own private network before anything pulls from a private
     * name.</b> From {@code seed-deploy-artifacts-goservice} on, {@code registry.qits.<domain>} answers only at
     * the deployed registry's VIP on {@code qits-private}, which the host's dockerd reaches only
     * through a {@code qits0} node tunnel — and that tunnel is handed out by qits-network-access's
     * join door. Deployed in the
     * train, it would come too late: its own first deploy is a host pull of the private registry.
     * It takes qits-certificates' exception and for the same reason: <b>no block in the seed
     * STACK</b>, because nothing in the compose window dials it. The deployer creates it fresh at
     * {@code seed-deploy-network-access}, with its two databases on the private postgres and its
     * idp client, the ordinary way {@code resources:} are provisioned.
     * <p>
     * <b>qits-gateway joined on 2026-12-07 (qits-3284, task T7.1 of qits-3259), and it is in the
     * seed so that it holds the tunnel {@code host-join} joins (UDP 47812).</b> Its own release
     * decides what it does, not this program. The private edge that held the tunnel before it is
     * retired (qits-3261). Like qits-network-access it has <b>no block in the seed
     * STACK</b>: nothing in the compose window dials it.
     * <p>
     * <b>qits-dns joined on 2026-12-07 (qits-3256, task D6), and it is in the seed because it is
     * the platform's resolver.</b> Every private service the deployer creates after it resolves
     * through its VIP, and the WireGuard peers through its tunnel view on 5300. It is also the zone's record writer
     * ({@code QITS_DNS_ZONE_MODE=write}) and no edge writes any. It too has <b>no block in the seed
     * STACK</b>: in the compose window the bootstrap itself creates the two records
     * {@code dns-records} waits for (qits-3273), and the deployed qits-dns adopts them. It writes
     * through qits-egress, so its own writes start once the train has deployed qits-egress.
     * <p>
     * <b>The registry is the Go service since qits-3560</b> ({@link #ARTIFACTS}): it holds the
     * seed's 443 and every publish of the boot goes to it. The Java qits-artifacts left the seed.
     * <p>
     * <b>qits-maintenance and qits-release joined on 2026-12-17 (qits-4061)</b>: the train opens
     * one qits-release request per repository, and a consumer's request waits until
     * qits-maintenance knows what its producers released. Both have no block in the seed STACK.
     * <p>
     * <b>qits-onboarding joined with the Go qits-system (qits-4784)</b>: declaring a target, or
     * giving it a new registration token, answers 503 until qits-onboarding has minted the token of
     * the install line. So without it this host's own target could never register. It has no block in
     * the seed STACK either.
     */
    public static final List<String> CORE = List.of(
            ARTIFACTS, GITHOST, PROJECTS,
            DEPLOYMENTS, "idp", CERTIFICATES, EVENTS, "system",
            WORKSPACES, NETWORK_ACCESS, "onboarding", "gateway", "dns", MAINTENANCE, RELEASE,
            "oci-postgresql");

    /**
     * <b>The {@link #CORE} entries with no block in the generated seed STACK</b>: built here and
     * seed-deployed, but never hand-started, because nothing in the compose window dials them. The
     * deployer creates each fresh at its {@code seed-deploy-} phase. qits-certificates was the first
     * (qits-2524, qits-2645), qits-network-access the second (qits-2830), qits-gateway the third
     * (qits-3284), qits-dns the fourth (qits-3256), qits-maintenance and qits-release the fifth and
     * sixth (qits-4061), qits-onboarding the seventh (qits-4784); see {@link #CORE}.
     * <p>
     * <b>A member with no release yet is passed by</b>: its seed image is not built
     * ({@code SeedPhases.seedImage}), and its seed deploy has no version to hand over. Nothing else
     * reads its image, and a repository that has never released may hold no Dockerfile at all.
     */
    public static final java.util.Set<String> SEED_DEPLOY_ONLY =
            java.util.Set.of(NETWORK_ACCESS, "onboarding", "gateway", "dns", MAINTENANCE, RELEASE);

    /**
     * <b>THE REPOSITORIES PHASE 1 DOES NOT BUILD BECAUSE NOTHING THE BOOT BRINGS UP CALLS THEM
     * YET, each with the reason</b> (qits-889). Phase 1 builds everything the platform needs to
     * run in steady state; these are left to phase 4 — the release replays and the train —
     * and the summary prints this list so the gap is stated rather than discovered. Every other
     * repository the model clones is built in phase 1 ({@code SeedPhases.phaseOneBuilds}) or is in
     * {@link #NOT_BUILT}, and a test holds the three together. A frontend of a deferred service is
     * deferred with it: its bundle ships in that service's image.
     * <p>
     * The brief's six (five since qits-docs retired, qits-4628) are genuine satellites, each wanted
     * later; {@code bootstrap-javalib} joined them
     * in qits-3 on the same terms — its only consumers are a deferred service and this CLI — and
     * qits-egress and qits-toggles in qits-3320, qits-release in qits-3493. {@link #NOT_BUILT} is the
     * other half of what that coverage test found: repositories the model clones that nothing
     * built here is waiting on at all.
     */
    public static final Map<String, String> DEFERRED_TO_PHASE_4 = deferred(
            // Speech-to-text: nothing on the platform calls it at runtime.
            "stt-goservice", "speech-to-text — nothing calls it at runtime",
            // The one public host (qits-3262): no service the boot brings up claims a path on it.
            "public", "the public host — no service the boot brings up claims a path on it",
            // Telemetry's sink: every service runs without it; its address only collects.
            "observability-goservice", "the telemetry sink — every service runs without it",
            // Technical processes (the deletion run); a caller of four peers nothing calls (qits-4212).
            ORCHESTRATOR, "technical processes — a scheduled caller nothing waits on",
            // The apex browser app; no service depends on it. Its PACTS are packed in phase 1.
            "landing-app", "the apex browser app — no service depends on it (its pacts are packed)",
            // The boot-order library (qits-3): its jar reaches the store by its release replay.
            "bootstrap-javalib",
            "the boot-order library — only this CLI links it",
            // The outbound gateway (qits-3320, qits-3709): the train deploys it. Until then the bootstrap
            // writes the two records it needs (dns-records) and the seed qits-certificates orders
            // at Hetzner directly.
            "egress-goservice", "the outbound gateway — the train deploys it; until then the seed calls Hetzner directly",
            // Feature toggles (qits-3320, qits-4662): its callers, qits-orchestrator and qits-landing-app, are
            // deferred themselves.
            TOGGLES, "feature toggles — its callers qits-orchestrator and qits-landing-app are deferred");

    /**
     * <b>THE REPOSITORIES THE MODEL CLONES THAT ARE NOT DEFERRED WORK AT ALL, each with the
     * reason</b> (qits-889). {@link #DEFERRED_TO_PHASE_4} is the satellites phase 1 skips because
     * their turn is later; this is the unused entry the same coverage test found beside them (the
     * retired workspaces runner and client were two more until they left the wrapper, and the boot
     * stopped cloning them with it) — nothing ahead ever wants it built, so it is named here
     * rather than folded into the deferred list it does not belong to. The summary prints both, each under its
     * own heading, so the gap this list states is "not built (retired)" and not "deferred".
     */
    public static final Map<String, String> NOT_BUILT = deferred(
            // qits/workspace-editor: no consumer since qits-1152.
            "oci-workspace-editor", "qits/workspace-editor — no consumer since qits-1152");

    private static Map<String, String> deferred(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put(pairs[i], pairs[i + 1]);
        }
        return java.util.Collections.unmodifiableMap(map);
    }

    /**
     * <b>The seed images the deployer puts live BEFORE the first build</b> — at their real release
     * tag, through its manual door, so the platform runs as it does in steady state before this
     * host's runner is started and before the first release replay is asked for.
     * <p>
     * It is {@link #CORE} in deploy order ({@link BootOrder}), less two, and written out rather
     * than read off the derivation because the seed deploys run before the train is planned.
     * The postgres server is never deployed at all (see {@link BootOrder#SEED_HELD_RESOURCES}).
     * qits-deployments stays where it is, LAST of the
     * train: its own deployment is the self-update handoff, and nothing may follow it. No edge is
     * among them: the edges are retired (qits-3261), and each service serves its own name.
     * <p>
     * Each of them is deployed a SECOND time in the train, from the image its release run builds:
     * a seed image is the release's code built by this run rather than by the release's own run,
     * and the train is where the release image replaces it.
     * <p>
     * <b>qits-certificates sits directly after the idp</b> (qits-2524, qits-2645): it is the
     * platform's own certificate authority, and every application that hands its trust bundle to
     * the containers it creates (the deployer, workspaces, agents, projects) finds it already
     * deployed. Unlike
     * the rest it has no hand-started container in the seed stack to be adopted from: the deployer
     * creates it fresh here, the same way it would for any ordinary application with nothing
     * running yet.
     * <p>
     * <b>qits-network-access sits before qits-gateway</b> (qits-2830): its image is pulled while the
     * seed registry still serves on this host's 443, and {@code host-join}, after
     * {@code names-ready}, calls its join API to give this host its {@code qits0} tunnel. Like qits-certificates it has no
     * hand-started container to adopt: the deployer creates it fresh.
     * <p>
     * <b>qits-onboarding sits after qits-system</b> (qits-4784), which asks it for a token when
     * {@code target-localhost} declares this host's target.
     * <p>
     * <b>qits-gateway sits after qits-network-access</b> (qits-3284): it takes its peers from it,
     * and it holds UDP 47812, the tunnel {@code host-join} joins.
     * <p>
     * <b>qits-dns sits directly after qits-events</b> (qits-3256, D6): it reads its routes and
     * projects off the bus and holds an idp client. Until it has read the log to the head once, it
     * answers every name in the zone SERVFAIL; so moving it earlier would not let the services
     * before it resolve sooner.
     * <p>
     * <b>qits-maintenance and qits-release</b> (qits-4061) are listed here for their seed images
     * and records, but deployed apart: see {@link #SEED_DEPLOYED_FOR_THE_TRAIN}.
     */
    public static final List<String> SEED_DEPLOYED = List.of(
            "idp", CERTIFICATES, PROJECTS, WORKSPACES, EVENTS, "dns",
            GITHOST, "system", NETWORK_ACCESS, "onboarding", "gateway", MAINTENANCE, RELEASE,
            ARTIFACTS);

    /**
     * <b>The seed deploys the train needs, after this host's target is connected</b> (qits-4061).
     * The train releases through qits-release, which runs its steps on a target, and waits on
     * qits-maintenance, which reads the registry. So both go live after the registry's seed deploy
     * and the target, just before the train.
     */
    public static final List<String> SEED_DEPLOYED_FOR_THE_TRAIN = List.of(MAINTENANCE, RELEASE);

    /**
     * <b>The seed deploy that waits for {@code host-join}</b> (qits-3273). The seed registry
     * (qits-artifacts-goservice since qits-3560) serves {@code registry.qits.<domain>} on the
     * host's 443, and its seed deploy removes it. Until the host has joined, that 443 is the only
     * way the host's docker daemon reaches the registry; after it, the daemon reaches the deployed
     * registry through the {@code qits0} tunnel.
     */
    public static final String SEED_DEPLOYED_AFTER_HOST_JOIN = ARTIFACTS;

    /**
     * <b>There is no platform plane, and this is where it used to be listed.</b>
     *
     * <p>A service was once one of two kinds. An ENVIRONMENT service got a copy per tier and
     * answered at {@code <env>-<app>}; a PLATFORM service was one process for the whole estate and
     * answered at the bare {@code <app>}, because there was nothing to qualify it against. That
     * second kind is deleted: every service is an ordinary service in the one environment, so
     * every address is {@code <env>-<app>} and {@link #wireAlias} needs no branch.
     *
     * <p><b>What the list cost while it survived the plane it named.</b> Nine entries kept
     * answering "bare" after the plane was gone, so this program still named those seed services —
     * and still minted their idp clients — at addresses that resolve nowhere. It was invisible
     * because nothing here runs against a live platform except a bootstrap, and the last one
     * predated the cutover.
     *
     * <p><b>The client ids move with it, and that is the part to sequence.</b>
     * {@code SeedPhases.idpClients} uses {@link #wireAlias} as a client id and compares it for
     * equality against the row already in the deployer's registry, so these nine are
     * {@code qits-<app>} on a live platform and become {@code <env>-qits-<app>} here. Against a
     * COLD platform there is nothing to collide with, which is the acceptance test this change is
     * written for. Against a warm one it mints a second client beside the live row, and that is a
     * cutover to run deliberately rather than a consequence to discover.
     */

    /** The group every qits jar is published under. */
    public static final String MAVEN_GROUP_PATH = "eu/wohlben/qits";

    private PlatformModel() {
    }

    /**
     * <b>The repositories this run READS and never hosts, deploys or replays</b> — cloned by the
     * {@code sources} phase beside the platform's own ({@link RunState#platformRepos}) and named
     * nowhere else.
     * <p>
     * They exist because a seed image build resolves every qits coordinate its poms pin, test
     * scope included, out of the run's own file repository (qits-889), and some of those
     * coordinates are cut from repositories that are no part of the platform's pipeline:
     * <ul>
     *   <li>{@code qits-bootstrap-cli} and {@code qits-landing-app} are pact CONSUMERS — nine seed
     *       services pin {@code qits-bootstrap-cli-pacts-<provider>}, qits-projects and
     *       qits-system pin {@code qits-landing-app-pacts-<provider>} — so their {@code pacts/} at
     *       the pinned release is the only source of those jars;
     * </ul>
     * {@code qits-platform-access-monorepo} was the third until qits-3494. It is still a pact
     * consumer and the producer of the {@code qits} binary qits-workspace-oci pins, and phase 1 still seeds both from their pinned releases. But
     * it also deploys an application —
     * qits-platform-access-mcp-service, from its {@code deployments.yml} — and a read-only
     * repository derives no deploy, so a cold boot left the MCP service down. A train deploy
     * pushes main and the release tag to the platform git host and replays the release there, so
     * the repository is the platform's to host now, like every other deployable.
     * <p>
     * The Java git host ({@code qits-githost-service}) was read here for its golden masters until
     * every consumer pinned the Go git host's (qits-3299); it is read no more.
     * Kept out of the platform's repositories on purpose: those get a git-host repository,
     * a main push and an inventory row, and none of these is this platform's to host.
     */
    public static final List<String> READ_ONLY_REPOS =
            List.of("bootstrap-cli", "landing-app");

    /**
     * Prefix naming an archived repository (qits-3743). Archiving removes a repository from the
     * wrapper's {@code .gitmodules}, which already drops it from the bootstrap's build list; any
     * entry carrying this prefix that still sits in a wrapper checkout is skipped as
     * defense-in-depth so it is never cloned, hosted, replayed or deployed.
     */
    public static final String ARCHIVED_PREFIX = "archived_";

    /**
     * Whether a repository name (or the last segment of a submodule path) starts with
     * {@link #ARCHIVED_PREFIX} (qits-3743).
     */
    public static boolean isArchivedRepository(String name) {
        if (name == null) {
            return false;
        }
        String trimmed = name;
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int slash = trimmed.lastIndexOf('/');
        String segment = slash < 0 ? trimmed : trimmed.substring(slash + 1);
        return segment.startsWith(ARCHIVED_PREFIX);
    }

    /**
     * <b>Repositories the wrapper still declares that the boot no longer brings up</b> (qits-4264).
     * They are skipped exactly like an {@link #ARCHIVED_PREFIX archived} entry: never cloned,
     * hosted, replayed or deployed.
     * <p>
     * qits-containers-service is retired with epic qits-3745. Nothing on the platform calls it any
     * more: qits-orchestrator's gc asks every target through qits-system (qits-4263), and this
     * program neither seeds nor probes it. The wrapper drops its submodule when the service is
     * decommissioned (qits-4265); until then a boot of that wrapper would otherwise derive it as a
     * deploy of the train. Remove the entry once the wrapper no longer declares it.
     * qits-containers-javalib, the docker driver this program embeds, is not retired.
     * <p>
     * qits-toggles-service is replaced by {@link #TOGGLES} (qits-4662). While the wrapper declares
     * both, a boot would otherwise deploy both.
     * <p>
     * qits-docs-service is retired (qits-4628): {@link #ARTIFACTS} serves the docs bundles itself.
     */
    public static final java.util.Set<String> RETIRED_REPOS =
            java.util.Set.of("qits-containers-service", "qits-toggles-service",
                    "qits-docs-service");

    /**
     * Whether a repository name (or the last segment of a submodule path) is in
     * {@link #RETIRED_REPOS} (qits-4264).
     */
    public static boolean isRetiredRepository(String name) {
        if (name == null) {
            return false;
        }
        String trimmed = name;
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int slash = trimmed.lastIndexOf('/');
        return RETIRED_REPOS.contains(slash < 0 ? trimmed : trimmed.substring(slash + 1));
    }

    /**
     * Whether a wrapper submodule declaration names an archived repository — by its resolved
     * repository name, its section name, or its path's last segment (qits-3743) — or a
     * {@link #RETIRED_REPOS retired} one (qits-4264).
     */
    public static boolean isArchivedSubmodule(String entryName, String path, String repositoryName) {
        return isArchivedRepository(repositoryName)
                || isArchivedRepository(entryName)
                || isArchivedRepository(path)
                || isRetiredRepository(repositoryName)
                || isRetiredRepository(entryName)
                || isRetiredRepository(path);
    }

    /**
     * Whether a wrapper submodule repository is excluded from the bootstrap's hosted build list:
     * {@link #READ_ONLY_REPOS} (read, never hosted), {@link #isArchivedRepository archived}
     * (defense-in-depth, qits-3743) or {@link #RETIRED_REPOS retired} (qits-4264).
     */
    public static boolean isExcludedFromBuild(String repositoryName) {
        if (repositoryName == null || isArchivedRepository(repositoryName)
                || isRetiredRepository(repositoryName)) {
            return true;
        }
        for (String readOnly : READ_ONLY_REPOS) {
            if (repo(readOnly).equals(repositoryName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The model name of a repository, by its repository name — {@link #nameOf} for the pipeline's
     * and the bare name for {@link #READ_ONLY_REPOS} — or null for a name that is no qits
     * repository. Whether the run clones it is membership's question ({@link Estate#sourceRepos}).
     */
    public static String sourceNameOf(String repository) {
        String name = nameOf(repository);
        if (name != null) {
            return name;
        }
        for (String readOnly : READ_ONLY_REPOS) {
            if (repo(readOnly).equals(repository)) {
                return readOnly;
            }
        }
        return null;
    }

    /**
     * <b>The FALLBACK answer to where a repository sits in the wrapper — the archetype layout,
     * derived from the name. The wrapper's own {@code .gitmodules} is the authority</b>, read by
     * {@link GitModules} and asked first by {@link RunState#wrapperCheckout}.
     * <p>
     * <b>A name cannot say where a repository sits, and the component layout is where that stops
     * being a harmless approximation.</b> {@code components/<component>/<repo>} groups by the
     * component a repository belongs to, and that is not derivable: {@code qits-spa-ci} belongs to
     * {@code qits-ci}. So this method answers only when the wrapper declares nothing — a wrapper
     * this machine has not cloned yet, or a repository that is no submodule of it — and then it
     * names the old shape's role directory holding the repository under its CURRENT name. Since the
     * renames no wrapper on disk has that pairing, which is the point: only a machine with no
     * wrapper at all may reach this, and the {@code wrapper} phase clones one before anything is
     * built.
     * <p>
     * <b>A wrong path here used to be silent.</b> The sources phase fell back to GitHub whenever
     * the wrapper path was not a checkout, so a misspelling ignored local commits and cloned last
     * week's platform instead — and after the layout flip that would have been EVERY repository.
     * It is loud now, twice over: a directory that exists, holds something and is not a checkout
     * stops the boot, and so does a module the wrapper DECLARES whose directory holds no checkout
     * while its siblings do. An absent directory is still answered by the org URL when the wrapper
     * has no submodules initialised at all — git leaves an empty one at every gitlink of a wrapper
     * cloned without them, which is exactly what a cold start has.
     */
    public static String repoPath(String name) {
        return switch (name) {
            case "workspace-godaemon", "workspaces-runner-daemon",
                 "system-runner-daemon", "system-runner-godaemon" ->
                    "daemons/" + repo(name);
            case "oci", "oci-postgresql", "oci-workspace", "oci-workspace-editor" ->
                    "images/" + repo(name);
            // Framework glue is shared code, so the integrations sit in libs/ like any other lib —
            // and so does the byte plane's own, a library by the same test: three services consume
            // it and it is not deployed.
            case "eventstream", "containers-driver", "userflows",
                 "runner", "bootstrap-javalib",
                 "integrations-angular", "integrations-quarkus" ->
                    "libs/" + repo(name);
            // Anything served at a URL is a frontend, and there is one spelling now. It was two
            // while a client took its service's PLANE as well as its component — qits-spa-artifacts
            // the first way, qits-platform-spa-mirror the second — and the plane is gone, so every
            // client is spa-<x>. The model key is what is tested here; the angular project inside
            // those five repositories is still named the old way and moves on its own.
            default -> name.startsWith("spa-")
                    ? "frontends/" + repo(name)
                    : "services/" + repo(name);
        };
    }

    /**
     * Where a repository keeps the Dockerfile its seed image is built from, relative to its own
     * root.
     * <p>
     * A service keeps it in {@code docker/} beside the other build files. An image repository IS
     * the Dockerfile, so it keeps it at the root — and its own pipeline config says
     * {@code -f Dockerfile}, which is the answer this method has to agree with. The path used to
     * be a literal in {@code SeedPhases.seedImage}, where the first repository that spelled it
     * differently would have failed with "no such file" minutes into a run.
     */
    /**
     * <b>The seed images whose build is a Go build</b> (qits-3155): their Dockerfile resolves Go
     * modules, not jars, so the seed points them at {@code GoSeed}'s sources rather than at the
     * Maven file repository, and no pom of theirs is read.
     */
    public static final java.util.Set<String> GO_SEED_IMAGES =
            java.util.Set.of(GITHOST, WORKSPACES, ARTIFACTS, EVENTS, CERTIFICATES, PROJECTS,
                    DEPLOYMENTS, "idp", "system", NETWORK_ACCESS, "onboarding", "gateway", "dns",
                    MAINTENANCE, RELEASE);

    /** Whether this seed image is built with Go — see {@link #GO_SEED_IMAGES}. */
    public static boolean goSeedImage(String name) {
        return GO_SEED_IMAGES.contains(name);
    }

    public static String dockerfilePath(String name) {
        return switch (name) {
            case "oci-postgresql" -> "Dockerfile";
            default -> "docker/Dockerfile";
        };
    }

    /**
     * The maven modules of a repository the seed publishes, comma-separated as maven's own
     * {@code -pl} takes them, or empty when it publishes the repository whole.
     * <p>
     * <b>A service repository publishes the one module its consumers need.</b> Publishing it whole
     * would build the service itself to hand over a data module: minutes of native-image work for
     * bytes nobody asked for. qits-githost was the first entry, for its {@code githost-events}
     * vocabulary, until qits-3182: no consumer pins that module any more, so the seed skips it.
     * <p>
     * <b>The daemons are the shape, with the wire contract as the module.</b>
     * {@code qits-system-runner-protocol} is a plain jar, and the
     * other module of the reactor is a native binary nobody resolves. {@code qits-ci-runner-protocol}
     * left with the CI runner (qits-1547), and {@code qits-ci-daemon-protocol} with qits-ci
     * (qits-4058).
     * <p>
     * {@code SeedPhases} turns this into {@code -pl <modules> -am}, and {@code -am} is not optional:
     * it carries the ROOT POM with the modules, and an artifact whose parent the registry does not
     * hold resolves nowhere.
     */
    public static String mavenModule(String name) {
        return switch (name) {
            case "system-runner-daemon" -> "system-runner-protocol";
            case "platform-access-monorepo" -> "platform-access-cli-binary";
            default -> "";
        };
    }

    /**
     * <b>The repositories whose git-host name is not their application name.</b> Every entry is a
     * phase-2 rename: the repository moved into the {@code <component>[-<modifier>]-<role>} grammar
     * and nothing on the running platform moved with it.
     * <p>
     * <b>Keyed by the application name, because that is the one that never moves.</b> The published
     * coordinates the renamed repositories carry — {@code eu.wohlben.qits:qits-eventstream},
     * {@code @qits/angular}, {@code qits/build-images/*}, {@code qits/workspace-base} — are
     * independent of both names and stay where they are. {@code qits/qits-oci-postgresql-private}
     * follows the application name, because the release check requires it (qits-4323).
     * <p>
     * <b>{@code oci-postgresql} is the entry that shows why the two names cannot be one.</b> Its
     * name is in the seed image tag {@code qits/oci-postgresql:latest} the generated stack names;
     * its repository is {@code qits-database-oci}; and its application is
     * {@code qits-oci-postgresql-private} (see {@link #SPELLED_APPLICATIONS}).
     * <p>
     * <b>The plane is gone from both halves.</b> A service's repository once said
     * {@code <component>-platform-<role>} and its application answered at a bare
     * {@code qits-<app>}; the repositories were renamed and the applications followed, so a model
     * key is now simply the component and nothing decides a plane. The application name is still
     * the wire alias, the container name and the client id — it just has one shape.
     * <p>
     * <b>The daemon keeps one name</b>: it is already in the grammar
     * ({@code qits-workspace-godaemon}).
     */
    private static final Map<String, String> REPOSITORIES = Map.ofEntries(
            Map.entry("oci", "qits-build-images-oci"),
            Map.entry("oci-postgresql", "qits-database-oci"),
            Map.entry("oci-workspace", "qits-workspace-oci"),
            Map.entry("oci-workspace-editor", "qits-workspace-editor-oci"),
            Map.entry("eventstream", "qits-eventstream-javalib"),
            Map.entry("containers-driver", "qits-containers-javalib"),
            Map.entry("runner", "qits-runner-javalib"),
            Map.entry("userflows", "qits-userflows-javalib"),
            Map.entry("integrations-angular", "qits-integrations-angular-jslib"),
            Map.entry("integrations-quarkus", "qits-integrations-quarkus-javalib"),

            // The environment tier's services. The registry is the Go service (qits-3560), model
            // ARTIFACTS by the plain derivation.
            // THE CERTIFICATES SERVICE IS THE GO SERVICE (qits-3708): qits-certificates-goservice,
            // model CERTIFICATES by the plain derivation. The Java qits-certificates-service is
            // retired and no part of the boot's model any more.
            // THE NETWORK-ACCESS SERVICE IS THE GO SERVICE (qits-4248):
            // qits-network-access-goservice, model NETWORK_ACCESS by the plain derivation. The Java
            // qits-network-access-service is retired and no part of the boot's model any more.
            // THE GIT HOST IS THE GO SERVICE (qits-3155): qits-githost-goservice, model GITHOST by
            // the plain derivation.
            // THE TELEMETRY SINK IS THE GO SERVICE: qits-observability-goservice, model
            // observability-goservice by the plain derivation. So is speech-to-text:
            // qits-stt-goservice, model stt-goservice. The Java ones are retired (qits-4784).
            // THE PROJECTS SERVICE IS THE GO SERVICE (qits-3398): qits-projects-goservice, model
            // PROJECTS by the plain derivation. The Java qits-projects-service is retired and no
            // part of the boot's model any more.
            // THE WORKSPACES SERVICE IS THE GO SERVICE (qits-3354): qits-workspaces-goservice,
            // model WORKSPACES by the plain derivation. The Java qits-workspaces-service is no part
            // of the boot's model any more.
            // THE DIRECT-ACCESS CHAIN'S THREE (qits-3256, qits-3259, qits-3262). Their
            // deployments.yml names the application without the role, so without an entry here the
            // train would deploy and wait for qits-dns-service, a row the deployer never writes.
            Map.entry("dns", "qits-dns-service"),
            Map.entry("gateway", "qits-gateway-service"),
            Map.entry("public", "qits-public-service"),
            // THE OUTBOUND GATEWAY IS THE GO SERVICE (qits-3709): qits-egress-goservice, model
            // egress-goservice by the plain derivation.
            // THE FEATURE TOGGLES ARE THE GO SERVICE (qits-4662): qits-toggles-goservice, model
            // TOGGLES by the plain derivation. The Java qits-toggles-service is retired.
            // And one more (qits-3493): qits-release-service declares the application
            // qits-release, so without an entry the train waited for qits-release-service.
            Map.entry("release", "qits-release-service"),
            // So does qits-onboarding-goservice, with qits-onboarding (qits-4789).
            Map.entry("onboarding", "qits-onboarding-goservice"),

            // What used to be the platform tier. Both halves of the plane have moved: these
            // repositories dropped the -platform- modifier and their applications dropped the
            // qits-platform- prefix, so there is nothing left here to distinguish them from the
            // nine above. They are kept as a block only because the history is worth reading.
            // THE IDP IS THE GO SERVICE (qits-4785). Its application is not derived from "idp": see
            // SPELLED_APPLICATIONS. The Java qits-idp-service is retired and archived.
            Map.entry("idp", "qits-idp-goservice"),
            // THE ORCHESTRATOR IS THE GO SERVICE (qits-4212): qits-orchestrator-goservice, model
            // ORCHESTRATOR by the plain derivation. The Java qits-orchestrator-service is retired
            // and no part of the boot's model any more.
            // THE TARGETS' OWNER IS THE GO SERVICE (qits-4784). Its application is spelled in
            // SPELLED_APPLICATIONS too. The Java qits-system-service is retired and archived.
            Map.entry("system", "qits-system-goservice"),
            // THE DEPLOYER IS THE GO SERVICE (qits-4273, qits-4281): qits-deployments-goservice,
            // model DEPLOYMENTS by the plain derivation. The Java qits-deployments-service is
            // retired and archived, and no part of the boot's model any more.
            // THE EVENT BUS IS THE GO SERVICE (qits-3707): qits-events-goservice, model EVENTS by
            // the plain derivation. The Java qits-events-service is retired and no part of the
            // boot's model any more.

            // The frontends. Both old spellings collapse into one: a client's repository takes its
            // SERVICE's component and plane, whether the model spelled it spa-<x> or
            // platform-spa-<x>. qits-spa-events and qits-spa-deployments are the pair that shows it
            // — their services moved plane on 2026-08-17 and the clients follow them here.
            // The model name each of them is keyed by moved for neither. All but these two retired
            // with epic qits-3038, when their services stopped serving a client, and left this map
            // with the wrapper's .gitmodules. qits-projects-frontend left with the Java
            // qits-projects (qits-3398).
            Map.entry("spa-workspaces", "qits-workspaces-frontend"),
            Map.entry("spa-idp", "qits-idp-frontend"));

    /**
     * <b>The repository this name is hosted and checked out as</b> — the git-host repository, the
     * name a clone url carries, the wrapper's {@code .gitmodules} entry and the directory a source
     * is cloned into. It is the application name for everything the renames have not reached, and
     * {@link #REPOSITORIES} for everything they have.
     */
    public static String repo(String name) {
        return REPOSITORIES.getOrDefault(name, "qits-" + name);
    }

    /**
     * <b>The APPLICATION name: what the platform answers to</b> — the wire alias peers dial, the
     * container the deployer manages, the settings rows, the seed image tag. It is derived from the
     * model name and nothing else, so a repository rename cannot move it. A renamed repository says
     * the same thing from its own side, with {@code application:} in its
     * {@code .config/qits/deployments.yml}, and the two have to agree.
     */
    public static String application(String name) {
        return SPELLED_APPLICATIONS.getOrDefault(name, "qits-" + name);
    }

    /**
     * <b>The applications a model name does not spell, because the repository releases more than
     * one kind</b> (qits-3494). qits-platform-access-monorepo releases the {@code qits} binary,
     * its pin jar and the MCP service image, and its {@code deployments.yml} spells the one
     * application among them: {@code qits-platform-access-mcp-service}. Its model name keeps
     * naming the repository — phase 1 reads the binary pin and the pacts from it by that name —
     * and the train's deploy waits for the row of the application its file spells.
     * <p>
     * qits-database-oci spells {@code qits-oci-postgresql-private}, its one server since the public
     * one went (qits-4323): {@code oci-postgresql} keeps naming the repository and its image.
     * <p>
     * The Go idp and the Go qits-system spell {@code qits-idp-goservice} (qits-4785) and
     * {@code qits-system-go} (qits-4784), because each ran beside the Java service it replaced.
     * <p>
     * {@code SeedSiblingsTest} compares every application of the model with the
     * {@code deployments.yml} that declares it (qits-4789).
     */
    private static final Map<String, String> SPELLED_APPLICATIONS =
            Map.of("platform-access-monorepo", "qits-platform-access-mcp-service",
                    "oci-postgresql", "qits-oci-postgresql-private",
                    "idp", "qits-idp-goservice",
                    "system", "qits-system-go");

    /**
     * <b>The model name a git-host repository belongs to</b> — the inverse of {@link #repo}: the
     * {@link #REPOSITORIES} entry, else the repository without its {@code qits-} prefix, and null
     * for a name with neither. It is what turns a {@code .gitmodules} entry (which names the
     * frontend REPOSITORY) into a checkout this run can read. Whether the platform HAS that
     * repository is not this method's question any more: membership is the wrapper's
     * ({@link RunState#platformRepos}, {@link Estate#repos}).
     */
    public static String nameOf(String repository) {
        for (Map.Entry<String, String> entry : REPOSITORIES.entrySet()) {
            if (entry.getValue().equals(repository)) {
                return entry.getKey();
            }
        }
        return repository.startsWith("qits-") ? repository.substring("qits-".length()) : null;
    }

    /** The one project every platform repository belongs to; the bootstrap creates it (qits-3398). */
    public static final String PROJECT = "qits";

    /**
     * The {@code qits} project has environments disabled, so its apps are {@code <app>.qits.<domain>}.
     * Hardcoded by owner decision 2026-10-01; an edge {@code /.well-known} may replace it someday.
     */
    public static final boolean PROJECT_HAS_ENVIRONMENTS = false;

    /**
     * <b>The innermost door of this platform's project</b> — the parent of every app host — and the
     * one place the hostname shape is chosen: {@code <env>.<projectAuthority>} for a project with
     * environments, {@code <projectAuthority>} for one without. Login and the closing report both
     * compose through it.
     */
    public static String innermostDoor(String environment, String projectAuthority) {
        return innermostDoor(PROJECT_HAS_ENVIRONMENTS, environment, projectAuthority);
    }

    /** The same, for either shape; {@link #innermostDoor(String, String)} passes the constant. */
    public static String innermostDoor(boolean hasEnvironments, String environment, String projectAuthority) {
        return hasEnvironments ? environment + "." + projectAuthority : projectAuthority;
    }

    /**
     * <b>A FRESH STORAGE ID for a platform repository's bare</b> — the key {@code PUT /git/<id>}
     * uses, which is qits-githost's alone and never a clone url.
     * <p>
     * It is a minted UUID, which is what the ruling of 2026-08-21 says a storage id is: opaque, and
     * unrelated to the name the platform addresses the repository by. The public identity is
     * {@code (projectId, repoName)} and the git host's registry is its only authority, so a
     * storage id shaped like a name would be one more place a name is spelled — and a second
     * project holding a repository of the same name would collide in the store.
     * <p>
     * <b>Every call mints, and {@link eu.wohlben.qits.cli.bootstrap.phases.Boot#storageId} is the
     * one place that remembers.</b> The pairing is recorded per run ({@code REPO_ID_<NAME>} in
     * {@code .qits-bootstrap.env}) as each bare is created and read back at {@code recorded-state},
     * so a resumed or repeated run addresses the bares it made rather than minting a second set
     * beside them. Nothing else may call this method: an id derived twice is two bares.
     * <p>
     * <b>What made a UUID reachable is qits-projects being in the seed</b> ({@link #CORE}). It
     * answers before the first push, so {@code git-repos} registers each (uuid, name) pair the
     * moment it creates the bare and every push of the run is name-addressed — which is what puts
     * {@code repoName} on each push's event, so a consumer matches it by name rather than by the
     * id.
     * <p>
     * It takes no repository name, and the absence is the point: a mint that read one would be a
     * derivation someone could repeat.
     */
    public static String seedStorageId() {
        return Ids.newId().toString();
    }

    /**
     * The <b>wire alias</b>: the address peers dial, and the name a cutover finds its predecessor
     * by. It is the deployer's {@code PdNetworks.alias}, restated here because the seed containers
     * have to answer to the same names the deployed ones will — a run-arg that injects
     * {@code http://prod-qits-system:8080} is wrong for the minutes before qits-system is deployed
     * unless the seed qits-system is already reachable under that name.
     * <p>It is {@code <env>-<app>} for every application — {@code prod-qits-system}, {@code
     * dev-qits-idp} — and the qualifier is what lets two tiers hold one application's address on
     * the network they share.
     *
     * <p><b>It used to have a second arm and does not need one.</b> A platform service kept the
     * bare {@code qits-<app>}, because one instance has nothing to qualify it against; deleting
     * that plane left one rule. The branch outlived the plane by long enough to matter: it went on
     * naming nine seed services at bare addresses after the live estate had stopped answering on
     * any of them.
     *
     * <p><b>This is also the idp CLIENT ID</b>, which is why the collapse is a cutover and not a
     * tidy-up. {@code SeedPhases.idpClients} creates a client under this name and compares it for
     * equality against the deployer's registry, so the nine move from {@code qits-<app>} to
     * {@code <env>-qits-<app>}. Cold, there is nothing to collide with. Warm, it mints a second
     * client beside the live row and every deployed peer still holds a credential for the first —
     * a 401 whose cause is unreadable from either end.
     */
    public static String wireAlias(String name, String envName) {
        return envName + "-" + application(name);
    }

    /**
     * <b>The encrypted overlay a private application lives on</b> — the deployer's
     * {@code qits.deployments.swarm.private-network}, shipped as {@code qits-private}. Spelled once,
     * here, because the stack file, the {@code network} phase ({@code Boot.PRIVATE_NETWORK}) and
     * the resolver-edge lookup ({@link PrivateEdgeResolvers}) all have to name the same network.
     */
    public static final String PRIVATE_NETWORK = "qits-private";

    /**
     * <b>The seed applications whose own {@code .config/qits/deployments.yml} says
     * {@code exposure: private}</b> (qits-2811) — model names, so {@link #ARTIFACTS} is the
     * registry. Read off those files at the 2026-12-05 releases: every seed application but two.
     * qits-edge is the public door and says no exposure at all (public is the default). And
     * {@code oci-postgresql} names the database repository, not a server: its one server is
     * {@link #PRIVATE_POSTGRES}, which the stack file puts on {@link #PRIVATE_NETWORK} itself.
     * <p>
     * <b>Restated rather than read, and that is a choice with a cost.</b> Nothing in this program
     * parses a {@code deployments.yml} — the deployer reads it at the release tag, and the boot only
     * hands the tag over — and the seed stack is generated before any phase could read one at the
     * right ref. So the answer is a table, and a table goes stale the day an application changes
     * its exposure: a seed twin of a newly private application would stand on qits-net alone, and
     * its successor on qits-private alone, with nothing in between until the train replaces the
     * twin. Move this list in the same change that moves an application's exposure.
     * {@code PlatformModelTest} holds it to {@link #CORE} so that a new seed application is a
     * failing test, not a silent public default.
     * <p>
     * What the list decides is two things and no more: which seed services join
     * {@link #PRIVATE_NETWORK} as well as qits-net ({@link #seedNetworks}), and which labels the
     * edge latch may move onto a public name ({@link #publicLabel}).
     */
    public static final java.util.Set<String> PRIVATE_EXPOSURE = java.util.Set.of(
            "idp", CERTIFICATES, PROJECTS, WORKSPACES, EVENTS, ARTIFACTS,
            GITHOST, "system", DEPLOYMENTS, NETWORK_ACCESS, "onboarding", "gateway",
            "dns", MAINTENANCE, RELEASE);

    /** Whether the application named is {@code exposure: private} — see {@link #PRIVATE_EXPOSURE}. */
    public static boolean privateExposure(String name) {
        return PRIVATE_EXPOSURE.contains(name);
    }

    /**
     * <b>The platform's one postgres server</b> (qits-2175, qits-3210, qits-4323),
     * {@code qits-oci-postgresql-private}: the application qits-database-oci declares, from the
     * image {@code qits/qits-oci-postgresql-private}, on {@link #PRIVATE_NETWORK} alone, with its own
     * {@code qits-oci-postgresql-private-data} volume. Every application keeps its data here; the
     * public server is gone (owner ruling 2026-12-21).
     * <p>
     * <b>It is no {@link #CORE} entry, and that is deliberate.</b> CORE is what the boot builds and
     * clones, one repository each; the repository and image are {@code oci-postgresql}'s, so
     * nothing is built for this name. It is a seed
     * STACK service all the same — see {@link #SEED_STACK} — because the deployer finds a server
     * through the swarm service under its alias (or the seed stack's {@code qits_<alias>}), and a
     * private seed deploy that finds none fails before it provisions anything.
     */
    public static final String PRIVATE_POSTGRES = "oci-postgresql-private";

    /**
     * <b>Every service the generated seed stack may carry</b>: {@link #CORE} less
     * {@code oci-postgresql}, which is a repository and an image and no server (qits-4323), plus
     * {@link #PRIVATE_POSTGRES}. It is what {@code PipelinePhases.seedPlan} walks to decide what
     * the stack deploys, leaves to the deployer, or retires.
     */
    public static final List<String> SEED_STACK = java.util.stream.Stream
            .concat(CORE.stream().filter(name -> !name.equals("oci-postgresql")),
                    java.util.stream.Stream.of(PRIVATE_POSTGRES)).toList();

    /**
     * <b>Whether the edge latch may move this label onto its public name</b>: the label's
     * application is known and is not {@link #privateExposure private}. A private application's
     * public name resolves to the private edge, whose address exists only inside the WireGuard
     * tunnel and behind qits-dns's VIP — neither of which this run's own container
     * resolves through — while its wire alias answers on {@link #PRIVATE_NETWORK}, which the
     * {@code network} phase joins. So a private label stays on its alias for the whole run.
     * <p>
     * A label this model cannot place is answered {@code false} too: staying on the alias is the
     * one choice that can never strand a call on a name nothing here resolves.
     */
    public static boolean publicLabel(String label) {
        String name = nameOfLabel(label);
        return name != null && !privateExposure(name);
    }

    /**
     * The model name a browser label belongs to — the inverse of {@link #browserLabel}, with
     * {@code registry} for the registry, {@link #ARTIFACTS} ({@link #EDGE_APPS}) — or null for a label no
     * {@link #CORE} application publishes.
     */
    static String nameOfLabel(String label) {
        if ("registry".equals(label)) {
            return ARTIFACTS;
        }
        for (String name : CORE) {
            if (browserLabel(name).equals(label)) {
                return name;
            }
        }
        return null;
    }

    /**
     * A seed service's whole {@code networks:} block, in the stack file's own words.
     *
     * <p>The short form, because a seed service's NAME is already the address every consumer is
     * configured with — {@link #wireAlias} is what both the stack file and the deployer use. It is
     * {@code networks: [qits-net]} for a public application and
     * {@code networks: [qits-net, qits-private]} for a {@link #privateExposure private} one
     * (qits-2811).
     *
     * <p><b>A private seed twin on BOTH networks is transitional, and it is the shape of
     * {@code exposure: both}</b> (qits-2819). The deployer puts a private service on
     * {@link #PRIVATE_NETWORK} only, never on both: each {@code seed-deploy-*} replaces one twin
     * with a successor that answers its alias on qits-private alone, while the twins not yet
     * replaced — the seed deployer among them, which is never seed-deployed — still stand. A twin
     * on qits-net alone would stop resolving that alias at the first seed deploy (the idp's), and
     * every later one would strand more of the seed. On both networks, the twins still on qits-net
     * and the successors already on qits-private reach each other for the whole seed window, and
     * the train retires the twins one by one. The seed edge and the database are public and stay on
     * qits-net alone, where every twin and the payload container still find them.
     *
     * <p><b>There was a long form, and it existed for the plane.</b> A platform service's seed
     * container was named bare while configuration had begun addressing it as {@code <env>-<app>},
     * so it declared that second name as a network alias to make both spellings resolve during the
     * seed window. One name now, so there is no second one to declare. The method survives because
     * {@code ComposeTemplate} substitutes a whole {@code networks:} block here, and a template that
     * spelled it inline would be a copy of this decision rather than a use of it.
     *
     * <p>The environment and indent parameters are kept for that same reason — a caller passes
     * them without having to know that the answer does not vary by either.
     */
    public static String seedNetworks(String name, String envName, String indent) {
        if (CERTIFICATES.equals(name)) {
            String legacyAlias = wireAlias("certificates", envName);
            return "networks:\n"
                    + indent + "  qits-net:\n"
                    + indent + "    aliases:\n"
                    + indent + "      - " + legacyAlias + "\n"
                    + indent + "  " + PRIVATE_NETWORK + ":\n"
                    + indent + "    aliases:\n"
                    + indent + "      - " + legacyAlias;
        }
        return privateExposure(name)
                ? "networks: [qits-net, " + PRIVATE_NETWORK + "]"
                : "networks: [qits-net]";
    }

    /**
     * What qits-deployments names the container it manages for this application — the twin of its
     * own {@code ContainerNames.of}. One shape, because the model has one: every application
     * carries its tier's name. There was a second for a service with no tier, which DROPPED the
     * segment rather than filling it — and before that a {@code qits-pd-platform-<app>-} that said
     * the word twice ({@code qits-pd-platform-qits-platform-idp-}).
     * <p>
     * The prefix is {@code qits-pd-}; the retired qits-cd's was {@code qits-cd-}.
     */
    public static String pdNamePrefix(String name, String envName) {
        return "qits-pd-" + envName + "-" + application(name) + "-";
    }

    /**
     * Whether a container is the deployer's container OF THIS application — its
     * {@link #pdNamePrefix}, and not the longer prefix of another {@link #SEED_STACK} application
     * that happens to start with it: asked by prefix alone, one application's containers would
     * read as another's whose name is a prefix of its own.
     */
    public static boolean pdContainerOf(String name, String envName, String container) {
        String prefix = pdNamePrefix(name, envName);
        if (!container.startsWith(prefix)) {
            return false;
        }
        for (String other : SEED_STACK) {
            String longer = pdNamePrefix(other, envName);
            if (longer.length() > prefix.length() && longer.startsWith(prefix)
                    && container.startsWith(longer)) {
                return false;
            }
        }
        return true;
    }

    /**
     * <b>The label an application publishes itself at</b> — the leftmost label of
     * {@code <app>[.<env>].<project>.<domain>}, which is how every browser name is read. It is the
     * application name with the {@code qits-} and {@code platform-} prefixes stripped, so
     * {@code platform-idp} is reached at {@code idp.<env>.<project>.<domain>} and {@code system} at
     * {@code system.<env>.<project>.<domain>}.
     * <p>
     * <b>The derivation is qits-deployments', restated.</b> {@code DeployService.browserHost} builds
     * the host the deployer projects for an application and strips exactly these two prefixes; this
     * is the same rule asked from the outside, because the bootstrap has to know which labels the
     * platform occupies before a single deployment exists. If the deployer's rule ever moves, this
     * one moves with it — a label the two disagree on is a name one side publishes and the other
     * side hands out as a project slug.
     * <p>
     * The plane prefix goes because it is a fact about where a service RUNS, not about where it is
     * reached: there is one idp for the platform and it answers at {@code idp.<env>.<project>},
     * not at {@code platform-idp.<env>.<project>}.
     */
    public static String browserLabel(String name) {
        String label = application(name);
        if (label.startsWith("qits-")) {
            label = label.substring("qits-".length());
        }
        if (label.startsWith("platform-")) {
            label = label.substring("platform-".length());
        }
        return label;
    }

    /**
     * <b>The hosts the Go services declare in their {@code deployments.yml}</b> ({@code host:}),
     * which their application names do not spell: {@code githost} (qits-3156) and
     * {@code workspaces} (qits-3352), the registry's {@code registry} (qits-3560), and the MCP
     * service's {@code mcp} (qits-3494). The deployer serves the declared host, so
     * {@link #reservedSlugs} reserves it beside the derived label.
     */
    static final Map<String, String> DECLARED_HOSTS =
            Map.ofEntries(
                    Map.entry(GITHOST, "githost"),
                    Map.entry(WORKSPACES, "workspaces"),
                    Map.entry(ARTIFACTS, "registry"),
                    Map.entry(EVENTS, "events"),
                    Map.entry(CERTIFICATES, "certificates"),
                    Map.entry(EGRESS, "egress"),
                    Map.entry(PROJECTS, "projects"),
                    Map.entry(MAINTENANCE, "maintenance"),
                    Map.entry(ORCHESTRATOR, "orchestrator"),
                    Map.entry(NETWORK_ACCESS, "network-access"),
                    Map.entry(DEPLOYMENTS, "deployments"),
                    Map.entry(TOGGLES, "toggles"),
                    Map.entry("idp", "idp"),
                    Map.entry("system", "system"),
                    // One the train deploys. Its contracts are named after the host as well, and
                    // go.mod files of seed images pin their golden masters (qits-4728).
                    Map.entry("observability-goservice", "observability"),
                    Map.entry("stt-goservice", "stt"),
                    // The MCP service (qits-3494), served at mcp.<env>.<domain>.
                    Map.entry("platform-access-monorepo", "mcp"));

    /**
     * <b>The model name that publishes a contract application's golden masters</b> (qits-3560).
     * A contract application may be named after the host its service serves ({@code qits-<host>}),
     * so {@code workspaces} is published by {@link #WORKSPACES}. Any other name is its own model
     * name.
     */
    public static String contractProvider(String app) {
        if ("workspace-daemon".equals(app) || "projects-daemon".equals(app)) {
            return WORKSPACE_DAEMON;
        }
        for (Map.Entry<String, String> host : DECLARED_HOSTS.entrySet()) {
            if (host.getValue().equals(app)) {
                return host.getKey();
            }
        }
        return app;
    }

    /**
     * <b>The labels the EDGE publishes that no application name spells</b> — the three app names
     * the edge itself derives its upstream host and audience patterns for, in code, keyed by the
     * label rather than by the service behind it. This program renders none of those patterns any
     * more ({@code qits.edge.apps.<app>.host-pattern} / {@code audience-pattern} are gone from the
     * edge's configuration); it only needs the three labels for {@link #reservedSlugs}.
     * <p>
     * Two of them are derivable and one is not, which is the whole reason this list exists.
     * {@code mirror} and {@code githost} are {@link #browserLabel}s of qits-platform-mirror and
     * qits-githost; {@code registry} is the registry (qits-artifacts-goservice since qits-3560) under a name a
     * docker client understands.
     * Nothing derives that one from any application name, so it is written here once.
     * <p>
     * All three are in {@link #reservedSlugs} for the same reason every other label is: a project may
     * not take a name the edge already answers at.
     */
    public static final List<String> EDGE_APPS =
            List.of("registry", "githost");

    /**
     * <b>The slugs no project may take</b> — {@code QITS_PROJECTS_RESERVED_SLUGS}, rendered into
     * the seed stack, and the reason a project slug is not free-form on this platform.
     * <p>
     * <b>Two collisions, one list.</b> A project slug is position 1 of
     * {@code <app>.<project>.<env>.<domain>}, and the edge asks that label whether it names an
     * ENVIRONMENT before it reads it as a project — so a project called after a tier is read as that
     * tier, over an apex that is not the apex. That is the collision the environment names close,
     * and it is a real misroute. The SERVICE labels close a second one at position 0: a project
     * called {@code registry} can never claim {@code registry.<env>.<domain>}, because the edge
     * matches its configured app entry first and the service wins every time. Nothing misroutes
     * there — but the project owns a name it can never be reached at, and every link anybody builds
     * to it lands on the registry instead. Refusing the slug says so at the one moment it can still
     * be changed.
     * <p>
     * <b>Derived, never copied.</b> The labels are the {@link #browserLabel}s of everything this
     * bootstrap deploys (the derived deploys, {@link Estate#deploys}) plus the
     * edge's own four ({@link #EDGE_APPS}). {@code idp} and {@code edge} are named
     * again below because the platform is not reachable without them — the login host and the
     * gateway itself — and a list that lost them to a refactor of the deployables would hand the
     * login name to a project. They are already derived; the restatement costs a deduplication and
     * buys the guarantee.
     * <p>
     * <b>The order is the environment first and then the labels sorted</b>, and it is deterministic
     * because a bootstrap RERUN has to write the value it wrote last time: a value that reordered
     * itself would change the seed stack, and restart qits-projects, for no reason anybody could
     * see.
     * <p>
     * The environment name is dropped from the label set rather than repeated: a platform whose tier
     * is called {@code stt} reserves {@code stt} once.
     */
    public static String reservedSlugs(String envName, List<String> deploys) {
        return String.join(",", reservedSlugList(envName, deploys));
    }

    /** The same list unjoined, so a test can name one entry. */
    public static List<String> reservedSlugList(String envName, List<String> deploys) {
        SortedSet<String> labels = new TreeSet<>();
        deploys.forEach(app -> labels.add(browserLabel(app)));
        // A declared host is served too (qits-3354): a project called `workspaces` would own a
        // name it is never reached at.
        deploys.stream().filter(DECLARED_HOSTS::containsKey)
                .forEach(app -> labels.add(DECLARED_HOSTS.get(app)));
        labels.addAll(EDGE_APPS);
        // The login host and the door. Both are already above; naming them is what stops a
        // refactor of the deployables from quietly handing either one to a project.
        labels.add(DECLARED_HOSTS.get("idp"));
        labels.add(browserLabel("edge"));
        labels.remove(envName);
        List<String> slugs = new ArrayList<>();
        slugs.add(envName);
        slugs.addAll(labels);
        return List.copyOf(slugs);
    }

    /**
     * Where a seed build places the service's client bundle, or empty when the service has no
     * client. The Dockerfiles consume an already-built SPA, and a clean checkout has no dist
     * directory, so the seed builds the gitlinked webui itself — from the {@code @qits} tarballs
     * phase 1 built and npmjs, never the platform's registries (qits-889, {@link NpmSeed}) — and
     * puts {@code dist/<project>/browser} here. The service has no placeholder to fall back to.
     * <p>
     * <b>Every seed service that has one is spelled out</b>, because a bundle directory is the
     * Angular project key and moves whenever its client is renamed — it does not follow the
     * repository name. The path is the one the service's Dockerfile checks with {@code test -f}, so
     * a stale spelling fails the seed build minutes in rather than at the edit.
     * <p>
     * Empty is a real answer, not a gap: qits-platform-edge serves no paths of its own at all.
     * {@code SeedPhases.seedImage} builds no client for it. A seed service added without a
     * line here also gets none — and the Dockerfile's own
     * {@code test -f} names the exact path it wanted, which is the clearest failure available.
     */
    public static String seedUiPath(String name) {
        return switch (name) {
            // The Angular PROJECT key names this directory, not the repository; the two move
            // separately, so this path follows the project.
            //
            // qits-artifacts, qits-ci, qits-deployments, qits-events, qits-githost, qits-mirror and
            // qits-system had a line here until epic qits-3038: each dropped Quinoa and its webui
            // gitlink, its Dockerfile stages no bundle, and its client repository was retired — so
            // a seed image of any of them builds no client.
            //
            // The idp's login/register client: the image STAGES a bundle built before it, and a
            // `test -f` on this path stops the build rather than shipping a service whose own
            // segment 404s — found by the first bare-server boot. The Go service (qits-4785) keeps
            // the webui submodule at its root.
            case "idp" -> "webui/dist/qits-platform-spa-idp/browser";
            // The Java qits-projects had a client here; the Go service (qits-3398) serves none.
            // qits-workspaces serves no client since qits-1245 — the workspace pages are
            // qits-landing-app's — so it has no line here and needs none.
            default -> "";
        };
    }

    /**
     * The webui submodule a seed client is built from — {@link #seedUiPath} up to its
     * {@code dist/} — or empty when the service has no client.
     */
    public static String seedWebuiPath(String name) {
        String ui = seedUiPath(name);
        int dist = ui.indexOf("/dist/");
        return dist < 0 ? "" : ui.substring(0, dist);
    }

    /** The bundle inside that webui, {@code dist/<project>/browser}, or empty. */
    public static String seedBundlePath(String name) {
        String webui = seedWebuiPath(name);
        return webui.isEmpty() ? "" : seedUiPath(name).substring(webui.length() + 1);
    }

    /** The seed images that carry a client, in {@link #CORE}'s order. */
    public static List<String> seedClients() {
        return CORE.stream().filter(name -> !seedUiPath(name).isEmpty()).toList();
    }

    /**
     * <b>The seed services whose idp clients this bootstrap creates against a RUNNING idp</b>, in
     * the order it creates them. Five, and the number is not a preference: these are the
     * applications that are already up before anything exists that could provision a credential for
     * them.
     * <p>
     * Every other application gets its client the ordinary way — it declares an {@code idp:client}
     * resource in its own {@code deployments.yml}, and qits-deployments creates the client, records
     * the secret in its {@code pd_resource} registry and injects the triple at deploy. That path
     * needs a deployer, a registry and a running idp, which is exactly what these five come up
     * BEFORE. qits-projects and qits-deployments boot from the seed stack
     * and speak to each other from their first second; qits-platform-edge is the door, and a door
     * with no session client refuses every browser that arrives while the train is still running.
     * <p>
     * A client id here is the WIRE ALIAS ({@link #wireAlias}) and the registry row is keyed by the
     * APPLICATION ({@link #application}) — the same two spellings of one identity every other part
     * of this model carries.
     * <p>
     * <b>qits-workspaces joined on 2026-10-30 (qits-889), with its seed image.</b> Its own
     * {@code deployments.yml} declares {@code idp:client}, and every git-host, qits-projects and
     * qits-system call it makes carries a bearer minted from that client — so a
     * seed container started without one answers every workspace start with a 401 from a peer.
     * <p>
     * <b>qits-certificates does NOT join this list, despite declaring {@code idp:client} too</b>
     * (qits-2524, qits-2645). It is a CORE entry with no block in the seed stack ({@link #CORE}):
     * nothing hand-starts it, so it never runs before the deployer does, and {@code seed-deploy-}
     * creates it fresh through the manual door once the images are in the store — by which point
     * qits-deployments, the idp and the registry are all already up. That is exactly the ORDINARY
     * path {@code idp:client} takes for every application the train deploys later, so this list has
     * nothing to do for it. This list is only for the applications that speak to a peer, or BECOME
     * the deployer, before any deployer-managed creation path could answer for them.
     */
    /*
     * qits-githost joined on 2026-12-05 (qits-3155) with the Go service: it refuses to start without
     * its QITS_RESOURCE_IDP_* triple, which it mints the bearer for its events from. The Go
     * workspaces service took the Java one's place (qits-3354) and refuses to start without it too.
     * The Go registry (qits-3560) refuses to start without it as well: it validates callers and
     * fetches its certificate with it. The Java registry it replaced held no client in the seed.
     */
    public static final List<String> SEED_IDP_CLIENT_APPS =
            List.of(PROJECTS, DEPLOYMENTS, CERTIFICATES, "system",
                    WORKSPACES, GITHOST, ARTIFACTS, EVENTS);

    /**
     * <b>The one client whose secret this program still records itself</b>, and the reason it is
     * the exception: it is the credential the bootstrap creates all the others WITH. There is
     * nowhere else to keep it — qits-deployments' registry does not exist on a bootstrap from
     * nothing, and the idp issues a secret once and never says it again — so it stays in
     * {@code .qits-bootstrap.env} under {@code IDP_SECRET_<clientKey>}, exactly where every boot
     * before this one already wrote it.
     * <p>
     * It is a wire alias like every other client id, so it carries the environment name:
     * {@code <env>-qits-bootstrap}.
     */
    public static String bootstrapClientId(String envName) {
        return wireAlias("bootstrap", envName);
    }

    /** The env-var spelling of a client id: uppercase, dashes as underscores. */
    public static String clientKey(String clientId) {
        return clientId.toUpperCase().replace('-', '_');
    }

    /**
     * <b>Everything the generated files must not decide for themselves.</b> A wire alias, a
     * client-id-derived config key and whether an application is told its tier used to change when
     * an application moved plane, so the templates carry placeholders and this method answers them.
     * Nothing moves plane any more — there is one — but the placeholders stay earned: a wire alias
     * is still derived rather than spelled, and a template that pasted one would be a second copy
     * of {@link #wireAlias} that cannot follow it.
     * <p>
     * Two families keyed by the APPLICATION, because that name never moves:
     * <ul>
     *   <li>{@code ALIAS_<APP>} — the seed stack's SERVICE NAME, which is also the client id: an
     *       idp client is named after the wire alias, so a template that wants one asks for the
     *       other.
     *   <li>{@code DIAL_<APP>} — the address peers dial, and what every URL in a generated file
     *       must carry. <b>It is the same string as {@code ALIAS_<APP>} now</b>, and both survive
     *       because they are still two questions: what a service is CALLED and where it is
     *       REACHED. They parted company for the nine platform services, whose bare name was a
     *       client id long after it had stopped being an address, and they came back together when
     *       the plane was deleted. A template asking the wrong one would read correctly today and
     *       be wrong the moment they diverge again.
     *   <li>{@code SEED_NETWORKS_<APP>} — the seed service's whole {@code networks:} block. See
     *       {@link #seedNetworks}.
     *   <li>{@code TIER_ENV_<APP>} — the {@code QITS_ENVIRONMENT} line in the stack file's words.
     *       See {@link #tierEnv}.
     *   <li>{@code PG_HOST_<APP>} — the wire alias of the postgres server the application's seed
     *       databases are on, which every {@code QITS_RESOURCE_*_URL} of its seed service dials
     *       (qits-3210). Since qits-4323 it is {@link #PRIVATE_POSTGRES} for every application.
     * </ul>
     * <p>
     * A third family went with the idp's config-file registry: {@code CLIENT_KEY_<APP>} was the
     * env-var infix of {@code QITS_IDP_CLIENT_<key>_SECRET}, and no generated file names a client
     * that way any more — a client is a row the idp holds, created against the running service.
     * And one that is keyed by nothing because it is a statement about the platform as a whole:
     * <ul>
     *   <li>{@code RESERVED_SLUGS} — the names no project may take, which is this environment plus
     *       every label the platform already publishes. See {@link #reservedSlugs}. It is here
     *       rather than in {@code SeedPhases.tokens} for the reason the three above are: it is
     *       derived from the deploys, so an application that starts deploying reserves its own
     *       label without anybody remembering to.
     * </ul>
     * <p>
     * It replaced a single {@code ENV_KEY} token the templates pasted a repository name after —
     * {@code ${ENV_KEY}_QITS_DEPLOYMENTS} — which was a copy of this derivation that could not
     * follow it. The 2026-08-17 flip is what proved that: the deployer's key is
     * {@code QITS_DEPLOYMENTS} now, with no tier in front of it.
     */
    public static Map<String, String> modelTokens(String envName, Estate estate) {
        Map<String, String> tokens = new LinkedHashMap<>();
        // The seed carries one application no pipeline deploys — the postgres image — so CORE is
        // asked as well as the deployables.
        List<String> applications = new ArrayList<>(estate.repos());
        CORE.stream().filter(app -> !applications.contains(app)).forEach(applications::add);
        for (String app : applications) {
            tokens.put("ALIAS_" + clientKey(app), wireAlias(app, envName));
            tokens.put("DIAL_" + clientKey(app), wireAlias(app, envName));
            tokens.put("SEED_NETWORKS_" + clientKey(app), seedNetworks(app, envName, "    "));
            tokens.put("TIER_ENV_" + clientKey(app), tierEnv(envName, "      "));
            // The host of the server this application's databases are on: the one server.
            tokens.put("PG_HOST_" + clientKey(app), wireAlias(PRIVATE_POSTGRES, envName));
        }
        tokens.put("RESERVED_SLUGS", reservedSlugs(envName, estate.deploys()));
        return tokens;
    }

    /**
     * <b>{@code QITS_ENVIRONMENT} states which tier an application belongs to</b>, and every
     * application belongs to one now, so this is the whole line for all of them. The fragment
     * carries the OUTPUT's indentation, because a text block's own indent is stripped before a
     * value is substituted into it.
     *
     * <p><b>It used to be the empty string for a platform service, and the absence was
     * load-bearing.</b> qits-deployments records a resource row per application under the
     * environment this variable names, {@code orElse(null)}, and it looked a PLATFORM-target
     * service's rows up by that null key — which the unique index treats as one value rather than
     * as many. A platform service handed a tier therefore recorded rows nothing would look for
     * again: its first self-deploy found no null-keyed row, took the reconcile arm instead, and
     * rotated the deployer's own database passwords in the middle of a boot.
     *
     * <p><b>The hazard goes with the plane rather than being defused.</b> There is no PLATFORM
     * target left for a row to be keyed null under, so every row is keyed by a real environment
     * and every lookup finds it. Emitting the line for all of them is what makes that true rather
     * than merely likely — an application that got no line would be exactly the null-keyed case
     * again.
     *
     * <p>It is not how a postgres HOST is resolved, which is what this comment used to claim: the
     * deployer reads the TARGET application's environment for that.
     */
    private static String tierEnv(String envName, String indent) {
        return "\n"
                + indent + "# WHICH TIER THIS APPLICATION BELONGS TO. Every application has one:\n"
                + indent + "# the deployer keys each resource row by this value, and a row written\n"
                + indent + "# without it is keyed null — which the unique index treats as ONE row\n"
                + indent + "# however many applications share it. That was the platform plane's\n"
                + indent + "# shape and it is gone; the line is unconditional so it cannot return.\n"
                + indent + "QITS_ENVIRONMENT: " + envName;
    }

    /** A release version on this platform: CalVer, which is digits and dots. */
    private static final Pattern CALVER = Pattern.compile("[0-9][0-9.]*");

    /**
     * THE NEWEST RELEASE in a list of tags git has already sorted newest-version-first — the one
     * fact a restore is built on, asked by the boot in two places: which commit a checkout is put
     * at, and which commit the deploy ref is moved to. One answer, so the seed and its successor
     * can never disagree about what "the last release" is.
     * <p>
     * The CalVer filter is what keeps a stray tag out of both. Version sort orders by refname, so a
     * {@code latest} or a {@code v2} sorts above every {@code 2026.812.101500} — letters beat
     * digits — and a boot would build and deploy whatever commit it named.
     */
    public static String newestRelease(List<String> tagsNewestFirst) {
        for (String tag : tagsNewestFirst) {
            if (CALVER.matcher(tag).matches()) {
                return tag;
            }
        }
        return "";
    }
}

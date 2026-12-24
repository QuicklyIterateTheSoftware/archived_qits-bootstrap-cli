package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.api.ArtifactsApi;
import eu.wohlben.qits.cli.bootstrap.api.BootstrapPublishCredential;
import eu.wohlben.qits.cli.bootstrap.api.HetznerZone;
import eu.wohlben.qits.cli.bootstrap.api.PdApi;
import eu.wohlben.qits.cli.bootstrap.api.CertificatesApi;
import eu.wohlben.qits.cli.bootstrap.api.EdgeAddresses;
import eu.wohlben.qits.cli.bootstrap.api.GitHostApi;
import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.api.IdpApi;
import eu.wohlben.qits.cli.bootstrap.api.MaintenanceApi;
import eu.wohlben.qits.cli.bootstrap.api.ProjectsApi;
import eu.wohlben.qits.cli.bootstrap.api.ReleaseApi;
import eu.wohlben.qits.cli.bootstrap.api.SystemApi;
import eu.wohlben.qits.cli.bootstrap.config.BootstrapConfig;
import eu.wohlben.qits.cli.bootstrap.config.DomainName;
import eu.wohlben.qits.cli.bootstrap.ingress.BootstrapIngressLifecycle;
import eu.wohlben.qits.cli.bootstrap.engine.Phase;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseContext;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseEngine;
import eu.wohlben.qits.cli.bootstrap.engine.RunResult;
import eu.wohlben.qits.cli.bootstrap.engine.Waiter;
import eu.wohlben.qits.cli.bootstrap.platform.Docker;
import eu.wohlben.qits.cli.bootstrap.platform.Git;
import eu.wohlben.qits.cli.bootstrap.platform.RunState;
import eu.wohlben.qits.cli.bootstrap.platform.CheckoutProjectSource;
import eu.wohlben.qits.cli.bootstrap.platform.Estate;
import eu.wohlben.qits.cli.bootstrap.platform.GitModules;
import eu.wohlben.qits.cli.bootstrap.platform.PinnedVersions;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.platform.PrivateEdgeResolvers;
import eu.wohlben.qits.cli.bootstrap.platform.SourceNames;
import eu.wohlben.qits.cli.bootstrap.platform.TargetSlots;
import eu.wohlben.qits.cli.bootstrap.platform.ZoneServers;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import eu.wohlben.qits.cli.bootstrap.proc.ProcessRunner;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.ui.Format;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Everything the phases share: the tools, the addresses and the run's own state. */
public class Boot {

    public static final String NETWORK = "qits-net";

    /**
     * <b>The second network this run joins, beside {@link #NETWORK}</b>: the encrypted overlay every
     * {@code exposure: private} application lives on (qits-2811). The deployer puts a private
     * service there and nowhere else, so from the first seed deploy on, an alias like
     * {@code <env>-qits-idp} answers only on this network — the {@code network} phase joins it so
     * that every alias call of the run keeps resolving. See {@link PlatformModel#PRIVATE_NETWORK}.
     */
    public static final String PRIVATE_NETWORK = PlatformModel.PRIVATE_NETWORK;

    /**
     * The public labels the routed clients are dialled at once the edge is ready —
     * {@code <label>.qits.<domain>}. qits-artifacts is {@code registry}, the name a docker client
     * understands ({@link PlatformModel#EDGE_APPS}); the others are their applications' own
     * {@link PlatformModel#browserLabel}.
     */
    public static final String RELEASE_LABEL = "release";
    public static final String MAINTENANCE_LABEL = "maintenance";
    public static final String DEPLOYMENTS_LABEL = "deployments";
    public static final String PROJECTS_LABEL = "projects";
    public static final String IDP_LABEL = "idp";
    public static final String REGISTRY_LABEL = "registry";

    public final BootstrapConfig config;
    public final RunLog log;
    public final ProcessRunner runner;
    public final Docker docker;
    public final Git git;
    /** The bootstrap-only sidecar; it never enters the deployer's settings. */
    public final BootstrapIngressLifecycle ingress;
    public final RunState state = new RunState();

    public final Http http;
    /**
     * <b>Where every platform API call below is dialled</b>: the service's alias until
     * {@code names-ready} has proved its public name, {@code https://<label>.qits.<domain>} from then
     * on, latched for the rest of the run — but only for a PUBLIC application
     * ({@link PlatformModel#publicLabel}). A private one stays on its alias for the whole run,
     * resolved over {@link #PRIVATE_NETWORK}. One resolver, so no phase decides it for itself.
     */
    public final EdgeAddresses addresses;
    public final ArtifactsApi artifacts;
    /** The git host, a service of its own since the byte-plane split. */
    public final GitHostApi githost;
    /** qits-release: the train opens one release request per repository (qits-4061). */
    public final ReleaseApi release;
    /** qits-maintenance: what a consumer's request waits on before it opens. */
    public final MaintenanceApi maintenance;
    /** qits-system's targets doors, for this host's target. */
    public final SystemApi system;
    public final PdApi pd;
    /** qits-certificates, on its alias: whether the real certificate is held (qits-4836). */
    public final CertificatesApi certificates;
    public final IdpApi idp;
    /** The projects: where this run reads the {@code qits} project's id and slug. */
    public final ProjectsApi projects;
    /** The pin closure, read once — see {@link #pinnedVersions}. */
    private PinnedVersions pinned;
    private Estate estate;
    private SourceNames sourceNames;
    /** The checkouts the estate is derived from, at a ref; a test hands in a fixture instead. */
    private Function<String, CheckoutProjectSource.Checkouts> estateCheckouts = this::checkoutsAt;
    /**
     * The resolv.conf text the resolver edge's upstreams are read from (qits-2811): this
     * container's own, whose {@code # ExtServers:} line names the host's real upstreams — the right
     * ones for a container started on this host. A test hands in its own text.
     */
    Supplier<String> resolvConf = PrivateEdgeResolvers::ownResolvConf;
    /** What the zone's own name servers answer (qits-4838). A test hands in its own. */
    ZoneServers zoneServers = new ZoneServers();
    /** How long a resolver keeps the old address of a changed record. A test hands in less. */
    Duration recordTtl = Duration.ofSeconds(HetznerZone.TTL);
    /**
     * The image {@code names-ready}'s private probes run in (qits-2811): the payload image this run
     * is executing from, the one image the boot holds for certain — see
     * {@link eu.wohlben.qits.cli.bootstrap.api.HttpProbe}. Null outside a container. A test hands in
     * a name.
     */
    Supplier<String> probeImage = this::payloadImage;

    /** This host's memory, which decides what its target offers (qits-4827). A test hands in its own. */
    java.util.function.LongSupplier hostMemory = TargetSlots::hostMemoryBytes;

    private String payloadImage() {
        return docker.selfImage();
    }

    public Boot(BootstrapConfig config, RunLog log) {
        this(config, log, new ProcessRunner(log));
    }

    /**
     * The same run with the process runner given rather than made — the seam a test drives the
     * docker-shelling phases through, so what they put on a command line is provable without a
     * daemon. Everything else is built exactly as the running program builds it.
     */
    Boot(BootstrapConfig config, RunLog log, ProcessRunner runner) {
        this(config, log, runner, new Http());
    }

    /**
     * And with the http given too — the other half of the same seam. A phase that asks the
     * platform a question and then shells docker on the answer is only provable with both in a
     * test's hands.
     */
    Boot(BootstrapConfig config, RunLog log, ProcessRunner runner, Http http) {
        this.http = http;
        this.config = config;
        this.log = log;
        this.runner = runner;
        this.docker = new Docker(runner)
                // The buildctl client is a container, so a build's scratch directories have to sit
                // where the HOST daemon can bind-mount them by the same name. The sources directory
                // is mounted at its own path by the launcher and is this run's own to write in, so
                // it is the one place that is true of.
                .withBuildScratch(Path.of(config.src()).toAbsolutePath().normalize()
                        .resolve(".buildkit"));
        this.git = new Git(runner);
        this.ingress = new BootstrapIngressLifecycle(this);
        this.addresses = new EdgeAddresses(() -> DomainName.of(config), PlatformModel::publicLabel);
        // EVERY CLIENT BELOW THAT SENDS ONLY THE BOOTSTRAP'S BEARER is routed: the alias before
        // the edge is ready, its public name after — when its application is public. Every one of
        // them is private today (qits-2811), so all of them stay on their aliases, which answer on
        // qits-private. Two are not routed at all: qits-system, private and on its alias for good
        // (see SystemApi), and the git host, reached by the git transport, whose address
        // Boot.gitUrl decides — its alias too, githost being private — and at the same alias for
        // its repository registry (/githost/api), which git-repos adopts into.
        this.artifacts = new ArtifactsApi(http,
                addresses.route(REGISTRY_LABEL, config.artifactsUrl()),
                this::storeReadAuthorization);
        this.githost = new GitHostApi(http, config.gitHostUrl(), config.gitHostApiUrl(),
                this::githostToken);
        this.release = new ReleaseApi(http, addresses.route(RELEASE_LABEL, config.releaseUrl()),
                this::bootstrapToken);
        this.maintenance = new MaintenanceApi(http,
                addresses.route(MAINTENANCE_LABEL, config.maintenanceUrl()), this::bootstrapToken);
        this.system = new SystemApi(http, config.systemUrl(), this::bootstrapToken);
        this.pd = new PdApi(http,
                addresses.route(DEPLOYMENTS_LABEL, config.platformDeploymentsUrl()),
                this::bootstrapToken);
        this.certificates = new CertificatesApi(http, config.certificatesUrl(),
                this::bootstrapToken);
        this.idp = new IdpApi(http, addresses.route(IDP_LABEL, config.idpDialUrl()));
        this.projects = new ProjectsApi(http,
                addresses.route(PROJECTS_LABEL, config.projectsUrl()), this::bootstrapToken);
    }

    /**
     * <b>Every library version this boot has to publish, not just the checked-out one.</b> Read
     * once per run out of the checkouts the {@code sources} phase stood, and the warnings are said
     * once here rather than by each of the phases that ask.
     * <p>
     * Lazy because the answer needs every checkout, and the first phase that asks is the first one
     * after {@code sources}. See {@link PinnedVersions} for why one version per library is not
     * enough on a platform with an empty store.
     */
    public PinnedVersions pinnedVersions(PhaseContext ctx) {
        if (pinned == null) {
            pinned = PinnedVersions.read(estate().repos(), checkouts(),
                    PinnedVersions.Producers.of(estate()));
            pinned.all().forEach((producer, versions) ->
                    ctx.log("  " + PlatformModel.repo(producer) + " is still pinned at " + versions));
            pinned.warnings().forEach(ctx::warn);
        }
        return pinned;
    }

    /**
     * <b>What the platform is made of, as its checkouts declare it</b> (qits-3) — derived once per
     * run, at the revision the boot builds ({@link PinnedVersions#HEAD}), the first time a phase
     * asks. That is after {@code sources}, which is the phase that makes the checkouts; a cycle in
     * the declarations fails the asking phase, naming every member.
     */
    public Estate estate() {
        if (estate == null) {
            estate = Estate.derive(estateCheckouts.apply(PinnedVersions.HEAD));
        }
        return estate;
    }

    /**
     * <b>What the sources call the platform they were written on</b> (qits-4823), read once per run
     * from the {@code main} of the checkouts. {@code sources} asks first, so files that disagree
     * stop the boot before anything is built.
     */
    public SourceNames sourceNames() {
        if (sourceNames == null) {
            sourceNames = new SeedPhases(this).readSourceNames();
        }
        return sourceNames;
    }

    /** These names rather than what the checkouts say — for the tests that have no checkouts. */
    void nameSources(SourceNames names) {
        this.sourceNames = names;
    }

    /**
     * The same derivation at another ref, not kept: {@code sources} asks it at {@code main} to
     * decide which checkouts carry version identity before it stands any of them at a tag.
     */
    public Estate estateAt(String ref) {
        return Estate.derive(estateCheckouts.apply(ref));
    }

    /** Derive from {@code checkouts} rather than this run's clones — the tests' fixture. */
    void deriveEstateFrom(CheckoutProjectSource.Checkouts checkouts) {
        this.estateCheckouts = ref -> checkouts;
        this.estate = null;
    }

    private CheckoutProjectSource.Checkouts checkoutsAt(String ref) {
        Path gitmodules = state.wrapperDir.resolve(GitModules.FILE);
        String text;
        try {
            text = java.nio.file.Files.readString(gitmodules);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException("cannot read " + gitmodules
                    + " — the platform's repositories are the wrapper's submodules", e);
        }
        return CheckoutProjectSource.Checkouts.atRef(text, checkouts(), ref);
    }

    /**
     * <b>The checkouts, as the pin closure reads them.</b> Three questions and no more: one file at
     * a ref, the Dockerfiles of a ref, and what a repository's newest release tag is — the last
     * because an image producer carries no pom version, and its release tag IS its image tag.
     * <p>
     * The Dockerfile listing is deliberately narrow: the root and {@code docker/}, which is where
     * every repository of this estate keeps them. A recursive listing would read a whole tree to
     * find two files, and past the capture limit it would read a truncated one.
     */
    private PinnedVersions.Sources checkouts() {
        return new PinnedVersions.Sources() {

            @Override
            public String at(String name, String ref, String path) {
                return git.fileAt(state.repoDir(name), ref, path);
            }

            @Override
            public List<String> dockerfiles(String name, String ref) {
                Path repo = state.repoDir(name);
                List<String> paths = new ArrayList<>();
                for (String file : git.namesAt(repo, ref, "")) {
                    if (file.startsWith("Dockerfile")) {
                        paths.add(file);
                    }
                }
                for (String file : git.namesAt(repo, ref, "docker")) {
                    if (file.startsWith("Dockerfile")) {
                        paths.add("docker/" + file);
                    }
                }
                return paths;
            }

            @Override
            public String gitlink(String name, String ref, String path) {
                return git.gitlinkAt(state.repoDir(name), ref, path);
            }

            @Override
            public String releaseVersion(String name) {
                return PlatformModel.newestRelease(
                        git.tagsNewestFirst(state.repoDir(name), "main"));
            }
        };
    }

    /**
     * <b>The storage id this run seeded a repository's bare under</b> — what an earlier phase of
     * this run or of an earlier one recorded, and a fresh mint
     * ({@link PlatformModel#seedStorageId}) for one nothing has recorded yet.
     * <p>
     * <b>The mint happens HERE, once per repository per run, and the answer is kept.</b> A storage
     * id is a UUID with nothing to derive it from, so a second call that minted again would address
     * a bare this run never created — and {@code git-repos} writes what this answers into
     * {@code .qits-bootstrap.env} as each bare is made, which is what carries the pairing across a
     * resumed or repeated run. Never re-derived at a call site.
     */
    public String storageId(String name) {
        return state.repositoryIds.computeIfAbsent(PlatformModel.repo(name),
                repo -> PlatformModel.seedStorageId());
    }

    /**
     * <b>WHERE THIS RUN PUSHES A REPOSITORY, and it changes exactly once per boot.</b>
     * <p>
     * Before {@code git-repos} there is no registry row to resolve a name through, so the
     * address is the internal {@code /git/<storage id>} — which is what that phase's own lifecycle
     * PUTs use and the only thing they can use. From that phase onward it is the public
     * {@code /git/<project slug>/<repoName>}, and every PUSH of the run is on that side of the line:
     * the git host's registry answers from the start and qits-projects is a seed service, so the
     * pairing is registered before the first push rather than forty phases into the deploy train.
     * <p>
     * The switch is not a tidiness. The git host's own deployment closes the id-addressed scheme to
     * everything but qits-projects' client, so a run still pushing the old address would be 403 for
     * the rest of the train. It is also what puts the two name fields on the push's event, which is
     * what gives every later build a {@code QITS_CI_PROJECT_ID} and a sibling url that resolves.
     * <p>
     * One method, so no phase decides this for itself.
     */
    public String gitUrl(String name) {
        if (state.repositoriesRegistered) {
            return githost.gitUrl(projectSlug(), PlatformModel.repo(name));
        }
        return githost.gitUrl(storageId(name));
    }

    /**
     * The slug of the platform's own project, which the git host knows its repositories under. A run
     * that never read it takes the slug this project has on every platform this program seeds.
     */
    public String projectSlug() {
        return state.projectSlug == null || state.projectSlug.isBlank()
                ? PlatformModel.PROJECT : state.projectSlug;
    }

    /**
     * <b>The registry name the HOST's daemon pushes and pulls through, and there is one:
     * {@code registry.qits.<domain>}</b> — the name every puller of the platform uses, and the
     * name the docker credential a push writes is for. There is no loopback vhost any more (owner
     * ruling 2026-11-05): a bootstrap WAITS until the edge serves this name over a certificate the
     * JVM trusts — {@code registry-ready}, see {@link #registryCertificateProven()} — and pushes
     * nothing before that. The seed deploys that pull these images dial the same name, so they
     * never needed anything earlier.
     */
    public String registryHost() {
        return EdgeAddresses.host(REGISTRY_LABEL, config.requiredDomain());
    }

    /**
     * <b>Has {@code registry-ready} (or {@code names-ready}) proved {@code registry.qits.<domain>}
     * over a trusted certificate?</b> The one condition every image push of this run is gated on:
     * a placeholder or staging certificate is a failed handshake, which proves nothing, so the
     * latch is not set and every push is held.
     */
    public boolean registryCertificateProven() {
        // PROVEN, not routed: the registry is private, so the run's own store reads stay on its
        // alias, while the host daemon's pushes go to this public name all the same.
        return addresses.proven(REGISTRY_LABEL);
    }

    /** Fails the phase, with the command's own last words attached. */
    public static void must(ProcessResult result, String what) {
        if (!result.ok()) {
            throw new IllegalStateException(what + " (exit " + result.exitCode() + ")\n"
                    + result.tailText(20));
        }
    }

    /** How long a push may keep failing before the boot gives up on it, and how often it retries. */
    static final Duration PUSH_WINDOW = Duration.ofSeconds(90);
    static final Duration PUSH_RETRY = Duration.ofSeconds(5);

    /**
     * Every push to the platform git host goes through here, retried inside a bounded window.
     * <p>
     * The boot deploys the platform's OWN postgres mid-run, and that cutover severs every
     * service's connection pool for a few seconds. Measured on the 2026-08-11 boot: phase 51
     * deployed qits-oci-postgresql, phase 52's push of qits-platform-idp landed in the flux, the
     * git host misanswered it, and git exited 128 — a 30-minute boot killed at 52/67 by a
     * transient the boot itself caused.
     * <p>
     * The retry is on ANY failure, not on a matched message: a push is idempotent (an up-to-date
     * one is a no-op), so a genuine misconfiguration costs only this window before it fails with
     * git's own last words. The token is masked here rather than at the call sites, so no retried
     * or printed command can carry it to the screen.
     */
    public ProcessResult push(PhaseContext ctx, String what, Path repo, String url,
                              List<String> options, String refspec) throws Exception {
        return pushRetrying(ctx, what, PUSH_WINDOW, PUSH_RETRY,
                () -> git.push(repo, url, options, refspec, config.pushToken(), githostToken(), ctx::log),
                System::currentTimeMillis, Thread::sleep);
    }

    /** The clock and the sleep are arguments so a test can spend the window in no time at all. */
    static ProcessResult pushRetrying(PhaseContext ctx, String what, Duration window,
                                      Duration interval, Supplier<ProcessResult> attempt,
                                      Waiter.Clock clock, Waiter.Sleeper sleeper) throws Exception {
        long start = clock.millis();
        List<ProcessResult> tries = new ArrayList<>();
        try {
            // Waiter, so a push that keeps failing looks like every other wait in this program:
            // what is being pushed, what the last attempt said, how long, and when it gives up.
            return Waiter.await(ctx, "the push of " + what, window, interval, () -> {
                ProcessResult result = attempt.get();
                tries.add(result);
                if (result.ok()) {
                    return Waiter.Poll.done(result, "pushed");
                }
                String words = lastWords(result);
                ctx.log("  push of " + what + " failed (exit " + result.exitCode() + "): " + words);
                return Waiter.Poll.pending("attempt " + tries.size() + " failed: " + words);
            }, clock, sleeper);
        } catch (TimeoutException giveUp) {
            ProcessResult last = tries.getLast();
            throw new IllegalStateException("push of " + what + " failed " + tries.size()
                    + (tries.size() == 1 ? " time over " : " times over ")
                    + Format.duration(Duration.ofMillis(clock.millis() - start))
                    + " (exit " + last.exitCode() + "). Last words:\n" + last.tailText(20));
        }
    }

    /** How often a clone or a refresh is tried, and the pause between two tries. */
    static final int FETCH_TRIES = 4;
    static final Duration FETCH_PAUSE = Duration.ofSeconds(15);

    /**
     * <b>A clone or a refresh, tried again when the network lost it</b> (qits-4838): the sources
     * are about fifty of them, and one reset connection stopped the run. A repository that is not
     * there, or that asks for a login, is refused on the first try and named.
     */
    public void fetch(PhaseContext ctx, String what, String from, String hint,
                      Supplier<ProcessResult> attempt) throws Exception {
        fetchRetrying(ctx, what, from, hint, attempt, System::currentTimeMillis, Thread::sleep);
    }

    static void fetchRetrying(PhaseContext ctx, String what, String from, String hint,
                              Supplier<ProcessResult> attempt, Waiter.Clock clock,
                              Waiter.Sleeper sleeper) throws Exception {
        int[] tries = {0};
        // The tries are what ends this, not the time: one try may be a long download.
        Waiter.await(ctx, "the " + what, Duration.ofHours(3), FETCH_PAUSE, () -> {
            ProcessResult result = attempt.get();
            if (result.ok()) {
                return Waiter.Poll.done(result, "done");
            }
            if (Git.refused(result)) {
                must(result, what + " failed: " + from + " does not exist, has no main branch, or "
                        + "may not be read without a login. It may be private");
            }
            if (!Git.worthRetrying(result)) {
                must(result, what + " failed — " + hint);
            }
            if (++tries[0] == FETCH_TRIES) {
                must(result, what + " from " + from + " failed " + FETCH_TRIES + " times. Rerun to "
                        + "go on: what is cloned already is kept");
            }
            String seen = "try " + tries[0] + " of " + FETCH_TRIES + " failed: " + lastWords(result);
            ctx.log("  " + what + ", " + seen);
            return Waiter.Poll.pending(seen);
        }, clock, sleeper);
    }

    /** The last thing a failed command said. Already masked: the runner masks every line it reads. */
    static String lastWords(ProcessResult result) {
        List<String> tail = result.tail();
        for (int i = tail.size() - 1; i >= 0; i--) {
            if (!tail.get(i).isBlank()) {
                return tail.get(i);
            }
        }
        return "no output";
    }

    /**
     * <b>THE ONE AUDIENCE THIS PROGRAM ASKS FOR.</b>
     * <p>
     * It used to ask for a peer's own wire alias per call — {@code <env>-qits-githost} for a push,
     * {@code <env>-qits-projects} for the project listing — which meant the bootstrap's client had to
     * be granted every audience on the platform and each grant had to be remembered by hand. It
     * asks for {@code qits-platform} instead: the platform-wide audience the idp puts on every
     * token it mints, and which a database service client holds beside its {@code qits:system}
     * role, both fixed in idp code. It is what every guarded service on this platform validates,
     * and the only name any of them does.
     * <p>
     * One constant, so no call site spells it. A spelling nothing mints is a 401 with nothing in
     * any log to say why.
     */
    public static final String PLATFORM_AUDIENCE = "qits-platform";

    /**
     * <b>The bootstrap's own machine token</b>, for every call this run makes into the platform by
     * hand — {@link ReleaseApi}, {@link PdApi} and {@link ProjectsApi} all read it through this
     * reference, and present nothing else. Owner ruling 2026-10-18: a service calling another
     * sends ONLY its own bearer, never a forwarded-identity pair beside it and never a pair as a
     * fallback when there is none to present — so this never answers null. A caller that cannot be
     * given one fails closed, loudly, through {@link #platformToken}.
     * <p>
     * It presents THIS program's client rather than borrowing a service's, and that is the change
     * the seed-client work made possible: there is no borrowed pair to present any more, because
     * the seed services' secrets are the idp's and the deployer registry's rather than this run's.
     * The calls stand in for announcements a service never sent, and a token that says
     * "qits-bootstrap" is the honest one for them.
     * <p>
     * <b>Cached to its expiry</b>, the same reason {@link #storeReadAuthorization} is: several of
     * the calls that read this are polled every few seconds for the length of a release build or a
     * deployment wait, and minting one from the idp per poll would be thousands of them.
     */
    public String bootstrapToken() {
        return platformToken();
    }

    /**
     * The same token qits-githost is always protected, so a push has no anonymous arm to fall back
     * to either.
     */
    public String githostToken() {
        return platformToken();
    }

    /** The token behind {@link #bootstrapToken} and {@link #githostToken}, and its expiry. */
    private String platformTokenValue;
    private Instant platformTokenExpiry;

    private String platformToken() {
        if (platformTokenValue != null && Instant.now().isBefore(platformTokenExpiry)) {
            return platformTokenValue;
        }
        if (state.bootstrapSecret == null || state.bootstrapSecret.isBlank()) {
            throw new IllegalStateException("no secret for the "
                    + PlatformModel.bootstrapClientId(config.envName())
                    + " client — .qits-bootstrap.env and the running idp disagree");
        }
        Instant minted = Instant.now();
        IdpApi.Token token = idp.minted(state.bootstrapClientId, state.bootstrapSecret,
                PLATFORM_AUDIENCE);
        platformTokenValue = token.value();
        platformTokenExpiry = token.expiryFrom(minted);
        return platformTokenValue;
    }

    /** The token behind {@link #storeReadAuthorization}, and when it stops being one. */
    private String storeReadToken;
    private Instant storeReadExpiry;

    /**
     * <b>What a READ at qits-artifacts presents</b> — this run's own machine token — or null where
     * there is nothing to present yet.
     * <p>
     * Reads at the store are behind the machine gate like everything else, so the probes that
     * decide whether a publish is needed have to carry a credential of their own. It is the
     * BOOTSTRAP's, not the publishing credential: the publishing one is commissioned for the
     * publish phase and handed back at the end of it, while these probes go on running for the
     * rest of the boot — the release replays poll them for hours.
     * <p>
     * <b>Null is the honest answer three times over, and none of them weakens a gated store.</b>
     * The gate is off, so nothing is being asked for; no bootstrap pair is recorded yet, which on a
     * bootstrap from nothing is every phase before {@code idp-bootstrap-client}; or the idp is not
     * up yet, which is every phase before {@code seed-idp}. No phase before {@code seed-idp} reads
     * the store at all since qits-889 — there is none to read until the seed stack is up — so the
     * last two are the answer for a caller that asks too early, and a gated store answers its
     * uncredentialed read with a 401, loudly, rather than quietly serving it.
     * <p>
     * <b>Cached to its expiry</b>, because this is called per probe and a release replay probes
     * every few seconds for the length of a native build: minting a token per poll would be
     * thousands of them.
     */
    // Synchronized: the event feed's thread asks for it too (qits-3273).
    public synchronized String storeReadAuthorization() {
        // Through the edge a read needs a bearer whatever the store's own gate says: the edge
        // gates every method on the registry name, reads included.
        if (!config.machineAuth() && !addresses.throughEdge(REGISTRY_LABEL)) {
            return null;
        }
        if (storeReadToken != null && Instant.now().isBefore(storeReadExpiry)) {
            return "Bearer " + storeReadToken;
        }
        if (state.bootstrapSecret == null || state.bootstrapSecret.isBlank() || !idp.ready()) {
            return null;
        }
        Instant minted = Instant.now();
        IdpApi.Token token = idp.minted(state.bootstrapClientId, state.bootstrapSecret,
                PLATFORM_AUDIENCE);
        storeReadToken = token.value();
        storeReadExpiry = token.expiryFrom(minted);
        return "Bearer " + storeReadToken;
    }

    /** The publishing identity, made on first use and handed back by {@link #releasePublishCredential}. */
    private BootstrapPublishCredential publishCredential;

    /**
     * <b>What a PUBLISH into qits-artifacts presents</b> — a credential of kind
     * {@code bootstrap-publish}, commissioned on first use. <b>Never null: the bootstrap never
     * publishes bare</b> (qits-889).
     * <p>
     * Only CI may publish (user ruling 2026-09-13), so the store's anonymous publishing door is
     * closed and {@code qits:ci-run} is the only role that opens it. This run publishes before any
     * CI exists, so it commissions itself that role for its publish phases and hands it back when
     * the last of them ends — see {@link BootstrapPublishCredential}.
     * <p>
     * <b>The machine gate being off changes nothing here.</b> A store with the gate off ignores
     * the credential; the bootstrap commissions and presents it all the same, so a publish is the
     * same act on every platform and no branch of this program knows how to publish without one.
     * No idp, no recorded bootstrap secret, or a refused commission stops the phase with the reason
     * — every publish is planned after {@code seed-idp}, so meeting one of those is a defect, not a
     * mode.
     *
     * @param ctx the phase that is about to publish, so who it publishes as is on the screen
     * @throws IllegalStateException when there is no credential to present
     */
    public String publishAuthorization(PhaseContext ctx) {
        BootstrapPublishCredential credential = publishCredential(ctx);
        String authorization = credential.authorization();
        ctx.log("  publishing as " + credential.clientId() + " ("
                + BootstrapPublishCredential.CONTEXT_KIND + ", may push nothing)");
        return authorization;
    }

    /**
     * <b>What a {@code docker push} into the store presents</b>: the same publishing credential,
     * as the id and secret docker's own token dance needs — never null, on the terms of
     * {@link #publishAuthorization}.
     */
    public BootstrapPublishCredential.Pair publishPair(PhaseContext ctx) {
        BootstrapPublishCredential credential = publishCredential(ctx);
        BootstrapPublishCredential.Pair pair = credential.pair();
        ctx.log("  pushing as " + pair.clientId() + " ("
                + BootstrapPublishCredential.CONTEXT_KIND + ", may push no git ref)");
        return pair;
    }

    /**
     * The credential both forms present, made on first use — or the phase stops, saying why there
     * is none. Whether the machine gate is on is not asked.
     */
    private BootstrapPublishCredential publishCredential(PhaseContext ctx) {
        if (publishCredential != null) {
            return publishCredential;
        }
        if (state.bootstrapSecret == null || state.bootstrapSecret.isBlank()) {
            throw new IllegalStateException("no publishing credential: the "
                    + PlatformModel.bootstrapClientId(config.envName()) + " client has no "
                    + "recorded secret to commission one with (idp-bootstrap-client did not run, or "
                    + ".qits-bootstrap.env lost it) — the bootstrap never publishes without one");
        }
        if (!idp.ready()) {
            throw new IllegalStateException("no publishing credential: the idp at "
                    + config.idpDialUrl() + " is not answering, so none can be commissioned — "
                    + "the bootstrap never publishes without one");
        }
        if (!config.machineAuth()) {
            ctx.log("  the machine gate is off — the store will not ask, the credential is "
                    + "presented all the same");
        }
        if (publishCredential == null) {
            publishCredential = new BootstrapPublishCredential(http, idp, config.idpDialUrl(),
                    state.bootstrapClientId, state.bootstrapSecret,
                    PlatformModel.bootstrapClientId(config.envName()), PLATFORM_AUDIENCE);
        }
        return publishCredential;
    }

    /**
     * <b>Hands the publishing credential back.</b> Idempotent, and called from both ends: the
     * phase that closes the publish half of the boot, and {@code BootstrapCommand}'s own
     * {@code finally}, which is what covers a publish that threw — a leaked publishing identity is
     * the failure the ruling exists to prevent, and a failed run is when one would be left.
     *
     * @return what happened, for a phase to log, or empty when there was nothing to hand back
     */
    public String releasePublishCredential() {
        return publishCredential == null ? "" : publishCredential.delete();
    }

    /**
     * <b>Runs the boot's phases and hands the publishing credential back whatever happens.</b>
     * <p>
     * A failed phase ENDS the run — the engine breaks out of its loop — so the phase that hands the
     * credential back is not reached when a publish fails, which is precisely the case the ruling
     * cares about. This is the one place that is reached either way, so it is where the hand-back
     * has to sit; the phase above it is what makes the lifetime short and visible on a boot that is
     * going well.
     */
    public RunResult runPhases(PhaseEngine engine, List<Phase> phases) {
        try {
            return engine.run(phases);
        } finally {
            String handedBack = releasePublishCredential();
            if (!handedBack.isEmpty()) {
                log.line("publishing credential: " + handedBack);
            }
        }
    }

    /**
     * The publishing credential, given rather than commissioned — the seam a test proves the
     * hand-back through, since commissioning one takes a running idp. Nothing in the program calls
     * it: {@link #publishAuthorization} makes the real one.
     */
    void publishCredential(BootstrapPublishCredential credential) {
        this.publishCredential = credential;
    }

    /** Waits for a health endpoint, saying which one and what it last answered. */
    public void awaitHealth(PhaseContext ctx, String what, Supplier<Http.Response> probe)
            throws Exception {
        Waiter.await(ctx, what, config.healthTimeout(), Duration.ofSeconds(5), () -> {
            Http.Response response = probe.get();
            return response.ok()
                    ? Waiter.Poll.done(response, "ready")
                    : Waiter.Poll.pending(response.describe());
        });
        ctx.log("  " + what + " ready");
    }
}

package eu.wohlben.qits.cli.bootstrap.config;

import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.time.Duration;
import java.util.Optional;

/**
 * The bootstrap's knobs, one for one with the ones {@code qits-local-up.sh} reads from the
 * environment.
 * <p>
 * Quarkus reads a {@code .env} file in the working directory as an environment source, so every
 * name below is set the way the script's was: {@code QITS_PORT=8080} in {@code .env} or in the
 * real environment. Both spellings reach the same property — {@code qits.git-host-port} is
 * {@code QITS_GIT_HOST_PORT}.
 */
@ConfigMapping(prefix = "qits")
public interface BootstrapConfig {

    /** Git org used when a repository has no local checkout to clone from. */
    @WithDefault("https://github.com/QuicklyIterateTheSoftware")
    String orgUrl();

    /**
     * The wrapper repository (qits-qits or a worktree of it) whose submodule checkouts are the
     * sources. This is what replaces the script's {@code /out} mount: the checkouts are read where
     * this run sees them, and every path it puts on a docker command line — a build context, a
     * {@code docker cp} source, the compose file — is read by the client rather than by the daemon,
     * so nothing has to mean the same thing on both sides.
     * <p>
     * Optional, and the absence is the ordinary case: this CLI is a submodule of the wrapper, so
     * {@link WrapperDir} finds it by walking up from the working directory. Set this to run from
     * somewhere else entirely.
     */
    Optional<String> wrapperDir();

    /**
     * Where sources are cloned to. The clone is not ceremony: seed builds copy each built client
     * bundle into the tree and may commit a pipeline config, and neither belongs in the user's own
     * checkout.
     */
    @WithDefault(".qits-bootstrap-src")
    String src();

    /**
     * <b>The host's one HTTP port, bound by qits-platform-edge, and now the door of the whole
     * platform.</b> The edge publishes it beside 443, where every public name —
     * {@code registry.qits.<domain>}, {@code mirror.qits.<domain>}, {@code githost.qits.<domain>}
     * included — is served over TLS (the private ones by the private edge, qits-2811). Seed calls
     * use their fixed service aliases on qits-net and qits-private; neither those services nor
     * the byte plane publishes another host port.
     */
    @WithDefault("8080")
    int port();

    /**
     * qits-githost's old host port. <b>Nothing publishes it any more</b> — neither the seed, which
     * comes up inside the stack, nor the deployment.
     * <p>
     * The url a person clones has moved twice: it was
     * {@code localhost:8081/artifacts/git/<repo>} while the git routes lived inside
     * qits-platform-artifacts, then this port after the byte-plane split gave the git host a
     * service of its own, and it is {@code https://githost.qits.<domain>} through the edge now —
     * where every method, reads included, needs a bearer.
     * <p>
     * The knob stays because the number is the one to reopen by hand while an edge is being
     * repaired, and because nothing else names it. Nothing in this CLI dials it: every phase that
     * pushes runs INSIDE the payload container, which joins qits-net in its second phase.
     */
    @WithDefault("8083")
    int gitHostPort();

    /**
     * <b>The domain this platform serves</b>, and the name the edge's Let's Encrypt certificate is
     * issued for.
     * <p>
     * <b>Required, though it has no default</b>: the platform addresses its services by subdomain
     * and CI reaches it only through its public names, so a boot without one could never pass and
     * {@code BootstrapCommand} refuses it up front ({@link DomainName#missingRefusal}).
     * <p>
     * The edge gets 80, 443 and a loopback management port with a certificate slot on a volume,
     * and a real Let's Encrypt certificate is ordered for the name. {@link #publicIp()} is
     * mandatory beside this, because the edge needs an address to write the node record with.
     * <p>
     * <b>THE ZONE IS AT HETZNER, AND THE EDGE KEEPS IT</b> (qits-2292). It writes
     * {@code node.<domain>}, the apex and one CNAME per host with {@code QITS_DNS_HETZNER_TOKEN} —
     * the seed edge directly, the deployed edge through qits-egress (qits-2618);
     * nothing is typed in by hand, and no wildcard is wanted. The {@code dns-records} phase waits
     * for the records the first push needs, and the closing report reads the zone back.
     * <p>
     * Validated by {@link DomainName}, on the host half, before the payload image is built: a typo
     * here would otherwise become a certificate request for a name nobody owns.
     * <p>
     * <b>Optional only as a PARSE.</b> An absent value is how the refusal finds out there is none;
     * past it, nothing reads this — every reader asks {@link #requiredDomain()}.
     */
    Optional<String> domain();

    /**
     * <b>The domain, as a plain value — the one point where it stops being optional.</b>
     * {@code BootstrapCommand} refuses a run without one before either half starts, so every phase,
     * every generated file and the closing report read it here rather than threading an
     * {@code Optional} that is never empty.
     *
     * @throws IllegalStateException with the refusal's own words, if a caller ever runs ahead of
     *     the refusal
     */
    default String requiredDomain() {
        return DomainName.of(this).orElseThrow(
                () -> new IllegalStateException(DomainName.missingRefusal(false)));
    }

    /**
     * <b>This host's public IPv4 address, and MANDATORY beside {@link #domain()}</b> —
     * {@code --public-ip} on the command line, {@code QITS_PUBLIC_IP} in {@code .env}.
     * <p>
     * It is what the edge writes the node record with: {@code node.<domain>} holds it, and every
     * public name is a CNAME to that record. The run cannot learn the address for itself — it is a
     * container behind a NAT — so it is told, and hands it to the seed edge and the deployed one.
     * <p>
     * Checked by {@link PublicIp} on the host half, beside the domain and in the same manner: four
     * dotted octets, and a hostname refused rather than resolved.
     */
    Optional<String> publicIp();

    /**
     * <b>Whether this run orders a real certificate, and from which Let's Encrypt directory.</b>
     * {@code staging} (the default), {@code production}, or {@code off}.
     * <p>
     * Staging by default, deliberately: the production directory rate-limits failed orders per
     * registered domain per week, and the thing most likely to fail on a first boot is the
     * DNS — a zone whose records the world has not seen yet cannot pass DNS-01. The staging
     * directory has generous limits and issues from an untrusted root, so a browser still refuses
     * the certificate; it proves the path and costs nothing when it fails.
     * <p>
     * Flipping to production is one rerun with this set. The edge notices the new mode, orders the
     * production certificate, atomically switches the PEM lineage and its TLS registry reloads it.
     * <p>
     * {@code off} keeps the placeholder certificate. Read by {@link Acme}, which refuses any other
     * word.
     */
    @WithDefault("staging")
    String acmeMode();

    /**
     * <b>The ACME account's contact address</b> — where Let's Encrypt sends expiry warnings if a
     * renewal ever stops happening.
     * <p>
     * Derived from the domain by default: {@code hostmaster@<domain>}, which is the same role
     * name the {@code hostmaster.<domain>} convention already carries. One convention, spelled
     * twice by one derivation, so a platform gains a working contact without a second knob to fill
     * in. Set this when the mail for that domain is not read.
     */
    Optional<String> acmeEmail();

    /**
     * <b>Names the edge's certificate must carry beyond the wildcards it derives</b>, separated by
     * commas or whitespace and written whole or relative to the domain.
     * <p>
     * The edge derives the apex, {@code *.<domain>}, {@code *.<env>.<domain>} per environment and
     * {@code *.<project>.<domain>} plus {@code *.<project>.<env>.<domain>} per project — every
     * depth its Host reading has, the project tier included. A wildcard covers ONE label, so what
     * belongs here is a name at some OTHER shape:
     * {@code QITS_ACME_EXTRA_SANS=status.support,legacy.acme.eu-west}.
     * <p>
     * <b>Not one per project any more.</b> That was the debt: the project wildcards are derived
     * live from qits-projects' events now, so a project created after this boot reaches the
     * certificate on its own. The knob is empty on an ordinary platform.
     * <p>
     * Generic on purpose. It says "put these names on the certificate" and knows nothing about
     * projects; {@link ExtraSans} is where the shape and the refusals live, and the
     * closing report prints what a run resolved, against the 100-name cap.
     */
    Optional<String> acmeExtraSans();

    /**
     * <b>The platform's Android signing key</b> (qits-2397): a path to a PKCS#12 keystore to
     * import, or {@code new} to have the platform make one. Required when the estate holds an
     * {@code archetype: android-app} repository, because an app signed with one key can never be
     * updated by another. {@link AndroidSigningKey} checks the shape and the pairing.
     */
    Optional<String> androidSigningKey();

    /** The keystore's password, in a file of its own; required with a keystore path. */
    Optional<String> androidSigningKeyPasswordFile();

    /** The directory {@code new} writes the made key to; required with {@code new}. */
    Optional<String> androidSigningKeyOut();

    /**
     * The Hetzner Cloud token for the domain's zone, and it has two holders (qits-2618). The SEED
     * edge reads it from a swarm secret and calls Hetzner directly, for the first certificate and
     * the first records; the deployer setting {@code qits-egress QITS_EGRESS_SECRET_HETZNER_DNS}
     * carries it to qits-egress, which the DEPLOYED edge calls through. This run also reads the
     * zone back with it ({@code dns-records}, the closing report) and never logs it.
     */
    Optional<String> dnsHetznerToken();

    /**
     * Existing Swarm secret containing the Hetzner token, for repeat bootstraps. It reaches the SEED
     * edge only: qits-egress's setting needs the value ({@link #dnsHetznerToken}).
     */
    Optional<String> dnsHetznerSecret();

    /**
     * qits-certificates on qits-net (qits-3273), with its path prefix: {@code /certificates/q}
     * for health and {@code /certificates/api} for its API. The seed stack starts it before the
     * registry, which serves what it writes.
     */
    default String certificatesUrl() {
        return "http://" + PlatformModel.wireAlias(PlatformModel.CERTIFICATES, envName()) + ":8080/certificates";
    }

    /**
     * <b>Whether this run configures the host against memory pressure</b> — systemd-oomd's two
     * slice rules, the omit list, and swap. {@code QITS_HOST_OOM=false} in {@code .env} turns it
     * off, and the {@code host-oom} phase then skips.
     * <p>
     * On by default because the host that livelocked was a host nobody had configured, and the
     * boot is the first heavy workload on a fresh one. Off is for a machine whose memory policy
     * somebody else owns — a managed node, or a laptop a person keeps their own swap on.
     */
    @WithDefault("true")
    boolean hostOom();

    /**
     * <b>Whether this run makes BBR the host's TCP congestion control</b> — the module, the sysctl
     * file and the running value. {@code QITS_HOST_BBR=false} in {@code .env} turns it off, and the
     * {@code host-bbr} phase then skips.
     * <p>
     * On by default because cubic collapses on a route that drops 1–2% of its packets and BBR does
     * not. Off is for a machine whose network tuning somebody else owns.
     */
    @WithDefault("true")
    boolean hostBbr();

    /** 1 = the seed images and the daemon binary exist; skip to compose and the pushes. */
    @WithDefault("false")
    boolean skipBuild();

    /**
     * <b>1 = deploy local mains instead of restoring the last release.</b> {@code --ship-mains} on
     * the command line, {@code QITS_SHIP_MAINS} in {@code .env}.
     * <p>
     * A bootstrap RESTORES by default: it points the deploy ref at the commit of each deployable's
     * newest release tag, so the platform comes back as its last released self. This flag is the
     * dev loop's spelling — the deploy ref follows main's head, which is what the boot always did
     * and what shipped an unreleased stack by accident on 2026-08-08. Now it takes saying so.
     * <p>
     * It changes ONE thing: where the deploy ref points. Local mains are pushed either way (the
     * repositories need their history and the catalog needs the shape), the seed phase builds from
     * main either way, and every wait, event and deployer call downstream is identical.
     */
    @WithDefault("false")
    boolean shipMains();

    /**
     * <b>1 = keep the bootstrap's seed-only caches, and any legacy buildx builder, when the run
     * ends.</b> {@code QITS_KEEP_BUILDER} in {@code .env}, off by default.
     * <p>
     * The name is older than what it now guards. It used to keep a {@code qits-bootstrap-builder-v<n>}
     * buildx builder alive, whose state volume measured 13.7 GB on wohlben.eu; the bootstrap builds
     * through {@code qits-buildkitd} now, and THAT container is never removed by a run at all —
     * it is the platform's from its first deployment on. What this flag decides is the seed's own
     * caches, {@code qits-maven-seed} and {@code qits-maven-cache}, plus the sweep of whatever
     * buildx era a host still carries.
     * <p>
     * <b>What saying yes buys, and what it costs.</b> The dev loop reruns the boot, so it wants the
     * warm caches: a re-bootstrap without them re-fetches the dependency world from Maven Central.
     * A server bootstraps once and then needs the disk, so it does not.
     */
    @WithDefault("false")
    boolean keepBuilder();

    /** How long to wait per application deployment. */
    @WithDefault("3600")
    Duration deployTimeout();

    /**
     * How long a consumer's release request waits for qits-maintenance to know the versions its
     * producers released earlier in the train (qits-4061).
     */
    @WithDefault("900")
    Duration maintenanceTimeout();

    /**
     * How long to wait for one repository's release request to reach {@code FINALIZED}: built,
     * tagged, deployed and merged (qits-4061). An hour: one uncached image build was measured at
     * 35 minutes.
     */
    @WithDefault("3600")
    Duration releaseTimeout();

    /**
     * How long the {@code names-ready} gate waits for the platform's own edge to serve the names this
     * host's runner dials — over a TRUSTED certificate, which the edge orders itself
     * and which Let's Encrypt usually issues within minutes of the records resolving.
     */
    @WithDefault("1800")
    Duration edgeReadyTimeout();

    /** How long to wait for a seed service to report ready. */
    @WithDefault("120")
    Duration healthTimeout();

    /** How often the deployment and run polls ask again. */
    @WithDefault("10")
    Duration pollInterval();

    /**
     * The git host's push token — what {@code -o qits.token=<value>} must equal to push a
     * protected default branch. A fixed default on purpose: the value must be the same across
     * reruns and nameable in the docs that teach the escape hatch.
     */
    @WithDefault("local-dev")
    String pushToken();

    /** 1 = machine-token enforcement ON for ci, deployments, artifacts and the idp. */
    @WithDefault("true")
    boolean machineAuth();

    /**
     * The standing environment's name, and <b>the platform environment</b>: the one tier the
     * platform plane is deployed into. {@code --platform-env} on the command line, {@code
     * QITS_ENV_NAME} in {@code .env}.
     * <p>
     * It is not only a label: the wire alias of every environment service is
     * {@code <this>-qits-<app>}, so it is inside every address the generated files carry, inside
     * every deployed container's name, and inside every idp client id.
     * <p>
     * {@code prod} by default, because the one environment a platform has is the one it serves
     * from. It was {@code dev} while the platform ran beside a real one; it does not.
     * <p>
     * <b>Changing it after a bootstrap is a new platform, not a rename</b>, and the {@code
     * environment} phase refuses rather than pretending otherwise. Moving the platform plane
     * between tiers on a live platform is a PATCH on the deployer's {@code pd_environment.platform},
     * and nothing here does it.
     */
    @WithDefault("prod")
    String envName();

    /** The full log of every command this run shells out to. */
    @WithDefault("qits-bootstrap-cli.log")
    String logFile();

    /**
     * <b>Set by the launcher and by nothing else</b>: 1 means "you are the payload — run the
     * phases". Unset means "you are on the host — build the payload image and run yourself in it".
     * <p>
     * It is the one knob that is not a person's to answer, and it lives here rather than in a
     * schema of the host half's own, because there is one program and one configuration contract.
     * Setting it by hand runs the phases on the host, where the first address they dial does not
     * resolve.
     */
    @WithDefault("false")
    boolean inContainer();

    /** Lines of the running step's output kept for the body region. */
    @WithDefault("2000")
    int tailLines();

    /** 0 = never draw the live UI, even on a terminal that could take it. */
    @WithDefault("true")
    boolean tui();

    /**
     * 0 = do not follow the platform's own events beside the boot's output.
     * <p>
     * On by default and free when nothing answers: the feed is one poll every few seconds on a
     * daemon thread, and for the first half of a bootstrap qits-events does not exist yet.
     */
    @WithDefault("true")
    boolean eventsFeed();

    /**
     * 0 = no browser view at all: the HTTP server never binds a port.
     * <p>
     * These three are read twice — here, and in {@code application.properties}, which maps them
     * onto {@code quarkus.http.*} so the server binds what they say. Change a default in both.
     */
    @WithDefault("true")
    boolean web();

    /**
     * The browser view's port. Away from 8080, which is the edge and the whole platform's door,
     * and away from 8081 to 8083, which the wrapper's break-glass scripts open by hand.
     */
    @WithDefault("8480")
    int webPort();

    /**
     * What the browser view binds. 0.0.0.0 by default: on WSL2 the browser lives on the Windows
     * side, and the localhost relay does not reliably forward WSL-loopback binds — a loopback
     * default made the view unreachable for exactly the person it exists for. Set 127.0.0.1 to
     * keep it off the LAN.
     */
    @WithDefault("0.0.0.0")
    String webHost();

    /**
     * A separate, short-lived bootstrap ingress.  It is deliberately not a deployment extra and
     * never joins the standing platform's routing table: it exists only while this command runs.
     */
    @WithDefault("true")
    boolean bootstrapIngress();

    /**
     * Whether to publish the disposable ingress on the platform domain ({@code :80}/{@code :443}) so
     * the live progress page is reachable at the same URL the normal edge takes over afterwards,
     * rather than on loopback only. On by default; set to {@code false} to keep it on loopback, at
     * {@link #bootstrapIngressHost()}.
     */
    @WithDefault("true")
    boolean bootstrapIngressPublic();
    // WHETHER PUBLIC MODE IS TLS IS NOT A CONFIGURATION QUESTION, and there is deliberately no knob
    // for it: it depends on whether the certificate volume holds a pair, which is a fact about the
    // machine. See BootstrapIngressMode.

    /** The loopback host port of the short-lived bootstrap ingress, kept away from the edge. */
    @WithDefault("8481")
    int bootstrapIngressPort();

    /** The host-side bind for that ingress.  Loopback is the safe default for a bootstrap UI. */
    @WithDefault("127.0.0.1")
    String bootstrapIngressBind();

    /**
     * The only Host header the LOOPBACK ingress accepts, apart from its optional port — the mode
     * {@code QITS_BOOTSTRAP_INGRESS_PUBLIC=false} asks for. Public mode answers the domain instead.
     */
    @WithDefault("localhost")
    String bootstrapIngressHost();

    /** How long a retained ingress counts as this run's; an expired one is swept by the next. */
    @WithDefault("8h")
    Duration bootstrapIngressTtl();

    // THERE IS NO DEPLOY REF ANY MORE, and nothing here may derive one.
    //
    // envBranch() answered "environment/<name>" and every deploy pushed it. Deployment is driven by
    // a RELEASE now: qits-ci announces SoftwareRelease per published artifact, qits-deployments
    // turns the docker one into a deployment request and pulls qits/<app>:<version>. The deployer
    // matches no branch — pd_environment lost its branch column outright — so a ref by that name is
    // a branch nothing listens to, and seeding one would leave a dead ref on every repository of
    // every platform this program touches. main is the trunk, a tag is the release, and there is no
    // third ref.

    /**
     * <b>The idp's address</b> — what a consumer dials for discovery and what this program dials for
     * every call it makes. Environment-qualified like every other address on qits-net, because
     * qits-deployments gives a platform service the {@code <env>-<app>} alias beside its bare name
     * and the seed stack declares the same pair.
     * <p>
     * Derived rather than spelled, the way {@link #platformDeploymentsUrl} and {@link #eventsUrl}
     * are: {@link PlatformModel#dialAlias} qualifies every application the same way, now that
     * there is no plane left to branch on.
     */
    default String idpDialUrl() {
        return "http://" + PlatformModel.wireAlias("idp", envName()) + ":8080/idp";
    }

    /**
     * qits-artifacts on qits-net: the platform's OWN packages — the hosted Maven repository, the
     * hosted npm registry, the hosted OCI registry, the daemon binaries and the docs bundles.
     * <p>
     * <b>Every address below is a wire alias, because this CLI runs on qits-net and qits-private</b>
     * — the second for every {@code exposure: private} application, which the deployer puts there
     * and nowhere else (qits-2811). They were
     * {@code 127.0.0.1:<published port>} while it ran on the host. There is no switch between the
     * two: the run joins the network before it dials anything, so the in-network address is the
     * only one there is and nothing has to decide which shape to use.
     * <p>
     * <b>It carries the environment name since the byte-plane split.</b> This service is an
     * environment service again — the caches that made it platform-scoped are
     * {@link #mirrorUrl()} now — so its alias is qualified like ci's and the deployer's, and a
     * hard-coded qits-platform-artifacts resolves to nothing.
     * <p>
     * <b>It is the Go registry since qits-3560</b> ({@code PlatformModel.ARTIFACTS}): the Java
     * qits-artifacts is no seed service, and the paths under {@code /artifacts} are the same.
     */
    default String artifactsUrl() {
        return "http://" + PlatformModel.wireAlias(PlatformModel.ARTIFACTS, envName())
                + ":8080/artifacts";
    }

    /**
     * qits-platform-mirror on qits-net: everything THIRD-PARTY a build resolves, cached.
     * <p>
     * Scheme, host and port with NO path, which is the one address shape in this file that has to
     * be that way: this service answers under two unrelated prefixes — {@code /mirror/q} for its
     * health and the registries' own literals ({@code /artifacts/npm}, {@code /artifacts/maven},
     * {@code /v2}) for content — so a base with a path would be right for one caller and wrong for
     * the next. Each use appends what it wants.
     * <p>
     * A PLATFORM service, so the alias carries no tier: one cache of Maven Central serves every
     * environment on the machine, which is the whole reason this half of the byte plane stayed up
     * here when the rest went back to being per-tier.
     */
    default String mirrorUrl() {
        return "http://" + PlatformModel.wireAlias("mirror", envName()) + ":8080";
    }

    /**
     * qits-githost on qits-net, at the segment its Vert.x routes hard-code: {@code /git}.
     * <p>
     * The git smart-HTTP host is a service of its own since the byte-plane split — it was never an
     * artifact, it only shared the storage — and an ENVIRONMENT service, because every one of its
     * consumers already was one. A clone url is therefore
     * {@code http://<env>-qits-githost:8080/git/<repoId>}, and the {@code /artifacts} that used to
     * be in front of it is gone with the service that owned it.
     * <p>
     * The API and health root is a DIFFERENT prefix — see {@link #gitHostApiUrl()}.
     */
    default String gitHostUrl() {
        return "http://" + PlatformModel.wireAlias(PlatformModel.GITHOST, envName()) + ":8080/git";
    }

    /**
     * The git host's own segment: {@code /githost}, which carries its view, its API — the
     * repository registry {@code git-repos} adopts into and resolves names through, at
     * {@code /githost/api} — and its health at {@code /githost/q/health/ready}.
     * <p>
     * Two prefixes rather than one, because they answer to different owners. {@code /githost} is
     * the service's {@code quarkus.http.non-application-root-path} and moves with a config key;
     * {@code /git} is the git wire protocol, which treats the base as opaque and no key can move.
     * The two prefixes belong to the git host and are dialled at its fixed seed alias.
     */
    default String gitHostApiUrl() {
        return "http://" + PlatformModel.wireAlias(PlatformModel.GITHOST, envName())
                + ":8080/githost";
    }

    /**
     * qits-release at its own alias, with no path: each call appends its own {@code /release/...}.
     * It is private, so it stays on its alias for the whole run (qits-4061).
     */
    default String releaseUrl() {
        return "http://" + PlatformModel.wireAlias("release", envName()) + ":8080";
    }

    /** qits-maintenance at its own alias, with no path, for the same reason as {@link #releaseUrl()}. */
    default String maintenanceUrl() {
        return "http://" + PlatformModel.wireAlias(PlatformModel.MAINTENANCE, envName()) + ":8080";
    }

    /**
     * qits-system at its own alias: deployment routes are not there until the edge projects
     * deployment events, so the bootstrap cannot use a public route. Every call presents the
     * bootstrap's own bearer (qits-1333). It is not a seed service, so it answers only once the
     * train has deployed it — which is why the {@code target-*} phases come after the train.
     */
    default String systemUrl() {
        return "http://" + PlatformModel.wireAlias("system", envName()) + ":8080/system";
    }

    /**
     * qits-deployments at its fixed seed alias, for the reason above.
     * <p>
     * <b>The route segment HAS moved now, and the old rule was right about why it had not.</b> It
     * stayed {@code /platform-deployments} through the repository rename because a route names the
     * component rather than the repository, and every route of the service — its API, its health,
     * its client — hangs off this one base, so moving it to follow a rename alone would have bought
     * nothing and cost a flag day. What changed is the component itself: the platform tier the word
     * named is gone, so {@code platform} no longer distinguishes anything, and the segment is
     * {@code /deployments}. qits-deployments does still answer the old spelling — but only as a
     * temporary in-service reroute that rewrites the leading segment and logs one WARN naming the
     * caller, so a stale spelling is an entry on an inventory to be cleared, not a supported
     * address.
     * <p>
     * <b>This is the caller that could not afford to lean on that reroute.</b> A bootstrap is
     * the only thing that dials the deployer before anything else on the estate exists to, and a
     * wrong segment here never clears the deployer health wait: the reroute would have been the
     * single thing between a stale spelling and a boot that hangs on its timeout, with no running
     * platform anywhere to have caught it first. That is not a thing to leave load-bearing.
     * <p>
     * <b>The hostname is DERIVED, and that is what the 2026-08-17 plane move cost.</b> This method
     * spelled {@code <env>-qits-deployments} and therefore did not follow the plane list that
     * existed then: the moment the deployer moved plane, every call this
     * program makes to it — the environment reconcile, the build-event replay, the auth-plane probe
     * — would have gone to a name nothing answers to.
     */
    default String platformDeploymentsUrl() {
        return "http://" + PlatformModel.wireAlias("deployments", envName())
                + ":8080/deployments";
    }

    /**
     * qits-events — the BUS — at its fixed seed alias. This service serves everything it has
     * under that one segment, health included.
     * <p>
     * Dialled for one purpose: the seed health wait. Nothing this program does publishes or reads
     * an event over HTTP — the announcements travel ci's outbox and the deployer's subscriber — but
     * a bus nobody waited for is a bus the first green build can outrun.
     * <p>
     * Derived for the same reason the deployer's url is: the bus moved plane on the same day.
     */
    default String eventsUrl() {
        return "http://" + PlatformModel.wireAlias(PlatformModel.EVENTS, envName()) + ":8080/events";
    }

    /**
     * qits-projects at its fixed alias, with <b>no path</b> — the shape {@link #mirrorUrl()} has:
     * each call appends its own {@code /projects/...}.
     * <p>
     * <b>Its own alias, for the whole run</b>: qits-projects is private, so the latch never moves
     * it onto its public name ({@code EdgeAddresses}, qits-2811) and the alias answers on
     * qits-private. Every call presents the bootstrap's own bearer alone.
     * <p>
     * It is dialled from {@code seed-health} on, because qits-projects is a seed service: the
     * {@code qits} project has to exist before this run registers the first repository under it,
     * not after that service's own deployment fourteen phases later.
     * <p>
     * The Go service since qits-3398: {@code <env>-qits-projects-goservice}.
     */
    default String projectsUrl() {
        return "http://" + PlatformModel.wireAlias(PlatformModel.PROJECTS, envName()) + ":8080";
    }

    /**
     * <b>The STATED DOMAIN, as an authority</b>: {@code <domain>}, served over TLS on 443, so it
     * carries no port.
     * <p>
     * <b>The edge reads every name it serves right to left against this value</b>, and it has to be
     * stated because it cannot be derived — {@code example.co.uk} is two labels of domain. The edge
     * takes it from the {@code QITS_DOMAIN} the seed stack and the deployer state.
     */
    default String domainAuthority() {
        return requiredDomain();
    }

    /**
     * <b>This platform's own project door</b>, {@code qits.<domain>} — and under the hostname
     * grammar the edge now reads, every browser name this platform serves sits inside it.
     * <p>
     * The grammar is {@code <app> [ .<env> ] .<project> .<domain>}, read right to left, each label
     * inside the one to its right: the domain holds projects, a project holds its environments, an
     * environment holds its apps. <b>The project label is MANDATORY</b> — there is no unqualified
     * application tier and no top-level {@code <env>.<domain>} tier any more — so the platform is
     * not a special case in the names: it is simply the project called {@code qits}, and
     * {@link PlatformModel#PROJECT} is that slug.
     */
    default String projectAuthority() {
        return PlatformModel.PROJECT + "." + domainAuthority();
    }

    /**
     * <b>The INNERMOST DOOR of this platform's own project</b>: {@code qits.<domain>}. An
     * application of this platform is exactly one label in front of it — {@code ci.qits.<domain>}.
     * <p>
     * <b>Which door is innermost is decided by whether the project has environments and by nothing
     * else.</b> An env-supporting project's innermost door is its environment's
     * ({@code <env>.<project>.<domain>}), an env-less project's is its own — one rule, because the
     * grammar nests. The {@code qits} project has environments disabled
     * ({@link PlatformModel#PROJECT_HAS_ENVIRONMENTS}), so no env label is here, and
     * {@link PlatformModel#innermostDoor} is the one place that choice is made.
     * <p>
     * <b>No SERVICE is configured from this any more, and that is what makes a flip cheap.</b> The
     * allow-list and the ceremony's origins used to be derived here and rendered into the idp's and
     * the edge's configuration, so a flag that flipped under a running platform left two files
     * naming a depth the edge had stopped serving. Each service derives its own names from
     * {@code QITS_DOMAIN} now. What is left of this here is the CLOSING REPORT: {@link
     * #idpOrigin()} is where a person logs in, and it is one host.
     */
    default String envAuthority() {
        return PlatformModel.innermostDoor(envName(), projectAuthority());
    }

    /**
     * <b>The address a person's browser arrives at</b>, which is the edge's canonical session
     * origin: this platform's own PROJECT DOOR over TLS, {@code https://qits.<domain>}.
     * <p>
     * Derived rather than configured, because it is decided twice already: the port is the edge's
     * publish and the domain is the certificate's name. A third address told to a browser would be
     * a login page nobody can reach.
     * <p>
     * <b>It was the bare apex on a domain platform, and the apex is not a name any more.</b> Every
     * application address carries a project label now, so a canonical origin that carries none
     * leaves the edge nothing to compose: the apex answers an honest 404 rather than a redirect to
     * a name that 404s one hop later. Naming the project's door is what puts a front door back —
     * the edge reads THIS value by the same right-to-left grammar as a request's own Host, and a
     * name that names no project falls back to it.
     * <p>
     * <b>NOTHING IS SERVED ON A DOOR BUT A REDIRECT.</b> It answers {@code GET /} with a 302 to the
     * projects host and 404s every other path — the login is on the idp's own host, see
     * {@link #idpOrigin()}.
     */
    default String publicOrigin() {
        return "https://" + PlatformModel.PROJECT + "." + domainAuthority();
    }

    /**
     * <b>Where a person logs in</b>, and an application of the {@code qits} project like every
     * other, which means {@code idp.} of {@link #envAuthority()}: {@code idp.qits.<domain>}.
     * The login page is {@code <idpOrigin>/idp/login}.
     * <p>
     * It is the idp's canonical browser origin and the one origin a WebAuthn ceremony is accepted
     * from. A door serves no {@code /idp/...} path, so an address built on {@link #publicOrigin()}
     * would be a 404.
     * <p>
     * <b>It names ONE host and cannot hold two</b>, so it follows {@link #envAuthority()} — and
     * through it {@link PlatformModel#PROJECT_HAS_ENVIRONMENTS} — rather than spelling a shape.
     * <p>
     * <b>This does NOT move {@link #webauthnRpId()}, and moving it would be the expensive
     * mistake.</b> A passkey is bound to the rp id; a credential asserts on the rp id AND its
     * children, so {@code idp.qits.<domain>} is covered by {@code <domain>} exactly as
     * {@code idp.<domain>} was. Changing the rp id invalidates every passkey ever registered
     * against this platform.
     */
    default String idpOrigin() {
        return "https://idp." + envAuthority();
    }

    /**
     * <b>The WebAuthn relying party, which is a HOST and not a URL.</b> A passkey is bound to it and
     * asserts under no other name, so it follows the door's authority rather than standing beside
     * it.
     * <p>
     * <b>Moving the login to {@link #idpOrigin()} does not move this.</b> A credential asserts on
     * the rp id AND its children, so {@code idp.qits.<domain>} is covered by
     * {@code <domain>}. Registered passkeys keep working.
     * <p>
     * The one route without a secure context is a raw IP, where the browser offers no ceremony at
     * all and only a password logs in.
     */
    default String webauthnRpId() {
        return domainAuthority();
    }

    /*
     * TWO METHODS USED TO SIT HERE AND THEY WERE THE FAN-OUT ITSELF: webauthnOrigins(), the
     * ceremony's accepted origins, and browserSsoHosts(), the return-host allow-list. Both were
     * derived here and rendered into the idp's and the edge's configuration as spelled-out values,
     * which is the one thing this platform no longer does with the domain: it is stated once,
     * qits-deployments propagates it as QITS_DOMAIN, and each service works its own names out.
     * The allow-list was the value that drifted — the edge's copy and the idp's stopped agreeing
     * and a person could not sign in — so it is deleted rather than moved.
     *
     * The accessors around them survive because the CLOSING REPORT reads them: publicOrigin(),
     * idpOrigin(), envAuthority(), projectAuthority() and webauthnRpId() are what a person is told
     * at the end of a boot, and browserSsoCookieDomain() is named in the same report. Telling a
     * person where to go is not configuring a service.
     */

    /**
     * The parent a session cookie is shared with: the domain — {@code Domain=<domain>} covers
     * {@code <app>.qits.<domain>} and every other project's names with it.
     */
    default String browserSsoCookieDomain() {
        return domainAuthority();
    }
}

package eu.wohlben.qits.cli.bootstrap.platform;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** What one run learns as it goes and later phases need. */
public class RunState {

    /** The wrapper repository: the source checkouts, the compose file, the recorded state. */
    public Path wrapperDir;
    /** Its {@code .gitmodules}, read on demand — see {@link #wrapperModules()}. */
    private GitModules modules;
    private Path modulesFrom;
    /** Where sources are cloned to. */
    public Path srcDir;
    /** The generated seed compose file. */
    public Path composeFile;
    /** The ci-daemon binary this run built, if it built one. */
    public Path daemonBinary;
    /** The digest that is also the daemon's version coordinate. */
    public String daemonSha;
    /** The docker socket's group id, which ci and the deployer join. */
    public String dockerGid = "0";
    /**
     * The daemon's swarm as preflight left it — {@code active}, or {@code active (initialised by
     * this run)}. Recorded because "this bootstrap made the machine a swarm manager" is a change to
     * the host, and a run that made one has to say so.
     */
    public String swarm;
    /**
     * <b>The one credential this program holds of its own</b>, resolved by
     * {@code idp-bootstrap-client}: given, kept or generated. It is what the run authenticates to
     * qits-idp with to create every other seed client, and what every machine token of this run is
     * minted with.
     */
    public String bootstrapClientId;
    public String bootstrapSecret;
    /**
     * <b>What the {@code idp-clients} phase resolved for each seed service</b>, keyed by the
     * APPLICATION name ({@code qits-projects}, …) because that is what qits-deployments'
     * {@code pd_resource} registry is keyed by and what the generated files read.
     * <p>
     * Never logged and never written to {@code .qits-bootstrap.env}. These secrets belong to the
     * registry: the row is written the moment the idp issues one, and a rerun reads them back from
     * there rather than from anything this run remembered.
     */
    public final Map<String, String> serviceClientSecrets = new LinkedHashMap<>();
    /**
     * The register token THIS run minted, and null on every other run. The closing report prints a
     * value only when it is this one: a token is printed on the run that made it, and after that it
     * lives in {@code .qits-bootstrap.env} where the report points.
     */
    public String registerToken;
    /** An earlier run already minted one, so this run mints nothing. */
    public boolean registerTokenRecorded;
    /**
     * <b>Which certificate the edge is serving when this run ends</b>: {@code staging},
     * {@code production}, or null for the self-signed placeholder.
     * <p>
     * Set by the {@code edge-acme} phase, and null is the honest answer in two different
     * situations — issuance was off, or the order failed — which is why
     * the closing report reads the MODE beside it rather than this word alone.
     */
    public String certificate;
    /**
     * postgres' superuser password: given, kept or generated. It applies at initdb only, so the
     * recorded value is the only way into a cluster that already exists.
     */
    public String pgSuperuserPassword;
    /**
     * <b>Which postgres server each seed application's databases are on</b> (qits-3210): model
     * name to {@link PlatformModel#PUBLIC_POSTGRES} or {@link PlatformModel#PRIVATE_POSTGRES}, as
     * {@code seed-postgres} decided it. Empty until that phase has run, and an application missing
     * from it is on {@link PlatformModel#postgresServer}'s answer — the rule the phase starts from.
     */
    public final Map<String, String> pgServers = new LinkedHashMap<>();

    /** The server {@link #pgServers} says the application's databases are on, else the rule's. */
    public String pgServer(String app) {
        return pgServers.getOrDefault(app, PlatformModel.postgresServer(app));
    }
    /** The password of the deployer's own role, converged on every rerun. */
    public String pgDeploymentsPassword;
    /**
     * The deployer's OUTBOX role, beside its own store above. The deployer joined the event bus on
     * 2026-08-10, and the eventstream library keeps its outbox in a second database with its own
     * Flyway lineage — so the seed deployer needs two credentials, exactly as the seed ci does.
     * Not converged: from the first pipeline deployment the deployer's registry owns it.
     */
    public String pgDeploymentsEventstreamPassword;
    /**
     * The passwords of the CORE SEED SERVICES' databases: qits-ci's own store, its outbox, the
     * idp's, and the bus's.
     * <p>
     * These four exist because their containers boot from the seed compose file, before any
     * deployer exists to provision anything — so the CLI creates the roles and the seed carries
     * the credentials. From the first pipeline deployment onwards the deployer's registry owns
     * them, which is why the CLI creates those roles and never alters them again.
     */
    public String pgCiPassword;
    public String pgCiEventstreamPassword;
    public String pgPlatformIdpPassword;
    /**
     * The idp's OUTBOX role, beside its own store above — it joined the event bus for qits-1977
     * (`resources: postgresql:db:qits_platform_idp, postgresql:eventstream:qits_idp_eventstream,
     * idp:client`), the same pair ci, the deployer, the git host, the orchestrator and qits-system
     * already carry.
     */
    public String pgPlatformIdpEventstreamPassword;
    public String pgEventsPassword;
    /**
     * The byte plane's three stores, on the same terms as the four above. Every one of them keeps a
     * whole store — catalog rows and blob bytes both — in one database; qits-githost takes a second
     * for the eventstream outbox, because two Flyway lineages cannot share one, which is the same
     * pair qits-ci and the deployer carry.
     * <p>
     * The registry's pair is the Go service's since qits-3560 ({@code qits_artifacts_goservice} and
     * its eventstream): its bytes are files on a volume, its database holds metadata. The recorded
     * key {@code PG_ARTIFACTS_PASSWORD} kept its name.
     */
    public String pgArtifactsPassword;
    public String pgArtifactsEventstreamPassword;
    public String pgPlatformMirrorPassword;
    public String pgGithostPassword;
    public String pgGithostEventstreamPassword;
    /**
     * The container orchestrator's pair, on the same terms as everything above. qits-containers keeps
     * the registry of rows that says which containers may exist in one database and the eventstream
     * outbox in a second, because two Flyway lineages cannot share one — the same pair qits-ci, the
     * deployer and the git host carry.
     */
    public String pgContainersPassword;
    public String pgContainersEventstreamPassword;
    public String pgCertificatesPassword;
    public String pgCertificatesEventstreamPassword;
    /** qits-system's pair, in the seed since qits-1547: the targets store and its outbox. */
    public String pgSystemPassword;
    public String pgSystemEventstreamPassword;
    /**
     * qits-workspaces' pair, in the seed since qits-889: a domain store and the eventstream
     * outbox, two Flyway lineages. Since qits-3354 the Go service's
     * ({@code qits_workspaces_goservice} and its eventstream); the recorded keys kept their names.
     */
    public String pgWorkspacesPassword;
    public String pgWorkspacesEventstreamPassword;
    /**
     * <b>qits-projects' THREE, and three is what its own deployments.yml declares</b>: its domain
     * store, the epics store beside it, and the eventstream outbox. Three Flyway lineages, so three
     * databases — the same rule that gives ci, the git host and the orchestrator two each.
     * <p>
     * They are here since the service joined the seed on 2026-08-21: its container boots from the
     * seed stack, before any deployer exists to provision anything, and it dies at Flyway's first
     * connect without all three.
     */
    public String pgProjectsPassword;
    public String pgEpicsPassword;
    public String pgProjectsEventstreamPassword;
    /** The environment row the deployer reconciled. */
    public String environmentId;
    /**
     * <b>The storage id the git host keys each platform repository by</b>, by repository name — a
     * minted UUID, see {@link PlatformModel#seedStorageId}. Filled at {@code recorded-state} from
     * what {@code .qits-bootstrap.env} already holds and then by the mint itself, so a rerun
     * addresses the bares it created rather than minting a second set.
     */
    public final Map<String, String> repositoryIds = new LinkedHashMap<>();
    /**
     * The {@code qits} project's id in qits-projects, read once that service answers. It is the
     * first segment of every public clone url — {@code /git/<projectId>/<repoName>} — and it is a
     * minted uuid, not the slug.
     */
    public String projectId;
    /**
     * The same project's SLUG, read from the same listing entry as {@link #projectId}. It is what
     * {@code git-repos} resolves a repository name under at the git host
     * ({@code /githost/api/projects/<slug>/repositories/<name>}), the spelling that route takes.
     * Null on a run that never read the listing; the reader then falls back to
     * {@link PlatformModel#PROJECT}, which is what the slug is on every platform this run seeds.
     */
    public String projectSlug;
    /**
     * <b>Whether a name-addressed url resolves yet</b>, which is the one fact that decides how this
     * run addresses the git host. It turns true when {@code git-repos} has put every
     * (storage id, name) pair under the qits project at the git host's registry — which that phase
     * does before it pushes anything. Only the lifecycle PUTs above it are id-addressed.
     */
    public boolean repositoriesRegistered;
    /**
     * Where the progress page moved to when {@code edge-tls-handoff} gave 443 to the seed edge —
     * {@code http://<domain>} — or null when this run moved nothing. The closing report says so.
     */
    public String progressMovedTo;
    /** The bootstrap-only ingress's state file and expiry; never persisted in state. */
    public Path bootstrapIngressEnvFile;
    public long bootstrapIngressExpiresAt;
    /** The closing report, printed after the display is handed back. */
    /**
     * This host's target, when {@code target-localhost} declared or found one that is this
     * installation's — and null when it stood aside, which is what tells {@code host-join} there is
     * no node to join as and {@code target-connected} there is nothing of ours to wait for.
     */
    public String targetId;
    /** That target's runner container, for the log a failed wait quotes and the closing report. */
    public String targetContainer;
    public final List<String> summary = new ArrayList<>();

    public Path repoDir(String name) {
        return srcDir.resolve(PlatformModel.repo(name));
    }

    /**
     * <b>What the wrapper says about itself, re-read while it is still changing.</b> The file is
     * the authority on every repository's directory, and on a COLD start it does not exist until
     * the {@code wrapper} phase has cloned one — so this is read again whenever the last read found
     * nothing, and cached once it has an answer. Reading a small file twice costs nothing; caching
     * "no wrapper yet" over a wrapper that has since arrived would cost the boot its sources.
     */
    public GitModules wrapperModules() {
        if (modules == null || modules.isEmpty() || !wrapperDir.equals(modulesFrom)) {
            modules = GitModules.of(wrapperDir);
            modulesFrom = wrapperDir;
        }
        return modules;
    }

    /**
     * Where the wrapper puts one repository, relative to its root: what {@code .gitmodules}
     * declares, else the archetype layout the name implies.
     */
    public String wrapperPath(String name) {
        return wrapperModules().path(PlatformModel.repo(name))
                .orElseGet(() -> PlatformModel.repoPath(name));
    }

    /** The same, as a directory on this machine. */
    public Path wrapperCheckout(String name) {
        return wrapperDir.resolve(wrapperPath(name));
    }

    /** Whether the wrapper declares this repository as a submodule of its own. */
    public boolean wrapperDeclares(String name) {
        return wrapperModules().declares(PlatformModel.repo(name));
    }

    /**
     * <b>Which repositories the platform has, before anything is derived from them</b> — model
     * names, sorted by repository name the way the derivation's nodes are. The wrapper's own
     * {@code .gitmodules} is the authority, less {@link PlatformModel#READ_ONLY_REPOS} and
     * {@link PlatformModel#ARCHIVED_PREFIX archived} repositories: those are never hosted. It is
     * what {@code sources} clones and {@code recorded-state} reads storage ids for, both before the
     * checkouts exist; everything after them reads the same set from the derivation
     * ({@link Estate#repos}). Empty until the wrapper is there.
     */
    public List<String> platformRepos() {
        return wrapperModules().repositories().stream()
                .filter(repository -> !PlatformModel.isExcludedFromBuild(repository))
                .sorted()
                .map(PlatformModel::nameOf)
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    /** {@link #platformRepos} then the read-only ones: every repository {@code sources} clones. */
    public List<String> sourceRepos() {
        List<String> all = new java.util.ArrayList<>(platformRepos());
        all.addAll(PlatformModel.READ_ONLY_REPOS);
        return List.copyOf(all);
    }

    /**
     * <b>Whether this wrapper's submodules are checked out at all</b>, which is the line between
     * the two things a missing directory can mean. A wrapper cloned without them — the cold start,
     * and every rerun on that machine — has an empty directory at every gitlink and hides no local
     * work, so the org URL is the right answer for all of them. A wrapper whose siblings ARE
     * checked out is a half-initialised one, and a repository missing from it would otherwise
     * deploy the org's last push in silence.
     */
    public boolean wrapperInitialised(Predicate<Path> isCheckout) {
        return platformRepos().stream()
                .anyMatch(name -> isCheckout.test(wrapperCheckout(name)));
    }
}

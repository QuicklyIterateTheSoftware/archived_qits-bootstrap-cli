package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.bootstrap.graph.Coordinate;
import eu.wohlben.qits.bootstrap.graph.Ecosystem;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PlatformModelTest {

    /** What the platform is made of, as the estate fixture declares it (qits-3). */
    private static final Estate ESTATE = EstateFixture.estate();

    @Test
    void everyRepositoryKnowsWhereItLivesInTheWrapper() {
        // The FALLBACK layout, for a wrapper that declares nothing — a machine that has not cloned
        // one yet. What a wrapper on disk says beats every line below it; see RunStateTest.
        // The directory is the ROLE's and the last segment is the repository's CURRENT name, so
        // every line below moved with the phase-2 renames. A wrong path here used to fall back to
        // GitHub in silence; the sources phase fails on it now.
        assertThat(PlatformModel.repoPath("deployments"))
                .isEqualTo("services/qits-deployments-service");
        assertThat(PlatformModel.repoPath("idp"))
                .isEqualTo("services/qits-idp-service");
        // The byte plane's own, each in the directory its ROLE puts it in: one library and two
        // services, whatever plane the services are on.
        assertThat(PlatformModel.repoPath("registries"))
                .isEqualTo("libs/qits-registries-javalib");
        assertThat(PlatformModel.repoPath("mirror"))
                .isEqualTo("services/qits-mirror-service");
        assertThat(PlatformModel.repoPath(PlatformModel.GITHOST)).isEqualTo("services/qits-githost-goservice");
        assertThat(PlatformModel.repoPath("docs")).isEqualTo("services/qits-docs-service");
        // The container orchestrator: a service, so services/ and docker/Dockerfile, and its wire
        // alias carries the tier — one orchestrator per tier, holding that host's socket.
        assertThat(PlatformModel.repoPath("containers"))
                .isEqualTo("services/qits-containers-service");
        assertThat(PlatformModel.dockerfilePath("containers")).isEqualTo("docker/Dockerfile");
        assertThat(PlatformModel.wireAlias("containers", "prod")).isEqualTo("prod-qits-containers");
        assertThat(PlatformModel.pdNamePrefix("containers", "prod"))
                .isEqualTo("qits-pd-prod-qits-containers-");
        // The two daemons that joined the replay set on 2026-08-10. The default arm would clone
        // services/ from GitHub and the sources phase would fail on a directory nobody has.
        assertThat(PlatformModel.repoPath("workspace-daemon"))
                .isEqualTo("daemons/qits-workspace-daemon");
        assertThat(PlatformModel.repoPath("projects-daemon"))
                .isEqualTo("daemons/qits-projects-daemon");
        // The renamed repositories: the DIRECTORY is the repository's name, which is no longer the
        // application name the model is keyed by.
        assertThat(PlatformModel.repoPath("oci")).isEqualTo("images/qits-build-images-oci");
        assertThat(PlatformModel.repoPath("oci-workspace")).isEqualTo("images/qits-workspace-oci");
        // The editor is an image build like the rest, and its model name is the one that does NOT
        // end in -oci — the default arm would put it under services/ and clone the org's copy.
        assertThat(PlatformModel.repoPath("oci-workspace-editor"))
                .isEqualTo("images/qits-workspace-editor-oci");
        // An image repository, not a service: the default arm would clone services/ from GitHub.
        assertThat(PlatformModel.repoPath("oci-postgresql")).isEqualTo("images/qits-database-oci");
        assertThat(PlatformModel.repoPath("eventstream"))
                .isEqualTo("libs/qits-eventstream-javalib");
        assertThat(PlatformModel.repoPath("containers-driver"))
                .isEqualTo("libs/qits-containers-javalib");
        // There is ONE frontend spelling now. It was two while a client took its service's plane
        // as well as its component — spa-<x> and platform-spa-<x> — and the plane is gone from the
        // model keys, so the second arm went with it. A name that starts with neither lands under
        // services/, which is the default arm and is what an unknown name has always got.
        assertThat(PlatformModel.repoPath("spa-idp"))
                .isEqualTo("frontends/qits-idp-frontend");
        // Framework glue is a lib; the wrapper has no integrations/ directory.
        assertThat(PlatformModel.repoPath("integrations-angular"))
                .isEqualTo("libs/qits-integrations-angular-jslib");
        assertThat(PlatformModel.repoPath("integrations-quarkus"))
                .isEqualTo("libs/qits-integrations-quarkus-javalib");
    }

    /**
     * <b>The repository and the application are two names now, and this is the whole of the
     * difference.</b> A phase-2 rename moves the repository — the git-host name, the clone url, the
     * wrapper entry, the checkout directory — and moves nothing the platform answers to. Getting
     * this backwards points the boot's own database at a host nothing serves.
     */
    @Test
    void aRenamedRepositoryKeepsItsApplicationName() {
        assertThat(PlatformModel.repo("oci-postgresql")).isEqualTo("qits-database-oci");
        assertThat(PlatformModel.application("oci-postgresql")).isEqualTo("qits-oci-postgresql");
        // The alias every consumer's JDBC url spells, and the container this program starts.
        assertThat(PlatformModel.wireAlias("oci-postgresql", "dev"))
                .isEqualTo("dev-qits-oci-postgresql");
        assertThat(PlatformModel.pdNamePrefix("oci-postgresql", "dev"))
                .isEqualTo("qits-pd-dev-qits-oci-postgresql-");

        assertThat(PlatformModel.repo("oci")).isEqualTo("qits-build-images-oci");
        assertThat(PlatformModel.repo("oci-workspace")).isEqualTo("qits-workspace-oci");
        assertThat(PlatformModel.repo("eventstream")).isEqualTo("qits-eventstream-javalib");
        assertThat(PlatformModel.repo("registries")).isEqualTo("qits-registries-javalib");
        assertThat(PlatformModel.repo("userflows")).isEqualTo("qits-userflows-javalib");
        assertThat(PlatformModel.repo("spa-ui-components")).isEqualTo("qits-ui-components-jslib");
        assertThat(PlatformModel.repo("integrations-angular"))
                .isEqualTo("qits-integrations-angular-jslib");
        assertThat(PlatformModel.repo("integrations-quarkus"))
                .isEqualTo("qits-integrations-quarkus-javalib");

        // A SERVICE, and the pair that matters most: the repository says the role, the application
        // says what every peer dials, and nothing the platform answers to moved.
        assertThat(PlatformModel.repo("containers")).isEqualTo("qits-containers-service");
        assertThat(PlatformModel.application("containers")).isEqualTo("qits-containers");
        assertThat(PlatformModel.wireAlias("containers", "dev")).isEqualTo("dev-qits-containers");
        assertThat(PlatformModel.pdNamePrefix("containers", "dev"))
                .isEqualTo("qits-pd-dev-qits-containers-");

        // A PLATFORM service, where the plane changes sides: the repository carries it as a
        // modifier before the role, the application keeps the prefix it has always answered to.
        assertThat(PlatformModel.repo("idp")).isEqualTo("qits-idp-service");
        assertThat(PlatformModel.application("idp")).isEqualTo("qits-idp");
        assertThat(PlatformModel.wireAlias("idp", "dev")).isEqualTo("dev-qits-idp");

        // The deployer and the bus say no plane at all on the application side and never will —
        // The application name is the authority, and the repository name now agrees with it.
        assertThat(PlatformModel.repo(PlatformModel.EVENTS)).isEqualTo("qits-events-goservice");
        assertThat(PlatformModel.application(PlatformModel.EVENTS)).isEqualTo("qits-events-goservice");
        assertThat(PlatformModel.wireAlias(PlatformModel.EVENTS, "dev"))
                .isEqualTo("dev-qits-events-goservice");
        assertThat(PlatformModel.repo("deployments"))
                .isEqualTo("qits-deployments-service");
        assertThat(PlatformModel.application("deployments")).isEqualTo("qits-deployments");
        assertThat(PlatformModel.wireAlias("deployments", "dev")).isEqualTo("dev-qits-deployments");
    }

    /**
     * <b>THE ADDRESS AND THE IDENTITY CAME BACK TOGETHER, and this is where that is stated.</b>
     *
     * <p>They parted company for one epic. {@code dialAlias} was what a peer dialled and carried the
     * environment for every application; {@code wireAlias} was the seed stack's service key and the
     * idp client id, and it stayed bare on the platform plane — because qits-deployments gave a
     * platform service the {@code <env>-<app>} alias BESIDE its bare name, so a reader could be
     * moved while both spellings resolved. Qualifying the client id in that same window would not
     * have renamed a client: it would have minted a second one beside the live registry row and
     * left every deployed peer holding a credential for the first, which fails as a 401 with
     * nothing in it that names the cause.
     *
     * <p>The plane is deleted, so the bare spelling resolves nowhere and there is one rule again.
     * {@code dialAlias} is gone and {@link PlatformModel#wireAlias} answers both questions.
     */
    @Test
    void everyApplicationIsReachedAndIdentifiedByTheSameQualifiedName() {
        assertThat(PlatformModel.wireAlias("ci", "dev")).isEqualTo("dev-qits-ci");
        // The idp, which was the last application anybody would have qualified by hand: it was the
        // bare qits-platform-idp for as long as the plane existed.
        assertThat(PlatformModel.wireAlias("idp", "dev")).isEqualTo("dev-qits-idp");

        // Swept rather than listed, over every deployable there is — which is the point: there is
        // no second list to fall out of step with, because there is no second kind of service.
        for (String app : ESTATE.deploys()) {
            assertThat(PlatformModel.wireAlias(app, "preprod"))
                    .as("the address and identity of %s", app)
                    .isEqualTo("preprod-" + PlatformModel.application(app));
        }

        // AND THE APPLICATIONS REALLY ARE RENAMED, which is the half the qualifier hides. The six
        // that carried the plane as a PREFIX answer to the bare component now: qits-platform-idp is
        // qits-idp, so its address is dev-qits-idp and not dev-qits-platform-idp.
        for (String app : List.of("idp", "edge", "mirror", "maintenance", "orchestrator", "system")) {
            assertThat(PlatformModel.application(app))
                    .as("the application name of %s", app)
                    .isEqualTo("qits-" + app)
                    .doesNotContain("platform");
        }
    }

    /**
     * <b>A seed service answers to its own key and nothing else.</b>
     *
     * <p>It declared a second name once, and only a platform service did: the seed stands before
     * any deployer exists, so the dual alias qits-deployments grants was not there yet and the
     * stack file had to state it. One name now, so the short form is the whole block — and a stack
     * file cannot add an alias to the short form, which is what makes the choice of form the choice
     * of whether a second name answers at all.
     *
     * <p><b>What the short form varies by now is the NETWORKS</b> (qits-2811): a private
     * application's twin joins qits-private beside qits-net, a public one stays on qits-net.
     */
    @Test
    void aSeedServiceDeclaresNoNameBesideItsOwnKey() {
        assertThat(PlatformModel.seedNetworks("containers", "dev", "    "))
                .isEqualTo("networks: [qits-net, qits-private]");
        // The two that used to take the long form, asserted by name rather than by the rule, so
        // that reintroducing an alias for either fails here.
        assertThat(PlatformModel.seedNetworks("idp", "dev", "    "))
                .isEqualTo("networks: [qits-net, qits-private]");
        assertThat(PlatformModel.seedNetworks(PlatformModel.EVENTS, "dev", "    "))
                .isEqualTo("networks: [qits-net, qits-private]");
    }

    /**
     * <b>Private seed twins are on both networks, the edge and the database on qits-net alone</b>
     * (qits-2811). The deployer puts a private successor on qits-private only, so a twin on both is
     * what lets the seed's halves reach each other through the seed deploys — the seed deployer
     * included, which is never seed-deployed.
     */
    @Test
    void privateSeedTwinsJoinQitsPrivateAndThePublicOnesDoNot() {
        for (String name : PlatformModel.CORE) {
            if (PlatformModel.CERTIFICATES.equals(name)) {
                assertThat(PlatformModel.seedNetworks(name, "dev", "    ")).as(name)
                        .contains("qits-net:")
                        .contains(PlatformModel.PRIVATE_NETWORK + ":")
                        .contains("- dev-qits-certificates");
                continue;
            }
            String expected = name.equals("edge") || name.equals("oci-postgresql")
                    ? "networks: [qits-net]" : "networks: [qits-net, qits-private]";
            assertThat(PlatformModel.seedNetworks(name, "dev", "    ")).as(name).isEqualTo(expected);
        }
        assertThat(PlatformModel.seedNetworks("deployments", "dev", "    "))
                .contains(PlatformModel.PRIVATE_NETWORK);
        assertThat(PlatformModel.PRIVATE_NETWORK).isEqualTo("qits-private");
    }

    /**
     * <b>The exposure table covers every seed application but the two public ones</b>, so a new
     * seed application is a failing test here rather than a silent public default — the table is
     * restated from each repository's deployments.yml (see {@link PlatformModel#PRIVATE_EXPOSURE}).
     */
    @Test
    void everySeedApplicationButTheEdgeAndTheDatabaseIsPrivate() {
        java.util.Set<String> expected = new java.util.TreeSet<>(PlatformModel.CORE);
        expected.removeAll(List.of("edge", "oci-postgresql"));

        assertThat(new java.util.TreeSet<>(PlatformModel.PRIVATE_EXPOSURE)).isEqualTo(expected);
        assertThat(PlatformModel.privateExposure("edge")).isFalse();
        assertThat(PlatformModel.privateExposure("oci-postgresql")).isFalse();
        assertThat(PlatformModel.privateExposure("deployments")).isTrue();
    }

    /**
     * <b>The postgres server an application's new databases belong on is the deployer's rule</b>
     * (qits-3210, DatabaseServer.forExposure): private applications on qits-oci-postgresql-private,
     * the rest on qits-oci-postgresql — and each seed service's PG_HOST token says which.
     */
    @Test
    void aPrivateApplicationsDatabasesBelongOnThePrivateServer() {
        assertThat(PlatformModel.postgresServer("idp")).isEqualTo("oci-postgresql-private");
        assertThat(PlatformModel.postgresServer("deployments")).isEqualTo("oci-postgresql-private");
        assertThat(PlatformModel.postgresServer("edge")).isEqualTo("oci-postgresql");
        assertThat(PlatformModel.wireAlias(PlatformModel.PRIVATE_POSTGRES, "dev"))
                .isEqualTo("dev-qits-oci-postgresql-private");

        Map<String, String> tokens = PlatformModel.modelTokens("dev", ESTATE);
        assertThat(tokens).containsEntry("PG_HOST_IDP", "dev-qits-oci-postgresql-private")
                .containsEntry("PG_HOST_GITHOST_GOSERVICE", "dev-qits-oci-postgresql-private")
                .containsEntry("PG_HOST_STT", "dev-qits-oci-postgresql");
    }

    /**
     * <b>The seed stack is CORE plus the private postgres</b>, which has no repository of its own
     * and so no CORE entry (qits-3210).
     */
    @Test
    void theSeedStackIsCorePlusThePrivatePostgres() {
        assertThat(PlatformModel.SEED_STACK).containsAll(PlatformModel.CORE)
                .contains(PlatformModel.PRIVATE_POSTGRES)
                .hasSize(PlatformModel.CORE.size() + 1);
        assertThat(PlatformModel.CORE).doesNotContain(PlatformModel.PRIVATE_POSTGRES);
    }

    /** A deployed private postgres container is not the public server's, prefix or not. */
    @Test
    void aPrivatePostgresContainerIsNotThePublicServers() {
        String privateContainer = "qits-pd-dev-qits-oci-postgresql-private-a1b2c3d4";
        assertThat(PlatformModel.pdContainerOf("oci-postgresql", "dev", privateContainer)).isFalse();
        assertThat(PlatformModel.pdContainerOf("oci-postgresql-private", "dev", privateContainer))
                .isTrue();
        assertThat(PlatformModel.pdContainerOf("oci-postgresql", "dev",
                "qits-pd-dev-qits-oci-postgresql-a1b2c3d4")).isTrue();
        assertThat(PlatformModel.pdContainerOf("ci", "dev", "qits-pd-dev-qits-ci-a1b2c3d4"))
                .isTrue();
    }

    /**
     * <b>The latch moves a label only for a public application</b> — and every label the run
     * latches is private today, so it moves none of them. A label the model cannot place stays on
     * its alias too.
     */
    @Test
    void onlyAPublicApplicationsLabelMayMoveOntoTheEdge() {
        for (String label : List.of("ci", "idp", "projects", "registry", "system", "deployments",
                "mirror", "githost", "events", "workspaces", "containers", "certificates")) {
            assertThat(PlatformModel.publicLabel(label)).as(label).isFalse();
        }
        // The registry is the Go service since qits-3560.
        assertThat(PlatformModel.nameOfLabel("registry")).isEqualTo(PlatformModel.ARTIFACTS);
        // The edge was the one public label, and it is retired (qits-3273).
        assertThat(PlatformModel.publicLabel("edge")).isFalse();
        assertThat(PlatformModel.publicLabel("no-such-label")).isFalse();
    }

    /**
     * <b>THE WHOLE TABLE, spelled the way the wrapper's {@code .gitmodules} declares it.</b> This is
     * the assertion that fails on the day a rename lands in the wrapper and not here — or here and
     * not there — and a name this model gets wrong is a repository the boot creates, pushes to and
     * waits an hour for a build of.
     */
    @Test
    void everyRepositoryIsSpelledTheWayTheWrapperDeclaresIt() {
        Map<String, String> expected = new LinkedHashMap<>();
        // The environment tier's services.
        expected.put("certificates-goservice", "qits-certificates-goservice");
        expected.put("containers", "qits-containers-service");
        expected.put("docs", "qits-docs-service");
        // Seed-deployed since qits-2830: the node tunnel's door.
        expected.put("network-access", "qits-network-access-service");
        // The direct-access chain's three (qits-3256, qits-3259, qits-3262): their application
        // drops the role, qits-dns, qits-gateway and qits-public.
        expected.put("dns", "qits-dns-service");
        expected.put("gateway", "qits-gateway-service");
        expected.put("public", "qits-public-service");
        // The Go service since qits-3155; the Java one is read no more (qits-3299).
        expected.put("githost-goservice", "qits-githost-goservice");
        expected.put("observability", "qits-observability-service");
        // The Go service since qits-3398; the Java one is retired and no part of the model.
        expected.put("projects-goservice", "qits-projects-goservice");
        expected.put("stt", "qits-stt-service");
        // The Go service since qits-3354; the Java one is no part of the model.
        expected.put("workspaces-goservice", "qits-workspaces-goservice");
        // The platform tier's, plane as a modifier before the role.
        expected.put("deployments", "qits-deployments-service");
        // The Go service since qits-3707; the Java one is retired and no part of the model.
        expected.put("events-goservice", "qits-events-goservice");
        expected.put("idp", "qits-idp-service");
        // The Go service since qits-4039; the Java one is retired and no part of the model.
        expected.put("maintenance-goservice", "qits-maintenance-goservice");
        expected.put("mirror", "qits-mirror-service");
        // The Go service since qits-4212; the Java one is retired and no part of the model.
        expected.put("orchestrator-goservice", "qits-orchestrator-goservice");
        expected.put("system", "qits-system-service");
        // The frontends. Both model spellings collapse into one grammar: a client takes its
        // service's component and plane.
        expected.put("spa-idp", "qits-idp-frontend");
        // The libraries and the image builds, renamed on 2026-08-30.
        expected.put("eventstream", "qits-eventstream-javalib");
        expected.put("containers-driver", "qits-containers-javalib");
        expected.put("integrations-angular", "qits-integrations-angular-jslib");
        expected.put("integrations-quarkus", "qits-integrations-quarkus-javalib");
        expected.put("registries", "qits-registries-javalib");
        expected.put("spa-ui-components", "qits-ui-components-jslib");
        expected.put("userflows", "qits-userflows-javalib");
        // The Go libraries the Go githost builds against (qits-3155).
        expected.put("integrations-golib", "qits-integrations-golib");
        expected.put("eventstream-golib", "qits-eventstream-golib");
        // And the one the Go workspaces service builds against (qits-3354).
        expected.put("system-golib", "qits-system-golib");
        expected.put("oci", "qits-build-images-oci");
        expected.put("oci-postgresql", "qits-database-oci");
        expected.put("oci-workspace", "qits-workspace-oci");
        expected.put("oci-workspace-editor", "qits-workspace-editor-oci");
        // The daemons keep the name they have, already in the grammar.
        expected.put("projects-daemon", "qits-projects-daemon");
        expected.put("workspace-daemon", "qits-workspace-daemon");
        // The target's runner, the same shape (qits-1535).
        expected.put("system-runner-daemon", "qits-system-runner-daemon");
        // The runner library its consumers pin, seeded since qits-1547.
        expected.put("runner", "qits-runner-javalib");
        // The agent harness, born on 2026-09-08 under a name outside the grammar. The wrapper
        // declares it so, and the boot follows the wrapper.
        expected.put("coding-agents", "qits-coding-agents");
        // The boot-order library (qits-3): the default qits-<name> is already its repository.
        expected.put("bootstrap-javalib", "qits-bootstrap-javalib");
        // Deployed by the train; toggles and agents named by their application (qits-3320),
        // egress-goservice (qits-3709) and the daemon by the plain derivation.
        expected.put("egress-goservice", "qits-egress-goservice");
        expected.put("toggles", "qits-toggles-service");
        expected.put("agents", "qits-agents-service");
        expected.put("agents-daemon", "qits-agents-daemon");
        // The MCP service's repository, hosted and deployed since qits-3494.
        expected.put("platform-access-monorepo", "qits-platform-access-monorepo");
        // The Go release flow, named by its application too (qits-3493).
        expected.put("release", "qits-release-service");
        // The Go registry (qits-3560), by the plain derivation.
        expected.put("artifacts-goservice", "qits-artifacts-goservice");

        // Every repository of the platform, and nothing that is not one.
        assertThat(ESTATE.repos())
                .containsExactlyInAnyOrderElementsOf(expected.keySet());
        expected.forEach((name, repo) ->
                assertThat(PlatformModel.repo(name)).as(name).isEqualTo(repo));
    }

    /**
     * The one repository whose name says no role. qits-coding-agents was created on 2026-09-08
     * after the renames, and {@code qits-agents-javalib} would be its grammar name. Renaming it is
     * an estate decision, not this program's: the boot clones what the wrapper declares.
     */
    private static final String OUT_OF_GRAMMAR = "coding-agents";

    /**
     * <b>The renames are complete, so every repository says its role in its own name.</b> There is
     * no exception left: the home page was the last one, and it is out of the model entirely since
     * 2026-08-30, and it is the assertion a half-taught rename fails: a repository left at its old
     * spelling ends in none of these.
     */
    @Test
    void noRepositoryIsLeftAtAStaleName() {
        assertThat(ESTATE.repos())
                .filteredOn(name -> !name.equals(OUT_OF_GRAMMAR))
                .allSatisfy(name -> assertThat(PlatformModel.repo(name)).as(name)
                        .matches(".*-(service|goservice|frontend|daemon|oci|cli|javalib|jslib|golib|monorepo)$"));
        // And the spellings the renames replaced are gone: a name that resolves to no repository on
        // the git host creates one, pushes to it, and waits an hour for a build nobody asked for.
        assertThat(ESTATE.repos().stream().map(PlatformModel::repo))
                .doesNotContain("qits-oci", "qits-oci-postgresql", "qits-oci-workspace",
                        "qits-eventstream", "qits-blobstore", "qits-registries", "qits-userflows",
                        "qits-spa-ui-components", "qits-integrations-angular",
                        "qits-integrations-quarkus", "qits-ci", "qits-artifacts", "qits-githost",
                        "qits-docs", "qits-projects", "qits-workspaces", "qits-configuration",
                        "qits-containers", "qits-observability", "qits-stt", "qits-events",
                        "qits-deployments", "qits-idp", "qits-edge",
                        "qits-mirror", "qits-orchestrator",
                        "qits-maintenance", "qits-system",
                        "qits-platform-events", "qits-platform-deployments",
                        "qits-spa-ci", "qits-spa-artifacts", "qits-spa-githost", "qits-spa-docs",
                        "qits-spa-projects", "qits-spa-workspaces", "qits-spa-configuration",
                        "qits-spa-observability", "qits-spa-events", "qits-spa-deployments",
                        "qits-platform-spa-idp", "qits-platform-spa-mirror",
                        "qits-platform-spa-orchestrator", "qits-platform-spa-maintenance",
                        "qits-platform-spa-system", "qits-platform-spa-events",
                        "qits-platform-spa-deployments");
    }

    @Test
    void nothingCarriesADeployRefOfItsOwn() {
        // There is no deploy ref at all any more, and that is the assertion: a release deploys and
        // every application enters at the one designated environment. Nothing may reintroduce a
        // per-plane ref without this file saying so — and there is no plane left to hang one on.
        assertThat(ESTATE.repos()).doesNotContain("platform-branch");
    }

    @Test
    void theDeployerNamesPlatformAndEnvironmentContainersDifferently() {
        // qits-pd- is the namespace's abbreviation and stays that way: docker's name charset has
        // no dot, and this is what a person greps for on the host. The config keys and the labels
        // spell qits.platform.deployments in full; nothing resolves through the container name.
        //
        // The platform shape DROPS the tier segment rather than filling it — the repository name
        // carries the plane, so qits-pd-platform-qits-idp- would say it twice.
        assertThat(PlatformModel.pdNamePrefix("idp", "prod"))
                .isEqualTo("qits-pd-prod-qits-idp-");
        assertThat(PlatformModel.pdNamePrefix("edge", "prod"))
                .isEqualTo("qits-pd-prod-qits-edge-");
        assertThat(PlatformModel.pdNamePrefix("workspaces", "prod"))
                .isEqualTo("qits-pd-prod-qits-workspaces-");
        // The deployer took the platform shape on 2026-08-17, and its own container name is what
        // this run's deploy wait matches on — DeployLogStream follows the same prefix.
        assertThat(PlatformModel.pdNamePrefix("deployments", "prod"))
                .isEqualTo("qits-pd-prod-qits-deployments-");
        assertThat(PlatformModel.pdNamePrefix("events", "prod"))
                .isEqualTo("qits-pd-prod-qits-events-");
    }

    @Test
    void aWireAliasCarriesTheTierOnlyWhenThereIsOneToCarry() {
        // The address peers dial, and the name a cutover finds its predecessor by. The seed
        // containers are named after it, so a wrong answer here is a seed nothing can reach.
        assertThat(PlatformModel.wireAlias("ci", "prod")).isEqualTo("prod-qits-ci");
        assertThat(PlatformModel.wireAlias("workspaces", "prod")).isEqualTo("prod-qits-workspaces");
        // The deployer and the bus dropped the tier on 2026-08-17, and neither carries the plane
        // in its name yet: the repository rename comes after the local proof.
        assertThat(PlatformModel.wireAlias("deployments", "prod")).isEqualTo("prod-qits-deployments");
        assertThat(PlatformModel.wireAlias("events", "prod")).isEqualTo("prod-qits-events");
        assertThat(PlatformModel.wireAlias("events", "preprod")).isEqualTo("preprod-qits-events");
        assertThat(PlatformModel.wireAlias("edge", "prod"))
                .isEqualTo("prod-qits-edge");
        // The byte plane, split across both shapes: the store and the git host went back to being
        // environment services, the caches stayed platform-scoped because one cache serves every
        // tier on the machine.
        assertThat(PlatformModel.wireAlias("artifacts", "prod")).isEqualTo("prod-qits-artifacts");
        assertThat(PlatformModel.wireAlias(PlatformModel.GITHOST, "prod")).isEqualTo("prod-qits-githost-goservice");
        assertThat(PlatformModel.wireAlias("docs", "prod")).isEqualTo("prod-qits-docs");
        assertThat(PlatformModel.wireAlias("mirror", "prod"))
                .isEqualTo("prod-qits-mirror");
        // It follows the environment name, which is the whole reason it is derived and not spelled.
        assertThat(PlatformModel.wireAlias("ci", "preprod")).isEqualTo("preprod-qits-ci");
    }

    /**
     * <b>THERE IS NO SECOND KIND OF SERVICE, and this is what used to say there were two.</b>
     *
     * <p>Nine applications were once "what cannot be per-tier" — one deployer holding a
     * cross-environment hierarchy, one bus, one reclaimer of a machine's disk, one inventory of a
     * catalog, one node's panels, one configuration store. Each argument was true about the THING
     * and was then used to give it a different kind of ADDRESS, which is the step that did not
     * follow. A single instance needs no second naming rule; it just needs to be deployed once.
     *
     * <p>So the list is gone and the arguments survive it: every one of those nine is still one
     * instance. What changed is that they are one instance of an ordinary service in the one
     * environment, reached at {@code <env>-<app>} like everything else.
     */
    @Test
    void everyDeployableIsAnOrdinaryServiceOfTheOneEnvironment() {
        assertThat(ESTATE.deploys()).containsExactlyInAnyOrder(
                "observability", "idp", "stt", "projects-goservice",
                "workspaces-goservice", "events-goservice", "mirror", "artifacts-goservice",
                "githost-goservice", "docs",
                "containers", "orchestrator-goservice", "maintenance-goservice", "system",
                "deployments", "certificates-goservice", "network-access",
                "dns", "gateway", "public", "egress-goservice", "toggles", "agents",
                "platform-access-monorepo", "release");
        // The chain's three deploy as the application their deployments.yml names, never as the
        // repository: the train waits for that row (qits-3256, qits-3259, qits-3262).
        assertThat(PlatformModel.application("dns")).isEqualTo("qits-dns");
        assertThat(PlatformModel.application("gateway")).isEqualTo("qits-gateway");
        assertThat(PlatformModel.application("public")).isEqualTo("qits-public");
        // qits-configuration was a deployable until its retirement (qits-765, qits-1396).
        assertThat(ESTATE.deploys()).doesNotContain("configuration");
        // postgres is neither here nor a deployable: it is the seed database, a seed-only service
        // the train never deploys, so the derivation pushes it and deploys it not.
        assertThat(ESTATE.deploys()).doesNotContain("oci-postgresql");
        // And every one of them is addressed by the one rule. A second rule is what this test
        // exists to catch coming back.
        for (String app : ESTATE.deploys()) {
            assertThat(PlatformModel.wireAlias(app, "dev"))
                    .as("the address of %s", app)
                    .isEqualTo("dev-" + PlatformModel.application(app));
        }
    }

    /**
     * <b>A golden-masters package named after a served host is the Go service's</b> (qits-3560):
     * qits-workspaces-golden-masters comes from qits-workspaces-goservice, whose contracts are
     * named after the host it took over. Any other name is its own model name.
     */
    @Test
    void aContractNamedAfterAHostIsPublishedByTheServiceThatServesIt() {
        assertThat(PlatformModel.contractProvider("workspaces")).isEqualTo(PlatformModel.WORKSPACES);
        assertThat(PlatformModel.contractProvider("registry")).isEqualTo(PlatformModel.ARTIFACTS);
        assertThat(PlatformModel.contractProvider("events")).isEqualTo(PlatformModel.EVENTS);
        assertThat(PlatformModel.contractProvider("ci")).isEqualTo("ci");
    }

    @Test
    void theSeedIsEveryServiceTheRestIsBuiltAndReachedThrough() {
        // The nameserver is in the seed because the boot itself writes to it: with a domain set, the
        // zone row is created over its API hours before the pipeline could have deployed it.
        //
        // The bus is in it since 2026-08-10, when ci's direct POST to the deployer was retired: a
        // green build is ci -> outbox -> qits-events -> the deployer's subscriber, and every hop has
        // to exist before the FIRST deployment. Deployed at phase 46 it did not.
        // The container orchestrator joined it on 2026-08-11 for qits-ci's step containers, and
        // stays after qits-ci left it (qits-4058).
        // qits-projects is in it since 2026-08-21, because a repository has a NAME: it owns the
        // alias table, /git/<projectId>/<repoName> resolves through it and nowhere else, and every
        // repository of this platform is created minutes into the boot. Deployed sixth of
        // seventeen it answered nothing until half the boot was over.
        // qits-system is in it since 2026-10-23 (qits-1547), because a run is a LEASE: every CI
        // run is one on a qits-system target, so the first release replay of a bootstrap needs the
        // service the localhost target registers with — up, with its database and idp client.
        // qits-workspaces is in it since 2026-10-30 (qits-889), because phase 1 builds everything
        // the platform runs in steady state. qits-configuration joined with it and left with its
        // retirement (qits-1396).
        // qits-certificates is in it since 2026-11-25 (qits-2524, qits-2645): the platform's own
        // certificate authority, built here like everything else but with no block in the
        // generated seed STACK — see PlatformModel.CORE's own javadoc.
        // qits-network-access is in it since 2026-12-06 (qits-2830), on qits-certificates' terms:
        // the door the platform host joins its own private network through, which has to be up
        // before anything pulls from a private name.
        // qits-gateway is in it since 2026-12-07 (qits-3284) on the same terms: the tunnel's
        // holder after the gateway cutover, which host-join has to find up before the edge.
        // qits-dns is in it since 2026-12-07 (qits-3256, D6): both edge resolvers forward to it
        // from their first deployment.
        // qits-edge left it with qits-3273: it is retired, and qits-certificates took its place
        // in the seed stack.
        // The registry is the Go service since qits-3560; the Java one left the seed, and the
        // train deploys it.
        // qits-maintenance and qits-release are in it since 2026-12-17 (qits-4061): the train
        // releases every repository through qits-release, and waits on qits-maintenance.
        assertThat(PlatformModel.CORE).containsExactlyInAnyOrder(
                "mirror", "artifacts-goservice", "githost-goservice", "projects-goservice",
                "containers", "deployments", "idp", "certificates-goservice", "events-goservice", "system",
                "workspaces-goservice", "network-access", "gateway", "dns", "maintenance-goservice",
                "release", "oci-postgresql");
        assertThat(PlatformModel.SEED_DEPLOY_ONLY).containsExactlyInAnyOrder("network-access",
                "gateway", "dns", "maintenance-goservice", "release");
        // qits-public is a train deploy, never seeded: no service the boot brings up claims a
        // path on it.
        assertThat(PlatformModel.CORE).doesNotContain("public");
        assertThat(PlatformModel.CORE).containsAll(PlatformModel.SEED_DEPLOY_ONLY);
        assertThat(PlatformModel.SEED_DEPLOYED).containsAll(PlatformModel.SEED_DEPLOY_ONLY);
        // Every seed service is also deployed through the pipeline afterwards, with ONE exception:
        // postgres stays the seed service for good, because re-reading its spec from qits-githost
        // (whose storage IS postgres) is a circular dependency that crash-loops it.
        assertThat(ESTATE.deploys()).containsAll(
                PlatformModel.CORE.stream().filter(name -> !name.equals("oci-postgresql")).toList());
        assertThat(ESTATE.deploys()).doesNotContain("oci-postgresql");
    }

    /**
     * <b>The seed images the deployer puts live before the first build</b>, in the train's order:
     * every seed service it deploys at all, less the deployer itself, whose self-update stays last
     * of the train. The edge is last, because its cutover takes
     * the bootstrap ingress's door away; qits-network-access directly before it, so it is running
     * when the edge's deployment brings the private edge up (qits-2830); qits-gateway between the
     * two, after the peers' source and before the edge whose tunnel it takes over (qits-3284).
     */
    @Test
    void theSeedDeployedAreTheCoreLessTheDeployerInTrainOrder() {
        assertThat(PlatformModel.SEED_DEPLOYED).containsExactly(
                "idp", "certificates-goservice", "projects-goservice", "workspaces-goservice", "events-goservice", "dns", "mirror",
                "githost-goservice", "containers", "system", "network-access",
                "gateway", "maintenance-goservice", "release", "artifacts-goservice");
        // The registry's seed deploy waits for host-join (qits-3273), and it is the last of this
        // list. qits-maintenance's and qits-release's wait for the target (qits-4061).
        assertThat(PlatformModel.SEED_DEPLOYED_FOR_THE_TRAIN)
                .containsExactly("maintenance-goservice", "release");
        assertThat(PlatformModel.SEED_DEPLOYED).containsAll(PlatformModel.SEED_DEPLOYED_FOR_THE_TRAIN);
        assertThat(PlatformModel.SEED_DEPLOYED.getLast())
                .isEqualTo(PlatformModel.SEED_DEPLOYED_AFTER_HOST_JOIN);
        assertThat(PlatformModel.SEED_DEPLOYED).doesNotContain("deployments", "oci-postgresql");
    }

    @Test
    void theRetiredDeployersAreGone() {
        assertThat(ESTATE.repos()).doesNotContain("cd", "serviceregistry");
        // And so are the pre-rename spellings: a name that resolves to no repository on the git
        // host creates one, pushes to it, and waits an hour for a build nobody asked for.
        assertThat(ESTATE.repos()).doesNotContain(
                // The six that carried the plane as a prefix. `idp` is NOT here: that is the
                // model name now, and asserting its absence would assert the idp away.
                "platform-idp", "platform-edge", "platform-mirror", "platform-maintenance",
                "platform-orchestrator", "platform-system",
                "platform-deployments", "platform-spa-deployments",
                // The byte-plane split retired these four on the other side of the same rule: a
                // name nothing hosts is a push into a repository nobody reads.
                "platform-artifacts", "platform-docs", "platform-spa-artifacts",
                "platform-spa-docs",
                // And the home page, removed from the platform on 2026-08-30: the wrapper declares
                // it no more, its row and its bare are deleted, and the org copy is archived. Left
                // here it would be created and pushed on every boot, with nobody maintaining it.
                "spa-home",
                // The blob store went the same way on 2026-08-30, by MERGE rather than by
                // archival: its jar is a module of the qits-registries reactor now, under the same
                // coordinate, so the seed still publishes it — through the registries entry. The
                // repository is retired, and a name here would seed a repository nothing hosts.
                "blobstore");
    }

    @Test
    void aClientNotNamedAfterItsServiceIsSpelledOutAndOneWithNoneSaysSo() {
        // A bundle directory is the Angular project key, so it moves when the client is renamed —
        // and the service's Dockerfile checks this exact path with `test -f`. A stale spelling here
        // fails the seed build minutes in, which is how the deployments client's rename was found.
        // The idp's login/register client landed on 2026-08-14, prebuilt-dist shape like the rest.
        assertThat(PlatformModel.seedUiPath("idp"))
                .isEqualTo("service/src/main/webui/dist/qits-platform-spa-idp/browser");
        // The Java qits-projects had its client in the seed; the Go service (qits-3398) has none.
        assertThat(PlatformModel.seedUiPath(PlatformModel.PROJECTS)).isEmpty();
        // No client, and empty is the answer that says so: a seed build must not be made to
        // require a bundle that does not exist. qits-containers serves machines and has no SPA at
        // all; qits-orchestrator is not in the seed. The services whose clients were retired with
        // epic qits-3038 serve none any more either.
        assertThat(PlatformModel.seedUiPath("containers")).isEmpty();
        for (String retired : List.of("artifacts", "ci", "deployments", "events", "githost",
                "mirror", "system")) {
            assertThat(PlatformModel.seedUiPath(retired)).as(retired).isEmpty();
        }
        assertThat(PlatformModel.seedUiPath(PlatformModel.ORCHESTRATOR)).isEmpty();
        assertThat(PlatformModel.CORE).doesNotContain(PlatformModel.ORCHESTRATOR);
        assertThat(PlatformModel.seedUiPath("edge")).isEmpty();
        assertThat(PlatformModel.seedUiPath("oci-postgresql")).isEmpty();
    }

    /**
     * <b>Where a seed client is built from and what of it is kept</b> (qits-889): the webui
     * submodule is the bundle path up to its {@code dist/}, and the bundle is the rest — the same
     * {@code dist/<project>/browser} Angular's application builder writes by default.
     */
    @Test
    void aSeedClientIsBuiltFromTheWebuiAboveItsBundle() {
        assertThat(PlatformModel.seedWebuiPath("idp")).isEqualTo("service/src/main/webui");
        assertThat(PlatformModel.seedBundlePath("idp"))
                .isEqualTo("dist/qits-platform-spa-idp/browser");
        assertThat(PlatformModel.seedWebuiPath("edge")).isEmpty();
        assertThat(PlatformModel.seedBundlePath("edge")).isEmpty();
        // One seed image carries a client: epic qits-3038 retired the rest, and the Java
        // qits-projects' left with it (qits-3398).
        assertThat(PlatformModel.seedClients()).containsExactly("idp");
        assertThat(PlatformModel.seedUiPath(PlatformModel.WORKSPACES)).isEmpty();
    }

    @Test
    void anImageRepositoryKeepsItsDockerfileAtItsRoot() {
        // A service keeps it in docker/; an image repository IS the Dockerfile. The seed build has
        // to agree with the repository's own pipeline config, which says -f Dockerfile.
        assertThat(PlatformModel.dockerfilePath("oci-postgresql")).isEqualTo("Dockerfile");
        assertThat(PlatformModel.dockerfilePath("ci")).isEqualTo("docker/Dockerfile");
        assertThat(PlatformModel.dockerfilePath("idp")).isEqualTo("docker/Dockerfile");
    }

    /**
     * <b>A STORAGE ID IS MINTED, and every call mints another one.</b> That is the whole of the
     * 2026-08-21 ruling at this seam: the key qits-githost stores a repository under is an opaque
     * uuid with nothing in it that anyone above the seam says. The name lives in qits-projects'
     * alias table and nowhere else, so nothing here may be derived from one — a second project
     * holding a repository of the same name would collide in the store the moment it could be.
     * <p>
     * The memory is {@code Boot.storageId}, which mints once per repository per run and records
     * what it minted. This method is asked exactly once per bare.
     */
    @Test
    void aStorageIdIsAFreshUuidEveryTimeItIsAskedFor() {
        String first = PlatformModel.seedStorageId();
        String second = PlatformModel.seedStorageId();

        assertThat(first).isNotEqualTo(second);
        assertThat(UUID.fromString(first)).hasToString(first);
        // And it is a value qits-projects' adopt route accepts: [A-Za-z0-9][A-Za-z0-9-]{0,63}.
        assertThat(first).matches("[A-Za-z0-9][A-Za-z0-9-]{0,63}");
        // Nothing about the repository is in it. The name used to BE it.
        assertThat(first).doesNotContain("qits");
    }

    /**
     * The one repository the seed publishes by module. Its event vocabulary is what qits-ci and
     * qits-projects consume; the git host's service is not for anyone to resolve.
     */
    @Test
    void theGitHostIsNotSeededByModuleAndEveryOtherRepositoryWhole() {
        // qits-3182: no consumer pins qits-githost-events any more, so the seed skips it.
        assertThat(PlatformModel.mavenModule(PlatformModel.GITHOST)).isEmpty();
        // The orchestrator's one published LIBRARY, and not its service: consumers pin
        // qits-containers-client, and the service module is a native image nobody resolves. Since
        // qits-796 `core` is no longer a second one — it is an internal module of this reactor with
        // no consumer, so publishing it bought nothing.
        assertThat(PlatformModel.mavenModule("containers")).isEqualTo("client");
        assertThat(PlatformModel.mavenModule("eventstream")).isEmpty();
        // qits-containers-driver is a repository of its own now, seeded on eventstream's terms —
        // published whole, like eventstream, rather than filtered to one module of a reactor.
        assertThat(PlatformModel.mavenModule("containers-driver")).isEmpty();
        // Whole, and that is how the blob store is seeded: it is a module of this reactor.
        assertThat(PlatformModel.mavenModule("registries")).isEmpty();
        assertThat(PlatformModel.mavenModule("integrations-quarkus")).isEmpty();
    }

    /**
     * <b>THE CI RUNNER IS GONE (qits-1547).</b> Every CI run is a lease on a qits-system target, so
     * nothing clones, builds or starts qits-ci-runner-daemon any more — its repository is no
     * platform repository of this boot, and its name resolves to nothing.
     */
    @Test
    void theCiRunnerIsNoRepositoryOfTheBootAnyMore() {
        assertThat(ESTATE.repos()).doesNotContain("ci-runner");
        // nameOf answers any qits- name; membership is the wrapper's, and it has no ci runner.
        assertThat(ESTATE.sourceRepos()).doesNotContain(PlatformModel.nameOf("qits-ci-runner-daemon"));
        assertThat(PlatformModel.mavenModule("ci-runner")).isEmpty();
    }

    /**
     * The wire contract qits-system compiles against, one module of a daemon's reactor. The other
     * module is a native binary, which the seed has no reason to build for a jar. qits-ci's
     * daemon contract left with qits-ci (qits-4058).
     */
    @Test
    void theDaemonsAreSeededByTheirProtocolModule() {
        assertThat(PlatformModel.mavenModule("ci-daemon")).isEmpty();
        assertThat(PlatformModel.mavenModule("system-runner-daemon"))
                .isEqualTo("system-runner-protocol");
    }

    @Test
    void theDeployablesAndTheSeededReposAreDisjointAndTogetherAreEveryRepository() {
        assertThat(ESTATE.deploys()).doesNotContainAnyElementsOf(
                ESTATE.order().pushes());
        assertThat(ESTATE.repos())
                .hasSize(ESTATE.deploys().size() + ESTATE.order().pushes().size())
                .containsAll(ESTATE.deploys())
                .containsAll(ESTATE.order().pushes());
    }

    /**
     * The shared agent harness, added on 2026-09-10. Both agent daemons resolve its jars from the
     * store, so it is cloned, hosted and seed-published like qits-userflows — and neither deployed
     * nor replayed: nothing pins an image of it, and the seed publishes put its jars in the store.
     */
    @Test
    void theAgentHarnessIsASeededLibrary() {
        assertThat(ESTATE.order().pushes()).contains("coding-agents");
        assertThat(ESTATE.deploys()).doesNotContain("coding-agents");
        // A replay since qits-3: both agent daemons and qits-workspaces pin its jars at a calver,
        // and being seed-built is no exemption.
        assertThat(ESTATE.order().replays()).contains("coding-agents");
        assertThat(PlatformModel.repo("coding-agents")).isEqualTo("qits-coding-agents");
        assertThat(PlatformModel.nameOf("qits-coding-agents")).isEqualTo("coding-agents");
        assertThat(PlatformModel.mavenModule("coding-agents")).isEmpty();
        assertThat(ESTATE.carriesVersionIdentity("coding-agents")).isTrue();
    }

    /**
     * Every publisher whose release is replayed needs a repository on the git host, a checkout and a
     * main history — which is what being a push gets it. A replay that were no push would have no
     * source directory to read a tag out of, and the replay phase fails on a path nobody cloned.
     */
    @Test
    void everyReleasePublisherIsARepositoryTheBootstrapSeeds() {
        assertThat(ESTATE.order().pushes()).containsAll(ESTATE.order().replays());
        // Dependency order, and the one pair that is load-bearing: the daemon builds pull
        // qits/workspace-base at a pinned version, and the base's own replay is what publishes it.
        assertThat(ESTATE.order().replays())
                .containsSubsequence("oci-workspace", "workspace-daemon")
                .containsSubsequence("oci-workspace", "projects-daemon");
        // The byte-plane lib joined once its consumers moved onto calvers — artifacts, githost and
        // mirror pin its jars at 2026.1103.145246 — which is the condition it was waiting for.
        assertThat(ESTATE.order().replays()).contains("registries");
    }

    /**
     * <b>qits-workspaces-runner-daemon was a release publisher from 2026-10-05 (qits-626) until
     * the target retired it (qits-1535)</b>, and it went with its submodule: the derivation follows
     * the wrapper, so nothing hosts, replays or deploys it, and no pom pins its protocol any more.
     */
    @Test
    void theRetiredWorkspacesRunnerIsNoPartOfTheBoot() {
        assertThat(ESTATE.repos()).doesNotContain("workspaces-runner-daemon");
        assertThat(PinnedVersions.PRODUCERS).doesNotContainValue("workspaces-runner-daemon");
    }

    /**
     * <b>qits-system-runner-daemon, added on 2026-10-23 (qits-1535): a release publisher, never a
     * deployable.</b> The target phase starts {@code qits/qits-system-runner} at the version
     * qits-system pins, and only this repository's release run puts it in the store — so it is
     * replayed before the train, and the replay asks for the image AND the protocol jar
     * qits-system's own build resolves.
     */
    @Test
    void theSystemRunnerDaemonIsAReplayedImagePublisher() {
        assertThat(ESTATE.order().pushes()).contains("system-runner-daemon");
        assertThat(ESTATE.deploys()).doesNotContain("system-runner-daemon");
        // A replay by the membership rule: qits-system pins its protocol jar at a release.
        assertThat(ESTATE.order().replays()).contains("system-runner-daemon");
        // What its replay asks the registry for: the image and the jar its release.yml declares.
        assertThat(ESTATE.publishes("system-runner-daemon")).containsExactlyInAnyOrder(
                new Coordinate(Ecosystem.DOCKER, "qits/qits-system-runner"),
                new Coordinate(Ecosystem.MAVEN, "eu.wohlben.qits:qits-system-runner-protocol"));
        assertThat(PlatformModel.repo("system-runner-daemon"))
                .isEqualTo("qits-system-runner-daemon");
        assertThat(PlatformModel.repoPath("system-runner-daemon"))
                .isEqualTo("daemons/qits-system-runner-daemon");
        assertThat(ESTATE.carriesVersionIdentity("system-runner-daemon")).isTrue();
    }

    /**
     * <b>qits-containers-javalib, added on 2026-10-04 (qits-796), on qits-eventstream's own
     * terms.</b> It is a seeded, replayed library with no platform dependency of its own, and
     * qits-containers-service now depends on its one published jar — which is why
     * qits-containers-service stopped publishing {@code qits-containers-core} the same day: that
     * module has no consumer left and stays internal to the service's own reactor.
     */
    @Test
    void theContainersDriverIsASeededLibraryOnEventstreamsTerms() {
        assertThat(ESTATE.order().pushes()).contains("containers-driver");
        assertThat(ESTATE.order().replays()).contains("containers-driver");
        assertThat(ESTATE.deploys()).doesNotContain("containers-driver");
        assertThat(PlatformModel.repo("containers-driver")).isEqualTo("qits-containers-javalib");
        assertThat(PlatformModel.nameOf("qits-containers-javalib")).isEqualTo("containers-driver");
        assertThat(PlatformModel.repoPath("containers-driver"))
                .isEqualTo("libs/qits-containers-javalib");
        assertThat(PlatformModel.mavenModule("containers-driver")).isEmpty();
        assertThat(ESTATE.publishes("containers-driver")).containsExactly(
                new Coordinate(Ecosystem.MAVEN, "eu.wohlben.qits:qits-containers-driver"));
        assertThat(ESTATE.carriesVersionIdentity("containers-driver")).isTrue();
        // The service's own client module no longer publishes core beside it.
        assertThat(PlatformModel.mavenModule("containers")).isEqualTo("client");
    }

    /**
     * {@code before} deploys before {@code after}, and the reason is a {@link CutoverRules} pair or
     * a RUNTIME edge the declarations derive — never a position in a list.
     */
    private static void deploysBefore(String before, String after, String rule) {
        List<String> deploys = ESTATE.deploys();
        assertThat(deploys).contains(before, after);
        assertThat(deploys.indexOf(before)).as("%s before %s: %s", before, after, rule)
                .isLessThan(deploys.indexOf(after));
    }

    /** The order of every one of {@code befores} against {@code after}, by one rule. */
    private static void deploysBefore(List<String> befores, String after, String rule) {
        befores.forEach(before -> deploysBefore(before, after, rule));
    }

    @Test
    void theDeployerIsLastTheEdgeLastOfTheRestAndTheByteplaneInItsForcedOrder() {
        // Every other deploy before the deployer: its deployment is the self-update handoff.
        assertThat(ESTATE.deploys().getLast()).isEqualTo("deployments");
        // No edge in the train at all (qits-3273): it is retired.
        assertThat(ESTATE.deploys()).doesNotContain("edge");
        // The database is NOT in the train: re-reading its spec from qits-githost (whose storage
        // is postgres) is a circular dependency, so it stays the seed service.
        assertThat(ESTATE.deploys()).doesNotContain("oci-postgresql");
        // The idp mints every later application's tokens: each declares idp:client, a RUNTIME
        // edge. Observability declares none and is ordered by nothing — "observability first"
        // was a preference for quiet OTLP warnings, dropped with the list (qits-3).
        ESTATE.deploys().stream().filter(app -> !app.equals("idp") && !app.equals("observability"))
                .forEach(app -> deploysBefore("idp", app, "idp:client"));
        // The mirror before everything whose build resolves through it, and the git host after
        // the store.
        deploysBefore("mirror", PlatformModel.ARTIFACTS,
                "every later build resolves through the mirror");
        deploysBefore(PlatformModel.ARTIFACTS, PlatformModel.GITHOST, "the byte plane's build path");
        // docs reads from qits-artifacts. (It also exports telemetry to qits-observability, as
        // every service does; that was observability first again, and is no rule.)
        deploysBefore(PlatformModel.ARTIFACTS, "docs", "docs reads from the registry");
        deploysBefore(PlatformModel.GITHOST, "docs", "docs goes after githost");
        deploysBefore("docs", "containers", "docs before containers");
        // No adjacency is asserted: the byte plane's three are ordered, never required to sit
        // side by side.
    }

    /**
     * The deployer and the container orchestrator hold a credential because each PULLS images, and
     * a docker config.json is a client id and a secret. Both are seed services, so this bootstrap
     * creates those two clients itself — every other application declares an {@code idp:client}
     * resource and is handed one by the deployer.
     */
    @Test
    void thePullersHoldACredentialOfTheirOwnAndTheBootstrapCreatesIt() {
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS).contains("deployments", "containers");
        // The deployer's id lost its tier with the plane move; the orchestrator is still a tier's.
        // The id IS the wire alias, which is why there is one derivation and no second list.
        assertThat(PlatformModel.wireAlias("deployments", "prod")).isEqualTo("prod-qits-deployments");
        assertThat(PlatformModel.wireAlias("containers", "prod"))
                .isEqualTo("prod-qits-containers");
    }

    /**
     * <b>The technical processes service is a CALLER, so it is deployed after everything it
     * calls.</b> Its gc process drives qits-artifacts, qits-containers and the deployer,
     * and it holds a scheduler — a cutover landing while a peer is mid-cutover is a run whose steps
     * fail against a service being replaced. It still stays above the deployer, whose cutover is
     * the self-update handoff.
     */
    @Test
    void theOrchestratorIsDeployedAfterEveryPeerItCalls() {
        deploysBefore(List.of(PlatformModel.ARTIFACTS, "containers"), PlatformModel.ORCHESTRATOR,
                "it calls them from a scheduler");
        deploysBefore(PlatformModel.ORCHESTRATOR, "deployments", "the self-update handoff is last");
        // A Go service since qits-4212: deploys as qits-orchestrator-goservice.
        assertThat(PlatformModel.wireAlias(PlatformModel.ORCHESTRATOR, "dev"))
                .isEqualTo("dev-qits-orchestrator-goservice");
        assertThat(PlatformModel.wireAlias(PlatformModel.ORCHESTRATOR, "prod"))
                .isEqualTo("prod-qits-orchestrator-goservice");
        assertThat(PlatformModel.wireAlias(PlatformModel.ORCHESTRATOR, "preprod"))
                .isEqualTo("preprod-qits-orchestrator-goservice");
        assertThat(PlatformModel.pdNamePrefix(PlatformModel.ORCHESTRATOR, "prod"))
                .isEqualTo("qits-pd-prod-qits-orchestrator-goservice-");
        // A service in the directory its ROLE puts it in, and the Dockerfile where every service
        // keeps one.
        assertThat(PlatformModel.repoPath(PlatformModel.ORCHESTRATOR))
                .isEqualTo("services/qits-orchestrator-goservice");
        assertThat(PlatformModel.dockerfilePath(PlatformModel.ORCHESTRATOR))
                .isEqualTo("docker/Dockerfile");
        // Published whole: it has no module a consumer resolves.
        assertThat(PlatformModel.mavenModule(PlatformModel.ORCHESTRATOR)).isEmpty();
    }

    /**
     * <b>It mints against every peer it drives, and its credential arrives with its own
     * deployment.</b> Nothing runs it during the seed window, so it is not one of the five clients
     * this bootstrap creates: it declares an {@code idp:client} resource like every other
     * deployable and qits-deployments creates it, records it and injects it.
     */
    @Test
    void theOrchestratorsCredentialArrivesWithItsOwnDeployment() {
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS).doesNotContain(PlatformModel.ORCHESTRATOR);
        assertThat(ESTATE.deploys()).contains(PlatformModel.ORCHESTRATOR);
        // Its client id is its wire alias.
        assertThat(PlatformModel.wireAlias(PlatformModel.ORCHESTRATOR, "prod"))
                .isEqualTo("prod-qits-orchestrator-goservice");
    }

    /**
     * <b>The dependency inventory is a READER, so it is deployed after everything it reads.</b> It
     * takes the catalog from qits-projects, the manifests from qits-githost, the internal versions
     * from qits-artifacts and the external ones from qits-mirror. It holds a scheduler, so a cutover landing inside a peer's window is a scan
     * whose reads fail against a service being replaced. It stays above the edge and the deployer
     * for the reason everything does.
     */
    @Test
    void theDependencyInventoryIsDeployedAfterEveryPeerItReads() {
        deploysBefore(List.of(PlatformModel.PROJECTS, "mirror", PlatformModel.ARTIFACTS, PlatformModel.GITHOST),
                PlatformModel.MAINTENANCE,
                "its scheduler reads those four");
        // A SEED SERVICE since qits-4061: the train waits on it. It is seed-deployed by the
        // deployer, after the registry, with no block in the seed stack.
        assertThat(PlatformModel.CORE).contains(PlatformModel.MAINTENANCE);
        assertThat(PlatformModel.SEED_DEPLOY_ONLY).contains(PlatformModel.MAINTENANCE);
        assertThat(PlatformModel.seedUiPath(PlatformModel.MAINTENANCE)).isEmpty();
        // It carries version identity, so a restoring boot stands it at its newest release rather
        // than shipping main.
        assertThat(ESTATE.carriesVersionIdentity(PlatformModel.MAINTENANCE)).isTrue();
        // A Go service since qits-4039: deploys as qits-maintenance-goservice.
        assertThat(PlatformModel.wireAlias(PlatformModel.MAINTENANCE, "dev"))
                .isEqualTo("dev-qits-maintenance-goservice");
        assertThat(PlatformModel.wireAlias(PlatformModel.MAINTENANCE, "prod"))
                .isEqualTo("prod-qits-maintenance-goservice");
        assertThat(PlatformModel.wireAlias(PlatformModel.MAINTENANCE, "preprod"))
                .isEqualTo("preprod-qits-maintenance-goservice");
        assertThat(PlatformModel.pdNamePrefix(PlatformModel.MAINTENANCE, "prod"))
                .isEqualTo("qits-pd-prod-qits-maintenance-goservice-");
        // A service in the directory its ROLE puts it in.
        assertThat(PlatformModel.repoPath(PlatformModel.MAINTENANCE))
                .isEqualTo("services/qits-maintenance-goservice");
        assertThat(PlatformModel.dockerfilePath(PlatformModel.MAINTENANCE))
                .isEqualTo("docker/Dockerfile");
        // Published whole: it has no module a consumer resolves.
        assertThat(PlatformModel.mavenModule(PlatformModel.MAINTENANCE)).isEmpty();
        assertThat(ESTATE.order().replays()).doesNotContain(PlatformModel.MAINTENANCE);
    }

    /**
     * <b>It mints for three guarded peers and needs one CLAIM the others do not.</b> qits-ci's
     * trigger route calls {@code requireProject("*")}, which passes only for a token granted every
     * project — so a bump naming ONE repository is refused without the wildcard. The registries it
     * reads versions from are unguarded on qits-net, so it holds no client for them.
     */
    @Test
    void theDependencyInventoryMintsForItsThreeGuardedPeers() {
        // Not a seed client: nothing runs it during the seed window, so its credential is the
        // idp:client resource it declares and qits-deployments is what creates it.
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS).doesNotContain(PlatformModel.MAINTENANCE);
        assertThat(ESTATE.deploys()).contains(PlatformModel.MAINTENANCE);
        // The three peers it drives, at the aliases it dials them by — two tiers' and one bare.
        assertThat(PlatformModel.wireAlias("projects", "prod")).isEqualTo("prod-qits-projects");
        assertThat(PlatformModel.wireAlias(PlatformModel.GITHOST, "prod")).isEqualTo("prod-qits-githost-goservice");
        assertThat(PlatformModel.wireAlias(PlatformModel.MAINTENANCE, "prod"))
                .isEqualTo("prod-qits-maintenance-goservice");
    }

    /**
     * <b>The base system panels call NO peer, so nothing in the train is a dependency of them.</b>
     * Every answer is the local docker daemon's. They are last of the platform-tier applications
     * for a different reason: their own cutover drops every terminal an operator has open, so it
     * lands after the rest of the train rather than in the middle of it.
     */
    @Test
    void theBaseSystemPanelsAreDeployedLastOfThePlatformTierAndCallNoPeer() {
        deploysBefore(List.of("containers", PlatformModel.ORCHESTRATOR, PlatformModel.MAINTENANCE), "system",
                "its cutover drops every open terminal");
        // A SEED SERVICE since qits-1547, and not for its panels: the localhost target registers
        // with its targets module before the first release replay. Its console was retired with
        // epic qits-3038, so its seed image stages no client.
        assertThat(PlatformModel.CORE).contains("system");
        assertThat(PlatformModel.seedUiPath("system")).isEmpty();
        // It carries version identity, so a restoring boot stands it at its newest release.
        assertThat(ESTATE.carriesVersionIdentity("system")).isTrue();
        // A platform service: what it shows is a MACHINE, which has no per-tier half.
        assertThat(PlatformModel.wireAlias("system", "dev")).isEqualTo("dev-qits-system");
        assertThat(PlatformModel.wireAlias("system", "prod"))
                .isEqualTo("prod-qits-system");
        assertThat(PlatformModel.wireAlias("system", "preprod"))
                .isEqualTo("preprod-qits-system");
        assertThat(PlatformModel.pdNamePrefix("system", "prod"))
                .isEqualTo("qits-pd-prod-qits-system-");
        // A service in the directory its ROLE puts it in.
        assertThat(PlatformModel.repoPath("system"))
                .isEqualTo("services/qits-system-service");
        assertThat(PlatformModel.dockerfilePath("system")).isEqualTo("docker/Dockerfile");
        // Published whole: it has no module a consumer resolves.
        assertThat(PlatformModel.mavenModule("system")).isEmpty();
        assertThat(ESTATE.order().replays()).doesNotContain("system");
    }

    /**
     * <b>Its client exists to be a DOCKER CREDENTIAL, which is the third of its kind.</b> It mints
     * against no peer — it has none — but the glances image its Overview terminal runs is pulled
     * through the platform mirror, and the edge has granted no anonymous read since 2026-08-14. So
     * it gets a client and a secret for the same reason the deployer and the container
     * orchestrator did: the pull has to name the service that was refused.
     */
    @Test
    void theBaseSystemPanelsHoldAClientBecauseTheyPullGlancesThroughTheMirror() {
        // The client is real, a DOCKER credential and — since the targets module — the one every
        // target's credentials are commissioned with. qits-system is a seed service since
        // qits-1547, so this bootstrap creates it against the running idp like the other seed
        // services' rather than waiting for a deployment to.
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS).contains("system");
        assertThat(ESTATE.deploys()).contains("system");
        // And the alias the templates spell for its gate, which is also that client's id.
        assertThat(PlatformModel.modelTokens("prod", ESTATE))
                .containsEntry("ALIAS_SYSTEM", "prod-qits-system");
    }

    @Test
    void aClientIdIsAWireAliasSoItFollowsTheEnvironment() {
        // The five clients this bootstrap creates, in the order it creates them, spelled the way
        // the idp will know them. Two of the five are on the platform plane and take no tier name
        // from one — which is exactly what makes this a derivation rather than a list, and this
        // string is where a plane move that did not reach the idp would show up as an
        // invalid_client nobody could explain.
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS.stream()
                .map(app -> PlatformModel.wireAlias(app, "prod")).toList())
                .containsExactly("prod-qits-projects-goservice", "prod-qits-containers",
                        "prod-qits-deployments", "prod-qits-certificates-goservice", "prod-qits-system",
                        "prod-qits-workspaces-goservice", "prod-qits-githost-goservice",
                        "prod-qits-artifacts-goservice", "prod-qits-events-goservice");
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS.stream()
                .map(app -> PlatformModel.wireAlias(app, "preprod")).toList())
                .containsExactly("preprod-qits-projects-goservice",
                        "preprod-qits-containers", "preprod-qits-deployments",
                        "preprod-qits-certificates-goservice", "preprod-qits-system",
                        "preprod-qits-workspaces-goservice", "preprod-qits-githost-goservice",
                        "preprod-qits-artifacts-goservice", "preprod-qits-events-goservice");
        // The registry row and the generated files are keyed by the APPLICATION instead, because a
        // placeholder cannot be spelled with an environment name the template does not know yet.
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS.stream()
                .map(PlatformModel::application).toList())
                .containsExactly("qits-projects-goservice", "qits-containers", "qits-deployments",
                        "qits-certificates-goservice", "qits-system", "qits-workspaces-goservice",
                        "qits-githost-goservice", "qits-artifacts-goservice",
                        "qits-events-goservice");
        // The mirror holds no client at all: it has no auth surface. The git host does since the
        // Go service (qits-3155), which mints the bearer for its events from it.
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS).doesNotContain("mirror");
    }

    /**
     * <b>The generated files spell no alias for themselves.</b> An alias moves when an application
     * was a token the model filled while an application could change plane — which is what made it the
     * one place a plane is decided. Before this, the templates pasted a repository name after an
     * ENV_KEY token and the deployer's flip landed in neither file.
     * <p>
     * The alias is also the CLIENT ID, which is why a second family for it would be a copy: a
     * {@code CLIENT_KEY_<APP>} token existed while the idp's registry was a config file keyed by
     * client id, and went with it.
     */
    @Test
    void everyAliasTheTemplatesNeedComesOutOfTheModel() {
        Map<String, String> tokens = PlatformModel.modelTokens("prod", ESTATE);

        // An environment service carries the tier; a platform one has no tier to carry.
        assertThat(tokens).containsEntry("ALIAS_CONTAINERS", "prod-qits-containers")
                .containsEntry("ALIAS_DEPLOYMENTS", "prod-qits-deployments")
                .containsEntry("ALIAS_EVENTS_GOSERVICE", "prod-qits-events-goservice")
                .containsEntry("ALIAS_IDP", "prod-qits-idp");
        // And not one key of the retired per-client family, which no generated file reads.
        assertThat(tokens.keySet()).noneMatch(key -> key.startsWith("CLIENT_KEY_"));
        // Every application, so a service added to the model needs no second edit here.
        assertThat(tokens.keySet())
                .containsAll(ESTATE.repos().stream()
                        .map(app -> "ALIAS_" + PlatformModel.clientKey(app)).toList());
        // And it follows the environment name, which the templates cannot.
        assertThat(PlatformModel.modelTokens("preprod", ESTATE))
                .containsEntry("ALIAS_CONTAINERS", "preprod-qits-containers")
                // Every alias follows the environment now. The bus was the example of one that did
                // NOT — it was the bare qits-events on any tier, because it was on the plane.
                .containsEntry("ALIAS_EVENTS_GOSERVICE", "preprod-qits-events-goservice");
    }

    /**
     * <b>The edge's client id IS its service's alias now, and that is the change.</b> It used to be
     * the session gate's {@code <env>-qits-edge} — an environment's credential for the one process
     * that serves every environment — which is why both the idp and the edge had to be told the
     * same invented pair. The client is an {@code idp:client} resource keyed by the APPLICATION
     * today, so it is qits-edge: one row, one id, and the service reads it out of
     * QITS_RESOURCE_IDP_CLIENT_ID like every other application.
     */
    @Test
    void theCertificatesSeedClientIsTheServicesOwnAlias() {
        // qits-certificates is in the seed stack (qits-3273), so its idp client is created before
        // it; the retired edge has none.
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS)
                .contains(PlatformModel.CERTIFICATES).doesNotContain("edge");
        assertThat(PlatformModel.wireAlias(PlatformModel.CERTIFICATES, "prod"))
                .isEqualTo("prod-qits-certificates-goservice");
        assertThat(PlatformModel.wireAlias(PlatformModel.CERTIFICATES, "preprod"))
                .isEqualTo("preprod-qits-certificates-goservice");
    }

    @Test
    void clientKeysAreTheEnvironmentSpelling() {
        assertThat(PlatformModel.clientKey("prod-qits-ci")).isEqualTo("PROD_QITS_CI");
        assertThat(PlatformModel.clientKey("prod-qits-artifacts"))
                .isEqualTo("PROD_QITS_ARTIFACTS");
    }

    /**
     * WHO IS RESTORED, and it is narrower than "who is seeded". A deployable and a release
     * publisher each have a last release the platform can state; a step-image source or an SPA seed
     * source is rebuilt from source every boot and pinned by nobody, so its tags go stale unnoticed
     * — qits-oci's newest one predated the `build` user its step images grew, and the seed built
     * from it could not launch a step that declares `user: build`.
     */
    @Test
    void onlyDeployablesAndPublishersCarryVersionIdentity() {
        assertThat(ESTATE.carriesVersionIdentity("containers")).isTrue();
        assertThat(ESTATE.carriesVersionIdentity("idp")).isTrue();
        assertThat(ESTATE.carriesVersionIdentity("eventstream")).isTrue();
        assertThat(ESTATE.carriesVersionIdentity("oci-workspace")).isTrue();
        // Pushed, and neither deployed nor pinned at a release: the SPA seed sources and the
        // editor image.
        assertThat(ESTATE.carriesVersionIdentity("spa-idp")).isFalse();
        assertThat(ESTATE.carriesVersionIdentity("oci-workspace-editor")).isFalse();
        // Replays since qits-3, so they stand at their release too: qits-workspace-oci pins the
        // step images' node-browser-base at a calver, and qits-system pins
        // qits-system-runner-protocol. A pin is only as good as the registry behind it; being
        // seed-built is no exemption.
        assertThat(ESTATE.carriesVersionIdentity("oci")).isTrue();
        assertThat(ESTATE.carriesVersionIdentity("system-runner-daemon")).isTrue();
        // The seed database too: it is not deployed and nobody pins a postgres release, so its
        // seed image builds from main.
        assertThat(ESTATE.carriesVersionIdentity("oci-postgresql")).isFalse();
        // Every entry of both sets, so a new deployable cannot be added without one.
        assertThat(ESTATE.deploys()).allSatisfy(name ->
                assertThat(ESTATE.carriesVersionIdentity(name)).isTrue());
        assertThat(ESTATE.order().replays()).allSatisfy(name ->
                assertThat(ESTATE.carriesVersionIdentity(name)).isTrue());
    }

    /**
     * <b>The label an application is reached at, which is its name without the two prefixes.</b>
     * The plane says where a service RUNS and never where it is answered: there is one idp for the
     * platform and it is {@code idp.<env>.<domain>}. The same derivation qits-deployments makes in
     * {@code DeployService.browserHost}, asked from the outside.
     */
    @Test
    void aBrowserLabelIsTheApplicationNameWithoutItsPrefixes() {
        assertThat(PlatformModel.browserLabel("ci")).isEqualTo("ci");
        assertThat(PlatformModel.browserLabel("idp")).isEqualTo("idp");
        assertThat(PlatformModel.browserLabel("edge")).isEqualTo("edge");
        assertThat(PlatformModel.browserLabel("orchestrator")).isEqualTo("orchestrator");
        assertThat(PlatformModel.browserLabel("oci-postgresql")).isEqualTo("oci-postgresql");
    }

    /**
     * <b>THE ACCEPTANCE PIN: the whole value a dev platform renders</b>, spelled out rather than
     * derived a second time, because what this list has to match is a live platform's
     * {@code QITS_PROJECTS_RESERVED_SLUGS} — hand-widened on 2026-09-07 and re-imported by every
     * bootstrap since. A derivation asserted against itself would pass while the platform and the
     * template disagreed.
     * <p>
     * Thirty-one entries: the environment, the twenty-six deployables' browser labels
     * (qits-network-access joined the estate's deploys with qits-2830; qits-dns, qits-gateway and
     * qits-public with the direct-access chain; qits-agents, qits-egress and qits-toggles with the
     * estate fixture in qits-3320; qits-release in qits-3493), {@code workspaces-goservice}'s derived label beside the host
     * {@code workspaces} it declares (qits-3354), the MCP service's derived label
     * {@code access-mcp-service} beside the host {@code mcp} it declares (qits-3494), and the edge app labels no
     * application name spells ({@code registry} is the registry). The Go registry adds its derived
     * label {@code artifacts-goservice} (qits-3560). {@code ci} left with qits-ci (qits-4058). {@code idp} and {@code edge} are in it twice over — from
     * the derived deploys and by name — and appear once.
     */
    @Test
    void theReservedSlugsAreTheEnvironmentAndEveryServiceLabel() {
        assertThat(PlatformModel.reservedSlugs("dev", ESTATE.deploys())).isEqualTo("dev,"
                + "access-mcp-service,agents,artifacts-goservice,certificates,certificates-goservice,containers,deployments,dns,docs,edge,egress,egress-goservice,"
                + "events,events-goservice,gateway,githost,githost-goservice,idp,maintenance,maintenance-goservice,mcp,mirror,network-access,"
                + "observability,orchestrator,orchestrator-goservice,projects,projects-goservice,public,registry,release,"
                + "stt,system,toggles,workspaces,workspaces-goservice");
    }

    /**
     * <b>A tier called after a service reserves that label once</b>, not twice — the environment is
     * always first, and the label set drops what it already says. The rerun invariant is the whole
     * reason this value has a fixed order at all: a list that reshuffled itself would change the
     * seed stack, and restart qits-projects, for nothing.
     */
    @Test
    void anEnvironmentNamedAfterAServiceIsReservedOnce() {
        List<String> slugs = PlatformModel.reservedSlugList("docs", ESTATE.deploys());

        assertThat(slugs).startsWith("docs").containsOnlyOnce("docs");
        assertThat(slugs).isEqualTo(PlatformModel.reservedSlugList("docs", ESTATE.deploys()));
    }

    /**
     * <b>An application this bootstrap gains reserves its own label, with nobody editing a list.</b>
     * That is what makes the value derived rather than written: the three the edge configures are a
     * list because one of them ({@code registry}) is no application's name, and
     * every other label comes off the deployables themselves.
     */
    @Test
    void everyDeployableAndEveryEdgeAppReservesItsLabel() {
        List<String> slugs = PlatformModel.reservedSlugList("dev", ESTATE.deploys());

        assertThat(ESTATE.deploys()).allSatisfy(name ->
                assertThat(slugs).contains(PlatformModel.browserLabel(name)));
        assertThat(slugs).containsAll(PlatformModel.EDGE_APPS);
    }

    /**
     * WHICH TAG IS THE RELEASE, asked by the boot twice — the commit each checkout stands at and
     * the commit the deploy ref is moved to. git sorted the list newest-version-first; this picks
     * the newest that is a version.
     */
    @Test
    void theNewestCalverTagIsTheRelease() {
        assertThat(PlatformModel.newestRelease(
                List.of("2026.812.101500", "2026.811.090000"))).isEqualTo("2026.812.101500");
    }

    /**
     * A stray tag sorts above every CalVer under {@code --sort=-v:refname} — letters beat digits —
     * so without this filter a boot would build and deploy whatever commit it named.
     */
    @Test
    void aStrayTagIsNotARelease() {
        assertThat(PlatformModel.newestRelease(List.of("latest", "v2", "2026.812.101500")))
                .isEqualTo("2026.812.101500");
        assertThat(PlatformModel.newestRelease(List.of("latest", "nightly"))).isEmpty();
        assertThat(PlatformModel.newestRelease(List.of())).isEmpty();
    }

    /**
     * <b>Two repositories the boot reads and never hosts</b> (qits-889): the pact consumers that
     * are no part of the pipeline. Cloned — they are in the source list — and named nowhere a
     * repository gets created, pushed or replayed. qits-platform-access-monorepo was the third
     * until it had to deploy (qits-3494); phase 1 still reads its binary pin and pacts.
     */
    @Test
    void theReadOnlyRepositoriesAreClonedButNeverHosted() {
        assertThat(PlatformModel.READ_ONLY_REPOS)
                .containsExactly("bootstrap-cli", "landing-app");
        assertThat(ESTATE.sourceRepos()).containsAll(ESTATE.repos())
                .containsAll(PlatformModel.READ_ONLY_REPOS);
        assertThat(ESTATE.repos()).doesNotContainAnyElementsOf(
                PlatformModel.READ_ONLY_REPOS);
        assertThat(PlatformModel.sourceNameOf("qits-landing-app")).isEqualTo("landing-app");
        assertThat(PlatformModel.sourceNameOf("qits-idp-frontend")).isEqualTo("spa-idp");
        assertThat(PlatformModel.sourceNameOf("nowhere-else")).isNull();
        assertThat(ESTATE.sourceRepos()).doesNotContain(PlatformModel.sourceNameOf("qits-nowhere"));
        assertThat(PlatformModel.repo("platform-access-monorepo")).isEqualTo("qits-platform-access-monorepo");
        assertThat(PlatformModel.mavenModule("platform-access-monorepo"))
                .isEqualTo("platform-access-cli-binary");
    }

    /**
     * <b>{@link PlatformModel#DEFERRED_TO_PHASE_4} holds exactly the brief's six satellites, the boot-order library (qits-3) and qits-3320's four, and
     * {@link PlatformModel#NOT_BUILT} the unused entry beside them</b>
     * (qits-889). The two used to be one list; splitting them keeps "phase 4 still wants this"
     * apart from "nobody wants this any more", and neither list may claim an entry of the other.
     */
    @Test
    void deferredToPhaseFourIsExactlyTheSixSatellitesAndNotBuiltTheThreeRetiredEntries() {
        assertThat(PlatformModel.DEFERRED_TO_PHASE_4.keySet()).containsExactlyInAnyOrder(
                "stt", "docs", "observability", "orchestrator-goservice", "landing-app",
                "bootstrap-javalib", "public",
                // qits-3320, qits-3709: deployed by the train, and nothing the boot brings up calls them.
                "egress-goservice", "toggles", "agents", "agents-daemon");
        // qits-maintenance and qits-release left it: the seed builds them (qits-4061).
        assertThat(PlatformModel.NOT_BUILT.keySet()).containsExactlyInAnyOrder(
                "oci-workspace-editor");
        assertThat(PlatformModel.DEFERRED_TO_PHASE_4.keySet())
                .doesNotContainAnyElementsOf(PlatformModel.NOT_BUILT.keySet());
        assertThat(PlatformModel.DEFERRED_TO_PHASE_4.values())
                .allSatisfy(reason -> assertThat(reason).isNotBlank());
        assertThat(PlatformModel.NOT_BUILT.values())
                .allSatisfy(reason -> assertThat(reason).isNotBlank());
    }

    /**
     * <b>The application the boot waits for is the one each repository's deployments.yml names</b>
     * (qits-3320). The train's {@code deploy-<name>} phase waits for the row of
     * {@code application(nameOf(repository))}; a repository whose file says otherwise is a wait for
     * a row the deployer never writes. qits-egress-service, qits-toggles-service and
     * qits-agents-service were three such waits until {@code REPOSITORIES} named them.
     */
    @Test
    void everyDeclaredApplicationIsTheOneTheModelDerives() throws java.io.IOException {
        // The read-only repositories are cloned for their pacts and never deployed by the boot, so
        // the application they declare is no row it waits for: qits-landing-app declares
        // qits-landing. qits-platform-access-monorepo is held like any deploy since qits-3494.
        List<String> readOnly = PlatformModel.READ_ONLY_REPOS.stream().map(PlatformModel::repo).toList();
        Map<String, String> declared = new LinkedHashMap<>();
        try (java.util.stream.Stream<java.nio.file.Path> repos = java.nio.file.Files.list(EstateFixture.DIR)) {
            for (java.nio.file.Path dir : repos.sorted().toList()) {
                java.nio.file.Path file = dir.resolve("files/.config/qits/deployments.yml.fixture");
                if (!java.nio.file.Files.isRegularFile(file)) {
                    continue;
                }
                for (String line : java.nio.file.Files.readAllLines(file)) {
                    java.util.regex.Matcher m =
                            java.util.regex.Pattern.compile("^application:\\s*(\\S+)").matcher(line);
                    if (m.find()) {
                        declared.put(dir.getFileName().toString(), m.group(1));
                    }
                }
            }
        }
        assertThat(declared).as("the fixture's declared applications")
                .containsEntry("qits-platform-access-monorepo", "qits-platform-access-mcp-service")
                .containsEntry("qits-release-service", "qits-release")
                .containsEntry("qits-toggles-service", "qits-toggles")
                .containsEntry("qits-agents-service", "qits-agents");
        declared.forEach((repository, application) -> {
            if (readOnly.contains(repository)) {
                return;
            }
            assertThat(PlatformModel.application(PlatformModel.nameOf(repository)))
                    .as("the application %s's deployments.yml names", repository)
                    .isEqualTo(application);
        });
    }

    /** The train deploys qits-3320/qits-3709 named: toggles and agents drop the role; Go egress keeps plain derivation. */
    @Test
    void egressTogglesAndAgentsDeployAsTheApplicationTheirFilesName() {
        assertThat(PlatformModel.application("egress-goservice")).isEqualTo("qits-egress-goservice");
        assertThat(PlatformModel.repo("egress-goservice")).isEqualTo("qits-egress-goservice");
        assertThat(PlatformModel.application("toggles")).isEqualTo("qits-toggles");
        assertThat(PlatformModel.repo("toggles")).isEqualTo("qits-toggles-service");
        assertThat(PlatformModel.application("agents")).isEqualTo("qits-agents");
        assertThat(PlatformModel.repo("agents")).isEqualTo("qits-agents-service");
        // The daemon keeps the plain derivation, and declares no deployment.
        assertThat(PlatformModel.nameOf("qits-agents-daemon")).isEqualTo("agents-daemon");
        assertThat(ESTATE.deploys()).contains("egress-goservice", "toggles", "agents")
                .doesNotContain("egress", "egress-service", "toggles-service", "agents-service",
                        "agents-daemon");
    }

    /**
     * <b>A cold boot deploys the MCP service</b> (qits-3494). qits-platform-access-monorepo was
     * read-only, so it derived no deploy and the service stayed down. It is a platform repository
     * now: hosted, pushed and deployed by the train, its deploy waiting for the application its
     * deployments.yml spells — and its phase-1 seeds still read from it by its model name.
     */
    @Test
    void theMcpServiceIsDeployedByTheTrainAsTheApplicationItsFileSpells() {
        assertThat(PlatformModel.nameOf("qits-platform-access-monorepo"))
                .isEqualTo("platform-access-monorepo");
        assertThat(PlatformModel.READ_ONLY_REPOS).doesNotContain("platform-access-monorepo");
        assertThat(ESTATE.repos()).contains("platform-access-monorepo");
        assertThat(ESTATE.deploys()).contains("platform-access-monorepo");
        assertThat(PlatformModel.application("platform-access-monorepo"))
                .isEqualTo("qits-platform-access-mcp-service");
        assertThat(PlatformModel.wireAlias("platform-access-monorepo", "dev"))
                .isEqualTo("dev-qits-platform-access-mcp-service");
        // The door and the deployer stay last: the MCP service deploys before both.
        List<String> deploys = ESTATE.deploys();
        assertThat(deploys.indexOf("platform-access-monorepo"))
                .isLessThan(deploys.indexOf("deployments"));
        // Phase 1 still reads the binary pin from it.
        assertThat(PlatformModel.mavenModule("platform-access-monorepo"))
                .isEqualTo("platform-access-cli-binary");
    }

    /**
     * <b>The train's deploy of qits-release-service waits for qits-release</b> (qits-3493), the
     * application its deployments.yml names: under the plain derivation it was release-service, and
     * the wait was for a qits-release-service row the deployer never writes.
     */
    @Test
    void releaseDeploysAsTheApplicationItsFileNames() {
        assertThat(PlatformModel.nameOf("qits-release-service")).isEqualTo("release");
        assertThat(PlatformModel.repo("release")).isEqualTo("qits-release-service");
        assertThat(PlatformModel.application("release")).isEqualTo("qits-release");
        assertThat(PlatformModel.wireAlias("release", "dev")).isEqualTo("dev-qits-release");
        assertThat(ESTATE.deploys()).contains("release").doesNotContain("release-service");
    }
}

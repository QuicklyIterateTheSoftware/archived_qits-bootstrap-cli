package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.phases.SeedPhases;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The seed stack, rendered from a canonical fixture and asked the questions a reader of the file
 * would ask: which services start, under which names, with which stores, credentials and addresses —
 * and, by rendering twice, what changes with the domain and the environment name.
 * <p>
 * <b>There is no second generated file any more.</b> The deployer's per-application extras were a
 * properties file this class cross-checked against the stack; the deployer reads its settings store
 * now (qits-765), and what the bootstrap writes there is {@link DeploymentSettings}, guarded by
 * {@link DeploymentSettingsGuardTest}.
 */
class ComposeTemplateTest {

    private static final String ENV = "prod";
    private static final String DOMAIN = "qits-dev.eu";

    static Map<String, String> tokens() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("ENV_NAME", ENV);
        // The same derivation SeedPhases.tokens fills these from, and it is asked here rather than
        // restated: an alias or a client-id key spelled twice is a plane move that lands in the
        // generated file and not in the test that guards it.
        values.putAll(PlatformModel.modelTokens(ENV, EstateFixture.estate()));
        values.put("COMPOSE_FILE", "docker-compose.qits.yml");
        values.put("PORT", "8080");
        values.put("GIT_HOST_PORT", "8083");
        values.put("PG_PORT", "5433");
        values.put("PG_SUPERUSER_PASSWORD", "0123456789abcdef");
        values.put("PG_DEPLOYMENTS_PASSWORD", "fedcba9876543210");
        values.put("PG_DEPLOYMENTS_EVENTSTREAM_PASSWORD", "1111222233334444");
        values.put("PG_CI_PASSWORD", "aaaabbbbccccdddd");
        values.put("PG_CI_EVENTSTREAM_PASSWORD", "eeeeffff00001111");
        values.put("PG_PLATFORM_IDP_PASSWORD", "2222333344445555");
        values.put("PG_PLATFORM_IDP_EVENTSTREAM_PASSWORD", "4444555566667777");
        values.put("PG_EVENTS_PASSWORD", "bbbbccccddddeeee");
        values.put("PG_ARTIFACTS_PASSWORD", "cafecafecafecafe");
        values.put("PG_ARTIFACTS_EVENTSTREAM_PASSWORD", "efacefacefacefac");
        values.put("PG_PLATFORM_MIRROR_PASSWORD", "1234123412341234");
        values.put("PG_GITHOST_PASSWORD", "5678567856785678");
        values.put("PG_GITHOST_EVENTSTREAM_PASSWORD", "9abc9abc9abc9abc");
        values.put("PG_PROJECTS_PASSWORD", "7777888899990000");
        values.put("PG_EPICS_PASSWORD", "3333444455556666");
        values.put("PG_PROJECTS_EVENTSTREAM_PASSWORD", "abcdabcdabcdabcd");
        values.put("PG_CONTAINERS_PASSWORD", "def0def0def0def0");
        values.put("PG_CONTAINERS_EVENTSTREAM_PASSWORD", "0f0f0f0f0f0f0f0f");
        values.put("PG_CERTIFICATES_PASSWORD", "c4c4c4c4c4c4c4c4");
        values.put("PG_CERTIFICATES_EVENTSTREAM_PASSWORD", "4c4c4c4c4c4c4c4c");
        values.put("PG_SYSTEM_PASSWORD", "5a5a5a5a5a5a5a5a");
        values.put("PG_SYSTEM_EVENTSTREAM_PASSWORD", "a5a5a5a5a5a5a5a5");
        values.put("PG_WORKSPACES_PASSWORD", "c3c3c3c3c3c3c3c3");
        values.put("PG_WORKSPACES_EVENTSTREAM_PASSWORD", "3c3c3c3c3c3c3c3c");
        // The idp derives its own issuer from QITS_DOMAIN now (qits-730); IDP_DIAL is still what
        // every consumer dials.
        values.put("IDP_DIAL", "http://" + ENV + "-qits-idp:8080/idp");
        // The Go git host's storage, as its deployments.yml names it (qits-3155).
        values.put("GITHOST_DATABASE", "qits_githost_goservice");
        values.put("GITHOST_EVENTSTREAM_DATABASE", "qits_githost_goservice_eventstream");
        values.put("GITHOST_VOLUME", "qits-githost-goservice-data");
        values.put("GITHOST_DATA_PATH", "/data");
        // The Go workspaces service's volume (qits-3354).
        values.put("WORKSPACES_VOLUME", "qits-workspaces-goservice-data");
        // The Go registry's volume (qits-3560).
        values.put("ARTIFACTS_VOLUME", "qits-artifacts-goservice-data");
        values.put("PUSH_TOKEN", "local-dev");
        values.put("MACHINE_REQUIRED", "true");
        values.put("DOCKER_GID", "988");
        values.put("DAEMON_SHA", "abc123");
        // The idp's own seed pair: the one credential this program records itself, and the whole
        // of the identity bootstrap the generated stack still carries.
        values.put("BOOTSTRAP_CLIENT_ID", PlatformModel.bootstrapClientId(ENV));
        values.put("BOOTSTRAP_CLIENT_SECRET", "secret-" + PlatformModel.bootstrapClientId(ENV));
        // And the five seed services' own, keyed by the APPLICATION the way the registry is.
        // There is no id beside them: a client id is the wire alias, and ALIAS_<APP> renders it.
        for (String app : PlatformModel.SEED_IDP_CLIENT_APPS) {
            values.put("IDP_CLIENT_SECRET_" + PlatformModel.clientKey(app),
                    "secret-" + PlatformModel.wireAlias(app, ENV));
        }
        // NO BROWSER NAME IS A TOKEN. Six of them were — the door, the login host, the
        // return-host allow-list, the cookie domain, the rp id and the ceremony's origins — and
        // they were the fan-out: six spellings of the ONE stated domain, rendered into the idp's
        // and the edge's configuration where each could go stale on its own. Two did. What the
        // generated files carry now is the domain itself, told to qits-deployments alone, which
        // propagates it as QITS_DOMAIN and lets every service derive its own names.
        //
        // The domain is required, so the canonical fixture carries one, and every fragment is
        // filled.
        values.putAll(DomainTokens.of(DOMAIN));
        return values;
    }

    /** The same values with another domain. */
    static Map<String, String> tokens(String domain) {
        Map<String, String> values = tokens();
        // A domain changes exactly one family of tokens now, and it is the fragment family: there
        // is no second spelling left for it to move.
        values.putAll(DomainTokens.of(domain));
        return values;
    }

    /** The same values again, with names the derived wildcards cannot reach. */
    static Map<String, String> tokens(String domain, List<String> extraSans) {
        Map<String, String> values = tokens(domain);
        values.putAll(DomainTokens.of(domain, "staging", "hostmaster@" + domain,
                "hetzner-token", Optional.empty(), extraSans));
        return values;
    }

    /**
     * One service's own lines, so an assertion about what it does NOT carry means that service.
     * <p>
     * Keyed by the service NAME, which is all a stack file has: {@code container_name} is gone
     * with the move off compose, and the key is the wire alias every peer dials anyway.
     */
    static String serviceBlock(String stack, String service) {
        StringBuilder block = new StringBuilder();
        boolean inside = false;
        for (String line : stack.lines().toList()) {
            if (isServiceKey(line)) {
                if (inside) {
                    break;
                }
                inside = line.equals("  " + service + ":");
            }
            if (inside) {
                block.append(line).append('\n');
            }
        }
        assertThat(block.toString()).as("the block of %s", service).isNotEmpty();
        return block.toString();
    }

    /** Two spaces, a name, a colon and nothing after it. A comment is not one. */
    private static boolean isServiceKey(String line) {
        return line.startsWith("  ") && !line.startsWith("   ") && !line.startsWith("  #")
                && line.endsWith(":");
    }

    /**
     * Every service the stack file starts, and nothing else. The same two-space shape names a
     * network and a volume as well, so the top-level {@code services:} key is what is followed
     * rather than the indentation alone.
     */
    private static List<String> serviceKeys(String stack) {
        List<String> keys = new ArrayList<>();
        boolean inServices = false;
        for (String line : stack.lines().toList()) {
            if (!line.isBlank() && !line.startsWith(" ") && !line.startsWith("#")) {
                inServices = line.equals("services:");
            } else if (inServices && isServiceKey(line)) {
                keys.add(line.strip().substring(0, line.strip().length() - 1));
            }
        }
        return keys;
    }

    /**
     * The stack file's SETTINGS, without the prose. This file explains a retirement where the
     * retired key used to be, so a sweep for a key name that could not tell a comment from a
     * setting would go red on the explanation of why the setting is gone.
     */
    private static List<String> settings(String compose) {
        return compose.lines().filter(line -> !line.strip().startsWith("#")).toList();
    }

    @Test
    void fillsEveryPlaceholderOfTheComposeFile() {
        String compose = ComposeTemplate.compose(tokens());

        // No seed service publishes the boot's HTTP port any more: it was the edge's (qits-3273).
        assertThat(compose).doesNotContain("published: 8080");
        assertThat(compose).doesNotContain("ISSUER");
        assertThat(compose).contains(
                "QITS_IDP_SEED_CLIENT_ID: \"prod-qits-bootstrap\"")
                .contains("QITS_IDP_SEED_CLIENT_SECRET: \"secret-prod-qits-bootstrap\"");
        assertThat(compose).contains("user: \"1001:988\"");
        assertThat(compose).contains("QITS_CI_DAEMON_VERSION_OVERRIDE: \"abc123\"");
        assertThat(compose).doesNotContain("${PORT}");
        assertThat(compose).doesNotContain("${PG_SUPERUSER_PASSWORD}")
                .doesNotContain("${PG_DEPLOYMENTS_PASSWORD}")
                .doesNotContain("${PG_DEPLOYMENTS_EVENTSTREAM_PASSWORD}")
                .doesNotContain("${PG_CI_PASSWORD}")
                .doesNotContain("${PG_CI_EVENTSTREAM_PASSWORD}")
                .doesNotContain("${PG_PLATFORM_IDP_PASSWORD}")
                .doesNotContain("${PG_PLATFORM_IDP_EVENTSTREAM_PASSWORD}")
                .doesNotContain("${PG_EVENTS_PASSWORD}")
                .doesNotContain("${PG_ARTIFACTS_PASSWORD}")
                .doesNotContain("${PG_ARTIFACTS_EVENTSTREAM_PASSWORD}")
                .doesNotContain("${ARTIFACTS_VOLUME}")
                .doesNotContain("${PG_PLATFORM_MIRROR_PASSWORD}")
                .doesNotContain("${PG_GITHOST_PASSWORD}")
                .doesNotContain("${PG_GITHOST_EVENTSTREAM_PASSWORD}")
                .doesNotContain("${PG_PROJECTS_PASSWORD}")
                .doesNotContain("${PG_EPICS_PASSWORD}")
                .doesNotContain("${PG_PROJECTS_EVENTSTREAM_PASSWORD}")
                .doesNotContain("${PG_CONTAINERS_PASSWORD}")
                .doesNotContain("${PG_CONTAINERS_EVENTSTREAM_PASSWORD}");
        assertThat(compose).doesNotContain("${REGISTRY_PORT}").doesNotContain("${MIRROR_PORT}")
                .doesNotContain("${GIT_HOST_PORT}");
        // The domain fragments are filled: a leftover placeholder would reach the file as literal
        // text and compose would refuse it.
        assertThat(compose).doesNotContain("${SEED_TLS_VOLUMES}")
                .doesNotContain("${CERTIFICATES_ACME}")
                .doesNotContain("${REGISTRY_TLS_PORTS}")
                .doesNotContain("${REGISTRY_TLS}")
                .doesNotContain("${REGISTRY_TLS_VOLUME}")
                .doesNotContain("${PG_CERTIFICATES_PASSWORD}")
                .doesNotContain("${PG_CERTIFICATES_EVENTSTREAM_PASSWORD}");
        assertThat(compose).doesNotContain("${ENV_NAME}");
        // The alias family, which replaced a single ENV_KEY the template pasted a repository name
        // after. One left unfilled is an address rendered as text.
        assertThat(compose).doesNotContain("${ALIAS_").doesNotContain("${TIER_ENV_");
        // The credentials, and both families are filled from the run rather than the model.
        assertThat(compose).doesNotContain("${BOOTSTRAP_CLIENT_")
                .doesNotContain("${IDP_CLIENT_SECRET_");
    }

    /**
     * <b>THE IDENTITY THE SEED STACK CARRIES, WHOLE, AND IT IS SIX VALUES.</b> One pair for the idp
     * — the client it seeds its first database service client from — and one triple per seed
     * service, spelled as the resource contract the deployer will inject the same row through.
     * <p>
     * The id in each triple is {@code ${ALIAS_<APP>}} and never a second spelling: a client id IS
     * the wire alias, bare on the platform plane and tier-qualified otherwise, exactly as the
     * deployer's own {@code PdNetworks.alias} derives it.
     * <p>
     * <b>The URL in the triple is NOT that family, and this test is where the two are held apart.</b>
     * The id stays bare for qits-deployments and qits-edge because it names a row in the
     * idp's registry, while the idp's own address is environment-qualified like every other address
     * the platform dials. A change that moved the id with the address would pass a sloppier
     * assertion and mint five clients nobody holds a credential for.
     */
    @Test
    void everySeedServiceIsHandedItsOwnIdpClientAndTheIdpItsSeedPair() {
        String compose = ComposeTemplate.compose(tokens());
        String issuer = "http://" + ENV + "-qits-idp:8080/idp";

        assertThat(serviceBlock(compose, ENV + "-qits-idp"))
                .contains("QITS_IDP_SEED_CLIENT_ID: \"prod-qits-bootstrap\"")
                .contains("QITS_IDP_SEED_CLIENT_SECRET: \"secret-prod-qits-bootstrap\"");

        Map<String, String> byService = new LinkedHashMap<>();
        // The Go qits-projects since qits-3398, under its own application.
        byService.put(ENV + "-qits-projects-goservice", ENV + "-qits-projects-goservice");
        byService.put(ENV + "-qits-ci", ENV + "-qits-ci");
        byService.put(ENV + "-qits-containers", ENV + "-qits-containers");
        byService.put(ENV + "-qits-deployments", ENV + "-qits-deployments");
        // qits-certificates-goservice joined the seed stack with qits-3708 (replacing Java qits-certificates).
        byService.put(ENV + "-qits-certificates-goservice", ENV + "-qits-certificates-goservice");
        // qits-system joined on 2026-10-23 (qits-1547): its targets module commissions every
        // target's credentials with this client.
        byService.put(ENV + "-qits-system", ENV + "-qits-system");
        // qits-workspaces joined on 2026-10-30 (qits-889): its deployments.yml declares
        // idp:client, and every peer call it makes carries a bearer minted from it. The Go
        // service since qits-3354, under its own application.
        byService.put(ENV + "-qits-workspaces-goservice", ENV + "-qits-workspaces-goservice");
        // qits-githost joined with the Go service (qits-3155), which refuses to start without it.
        byService.put(ENV + "-qits-githost-goservice", ENV + "-qits-githost-goservice");
        // The Go registry joined with qits-3560: it refuses to start without it.
        byService.put(ENV + "-qits-artifacts-goservice", ENV + "-qits-artifacts-goservice");
        // The Go event bus joined with qits-3707: it refuses to start without it.
        byService.put(ENV + "-qits-events-goservice", ENV + "-qits-events-goservice");
        byService.forEach((service, client) -> assertThat(serviceBlock(compose, service))
                .as("the idp client of %s", service)
                .contains("QITS_RESOURCE_IDP_URL: " + issuer)
                .contains("QITS_RESOURCE_IDP_CLIENT_ID: " + client)
                .contains("QITS_RESOURCE_IDP_CLIENT_SECRET: \"secret-" + client + "\""));
        // The six are the model's six, so a seventh seed client cannot be added without this list
        // being wrong about it.
        assertThat(PlatformModel.SEED_IDP_CLIENT_APPS.stream()
                .map(app -> PlatformModel.wireAlias(app, ENV)).toList())
                .containsExactlyInAnyOrderElementsOf(byService.values());
    }

    /**
     * <b>No identity survives in the stack, under any spelling, and no switch beside one
     * either.</b> A named oidc client is five env lines of one identity the resource triple already
     * carries, and a per-client idp key is the registry the idp holds in its own store now.
     * qits-ci's client used to ship off and read {@code QUARKUS_OIDC_CLIENT_CLIENT_ENABLED} alone
     * to turn it on; qits-711 made it resource-only and enabled by default, so that line is gone
     * too and no {@code QUARKUS_OIDC_CLIENT_*} spelling may appear anywhere in the stack any more.
     * Read off the KEYS rather than the text: the comments that explain both absences name them.
     */
    @Test
    void theSeedStackNamesNoOidcClientAndNoIdpClientKey() {
        assertThat(ComposeTemplate.compose(tokens()).lines()
                .filter(line -> !line.strip().startsWith("#")))
                .noneMatch(line -> line.contains("QUARKUS_OIDC_CLIENT_")
                        || line.contains("QITS_IDP_CLIENT_"));
    }

    @Test
    void keepsTheWarningAboutUserHomeReadable() {
        // ${user.home} is the failure the comment warns about, not a placeholder to fill.
        assertThat(ComposeTemplate.compose(tokens())).contains("under ${user.home}");
    }

    @Test
    void noGeneratedAddressDialsAnApplicationByItsBareName() {
        String compose = ComposeTemplate.compose(tokens());

        for (String service : EstateFixture.estate().deploys()) {
            String bare = PlatformModel.application(service);
            assertThat(compose.lines()
                    .filter(line -> !line.strip().startsWith("#"))
                    .filter(line -> line.contains("http://" + bare + ":"))
                    .toList())
                    .as("lines dialling %s by its bare name", bare)
                    .isEmpty();
        }
    }

    /**
     * <b>And the qualified address is really there — the positive half, one application at a
     * time.</b> The sweep above would pass on a file that dialled nobody at all; this names the
     * address each one is actually reached at, so a token that silently rendered empty fails here
     * rather than becoming a url with a hole in it.
     * <p>
     * Four are not dialled from these files at all and are absent on purpose:
     * qits-orchestrator and qits-system are reached by a person through the edge,
     * qits-edge is the door rather than a peer behind it, and the idp's own address is
     * asserted beside its issuer in {@link #everySeedServiceIsHandedItsOwnIdpClientAndTheIdpItsSeedPair}.
     */
    @Test
    void everyPlatformServiceIsDialledAtItsQualifiedAddress() {
        String compose = ComposeTemplate.compose(tokens());

        assertThat(compose).contains("QITS_EVENTS_URL: http://" + ENV + "-qits-events-goservice:8080");
        // The edge derives its own upstream host patterns in code now; this program states none of
        // them any more, in either generated file.
        assertThat(compose).doesNotContain("QITS_EDGE_APPS_");
    }

    /**
     * <b>Every platform service in the SEED answers to both of its names, and without this the
     * addresses above would resolve to nothing for the first half of a boot.</b>
     * <p>
     * The seed services are the only thing standing before qits-deployments has deployed anything,
     * so the dual alias the deployer grants does not exist yet. A stack file cannot add an alias to
     * the short {@code networks: [...]} form, so the choice of form IS the choice of whether a
     * second name answers — see {@link PlatformModel#seedNetworks}.
     */
    @Test
    void everySeedServiceAnswersToExactlyItsOwnName() {
        String compose = ComposeTemplate.compose(tokens());

        // A seed service's KEY is already the qualified address every consumer is configured with,
        // so none of them declares that name a second time. What a platform service used to declare
        // was exactly that: its key was the bare name while configuration had already moved to the
        // qualified one, so it answered to both through the seed window. One name now.
        assertThat(PlatformModel.CORE).isNotEmpty();
        for (String name : PlatformModel.CORE) {
            // PlatformModel.SEED_DEPLOY_ONLY has no block in this file at all (qits-certificates,
            // qits-network-access): there is no alias line to find, and serviceBlock refuses an
            // empty one.
            if (PlatformModel.SEED_DEPLOY_ONLY.contains(name)) {
                continue;
            }
            String alias = PlatformModel.wireAlias(name, ENV);
            String block = serviceBlock(compose, alias);
            assertThat(block.lines().map(String::strip).filter(l -> l.equals("- " + alias)).toList())
                    .as("%s declaring its own name as an alias", name)
                    .isEmpty();
        }
        // And no long networks: form is left at all. No seed service is public any more: the
        // edge, the one that was, is retired (qits-3273).
        assertThat(compose).doesNotContain("\n  " + ENV + "-qits-edge:\n");
        assertThat(serviceBlock(compose, ENV + "-qits-certificates-goservice"))
                .contains("qits-net:")
                .contains("qits-private:")
                .contains("- " + ENV + "-qits-certificates");
        assertThat(serviceBlock(compose, ENV + "-qits-ci"))
                .contains("networks: [qits-net, qits-private]");
    }

    /**
     * <b>Every PRIVATE seed service joins qits-private beside qits-net, and the public two do
     * not</b> (qits-2811). The deployer puts a private successor on qits-private alone, so from the
     * first seed deploy a twin on qits-net alone would lose it; on both, the twins still standing
     * and the successors already deployed reach each other through the seed window — the shape of
     * {@code exposure: both} (qits-2819). The seed edge and the database are public, and stay on
     * qits-net alone, where every twin still finds them.
     */
    @Test
    void everyPrivateSeedServiceIsOnBothNetworksAndThePublicOnesOnQitsNetAlone() {
        String compose = ComposeTemplate.compose(tokens());

        for (String name : PlatformModel.CORE) {
            // qits-certificates and qits-network-access have no block in this file at all
            // (PlatformModel.SEED_DEPLOY_ONLY).
            if (PlatformModel.SEED_DEPLOY_ONLY.contains(name)) {
                continue;
            }
            String block = serviceBlock(compose, PlatformModel.wireAlias(name, ENV));
            if (PlatformModel.CERTIFICATES.equals(name)) {
                assertThat(block).as("%s's networks", name)
                        .contains("qits-net:")
                        .contains("qits-private:")
                        .contains("- " + ENV + "-qits-certificates");
                continue;
            }
            List<String> networks = block.lines().map(String::strip)
                    .filter(line -> line.startsWith("networks:")).toList();
            assertThat(networks).as("%s's networks", name).containsExactly(
                    PlatformModel.privateExposure(name)
                            ? "networks: [qits-net, qits-private]" : "networks: [qits-net]");
        }
        assertThat(serviceBlock(compose, ENV + "-qits-oci-postgresql"))
                .contains("networks: [qits-net]").doesNotContain("qits-private]");
        assertThat(serviceBlock(compose, ENV + "-qits-deployments"))
                .contains("networks: [qits-net, qits-private]");
        // The private postgres (qits-3210) is on qits-private ALONE: no private server sits on
        // qits-net (owner ruling 2026-11-13).
        assertThat(serviceBlock(compose, ENV + "-qits-oci-postgresql-private").lines()
                .map(String::strip).filter(line -> line.startsWith("networks:")).toList())
                .containsExactly("networks: [qits-private]");
    }

    /**
     * <b>The private postgres is a seed stack service</b> (qits-3210): qits-database-oci's
     * {@code variants: private} application, from the same image, with its own cluster on the
     * volume the deployer derives for it and the same superuser as the public server. The deployer
     * finds a server through the swarm service under its alias, so without this block the first
     * private seed deploy has no server to provision on.
     */
    @Test
    void thePrivatePostgresIsASeedServiceOnItsOwnVolume() {
        String compose = ComposeTemplate.compose(tokens());
        String block = serviceBlock(compose, ENV + "-qits-oci-postgresql-private");

        assertThat(block).contains("image: qits/oci-postgresql:latest")
                .contains("POSTGRES_PASSWORD: \"0123456789abcdef\"")
                .contains("- qits-oci-postgresql-private-data:/var/lib/postgresql\n")
                .contains("pg_isready -U postgres")
                .doesNotContain("ports:")
                .doesNotContain("- qits-oci-postgresql-data:");
        assertThat(compose).contains("  qits-oci-postgresql-private-data:\n"
                + "    name: qits-oci-postgresql-private-data\n");
    }

    /**
     * <b>Every private seed service dials its databases on the private server, and the edge on
     * the public one</b> (qits-3210) — the deployer's DatabaseServer.forExposure, so the seed deploy
     * finds the database where the rule puts it and plans no move.
     */
    @Test
    void everySeedDatabaseIsDialledOnTheServerItsApplicationBelongsOn() {
        String compose = ComposeTemplate.compose(tokens());

        for (String name : PlatformModel.CORE) {
            if (PlatformModel.SEED_DEPLOY_ONLY.contains(name) || name.equals("oci-postgresql")) {
                continue;
            }
            List<String> hosts = serviceBlock(compose, PlatformModel.wireAlias(name, ENV)).lines()
                    .map(String::strip)
                    .filter(line -> line.startsWith("QITS_RESOURCE_") && line.contains("_URL: jdbc:"))
                    .map(line -> line.substring(line.indexOf("//") + 2, line.lastIndexOf(':')))
                    .distinct().toList();
            assertThat(hosts).as("the postgres %s dials", name).containsExactly(
                    PlatformModel.privateExposure(name)
                            ? ENV + "-qits-oci-postgresql-private" : ENV + "-qits-oci-postgresql");
        }
        // A placement seed-postgres decided otherwise — a database an earlier boot left on the
        // public server — reaches the file through the same token.
        Map<String, String> kept = new LinkedHashMap<>(tokens());
        kept.put("PG_HOST_IDP", ENV + "-qits-oci-postgresql");
        assertThat(serviceBlock(ComposeTemplate.compose(kept), ENV + "-qits-idp"))
                .contains("jdbc:postgresql://" + ENV + "-qits-oci-postgresql:5432/qits_platform_idp")
                .doesNotContain("-private:5432");
    }

    @Test
    void everySeedServiceIsInTheStackUnderTheNameItsPeersDial() {
        String compose = ComposeTemplate.compose(tokens());

        // The service KEY is the name now: a stack ignores container_name, and what a peer
        // resolves is the service — under qits_<alias> and under the bare alias both.
        // PlatformModel.SEED_DEPLOY_ONLY are CORE's exceptions (qits-certificates, qits-2645;
        // qits-network-access, qits-2830): neither has a hand-started container for the deployer
        // to adopt, so there is nothing here to look for.
        for (String name : PlatformModel.SEED_STACK) {
            if (PlatformModel.SEED_DEPLOY_ONLY.contains(name)) {
                continue;
            }
            assertThat(compose).contains("\n  " + PlatformModel.wireAlias(name, ENV) + ":\n");
        }
        // THE SEED IS EXACTLY CORE LESS SEED_DEPLOY_ONLY, and the negative half is the rule rather
        // than a list of names. qits-orchestrator, qits-maintenance and qits-system are
        // deployed through the pipeline like every other ordinary application: nothing calls them
        // during the seed window, so nothing waits on them — and a seed block for one of them
        // would be a service standing beside its own deployed container, which no `depends_on`
        // and no rerun ever recovers from.
        // The private postgres (qits-3210) is SEED_STACK's one addition to CORE.
        assertThat(serviceKeys(compose)).containsExactlyInAnyOrderElementsOf(
                PlatformModel.SEED_STACK.stream()
                        .filter(name -> !PlatformModel.SEED_DEPLOY_ONLY.contains(name))
                        .map(name -> PlatformModel.wireAlias(name, ENV))
                        .toList());
        // One component replaced both: neither ancestor is in the seed any more.
        assertThat(compose).doesNotContain("\n  qits-cd:\n")
                .doesNotContain("\n  qits-serviceregistry:\n");
        // And no seed carries a pre-rename name, which nothing would resolve.
        assertThat(compose).doesNotContain("\n  qits-idp:\n")
                .doesNotContain("\n  qits-platform-deployments:\n")
                // The byte-plane split retired this one: the store is an environment service, so a
                // seed under the bare name is a service nothing on this platform dials.
                .doesNotContain("\n  qits-platform-artifacts:\n");
    }

    /**
     * <b>A project slug sits where the edge reads a tier AND where it reads an app, so both are
     * reserved.</b> Position 1 of {@code <app>.<project>.<env>.<domain>} is the label
     * {@code <app>.<env>.<domain>} spells its environment at, and the edge asks "is this an
     * environment" before it asks "is this a project" — a project called after this platform's
     * environment would be read as that environment, over an apex that is not the apex. Position 0
     * is the app label, matched before any project is read, so a project called {@code registry}
     * simply never reaches its own name.
     */
    @Test
    void qitsProjectsIsToldWhichSlugsAreReserved() {
        String reserved = PlatformModel.reservedSlugs(ENV, EstateFixture.estate().deploys());
        String projects = serviceBlock(ComposeTemplate.compose(tokens()),
                ENV + "-qits-projects-goservice");

        assertThat(reserved).startsWith(ENV + ",").contains(",registry,").contains(",githost,");
        assertThat(projects).contains("QITS_PROJECTS_RESERVED_SLUGS: " + reserved);
    }

    /**
     * <b>The extra SANs reach the seed qits-certificates as one generic key</b> (qits-3273) — and
     * the deployed one as the same key in the deployer's settings (see {@link DeploymentSettings}).
     * It derives the wildcards itself, so this key is for a name at some other shape.
     */
    @Test
    void theExtraSansReachQitsCertificatesAsAdditionalCertificateNames() {
        Map<String, String> values = tokens(DOMAIN,
                List.of("status.support." + DOMAIN, "legacy.acme." + DOMAIN));
        String certificates = serviceBlock(ComposeTemplate.compose(values),
                ENV + "-qits-certificates-goservice");

        assertThat(certificates).contains("QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES: status.support."
                + DOMAIN + ",legacy.acme." + DOMAIN);
    }

    /**
     * No extra names spells no key at all. An empty list and an absent one are the same answer, and
     * a key holding nothing is a line for the next reader to wonder about.
     */
    @Test
    void noExtraSansSpellsNoKey() {
        assertThat(ComposeTemplate.compose(tokens(DOMAIN)))
                .doesNotContain("ADDITIONAL_NAMES");
    }

    /**
     * <b>qits-certificates is the seed stack's writer and the registry serves what it writes</b>
     * (qits-3273): the CA on the deployer's own volume name, the export on the seed TLS volume
     * (read-write for the writer, read-only for the registry), and the gate's idp by its alias.
     */
    @Test
    void theSeedRegistryServesWhatQitsCertificatesWrites() {
        String compose = ComposeTemplate.compose(tokens());
        String certificates = serviceBlock(compose, ENV + "-qits-certificates-goservice");
        String artifacts = serviceBlock(compose, ENV + "-qits-artifacts-goservice");

        assertThat(certificates).contains("image: qits/certificates-goservice:latest")
                .contains("QITS_CERTIFICATES_ACME_WRITER: \"true\"")
                .contains("QITS_CERTIFICATES_ACME_EXPORT_DIR: /work/seed-tls")
                .contains("- qits-certificates-seed-tls:/work/seed-tls\n")
                .contains("QITS_RESOURCE_DB_URL: jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_certificates_goservice")
                .contains("QITS_RESOURCE_IDP_URL: ");
        // The Go registry (qits-3560) finds its idp through the resource triple, by its alias.
        assertThat(artifacts).contains("- qits-certificates-seed-tls:/run/qits/seed-tls:ro")
                .contains("QITS_TLS_CERT_FILE: /run/qits/seed-tls/current/tls.crt")
                .contains("QITS_SERVED_HOSTS: registry.qits.")
                .contains("QITS_RESOURCE_IDP_URL: http://" + ENV + "-qits-idp:8080/idp");
        assertThat(compose).contains("\n  qits-certificates-ca:\n    name: qits-certificates-ca\n")
                .contains("\n  qits-certificates-seed-tls:\n    name: qits-certificates-seed-tls\n");
    }

    /**
     * <b>The byte plane publishes nothing but the registry's 443.</b> Three host ports went with
     * unify-ingress. Since qits-3273 the seed registry serves registry.qits.<domain> on 443 itself,
     * with direct ingress (every method gated), until its seed deploy removes it; nothing else of
     * the byte plane publishes, and no plain port does.
     */
    @Test
    void theByteplanePublishesNoHostPortAnywhere() {
        String compose = ComposeTemplate.compose(tokens());

        for (String service : List.of(ENV + "-qits-mirror", ENV + "-qits-githost-goservice")) {
            assertThat(serviceBlock(compose, service)).as("ports of %s", service)
                    .doesNotContain("ports:");
        }
        String artifacts = serviceBlock(compose, ENV + "-qits-artifacts-goservice");
        assertThat(artifacts).contains("ports:").contains("published: 443")
                .contains("QITS_TLS_CERT_FILE: ").doesNotContain("published: 8080");
        assertThat(compose).doesNotContain("published: 8081")
                .doesNotContain("published: 8082")
                .doesNotContain("published: 8083");
    }

    /**
     * <b>The deployer and the bus carry a tier in their IDENTITY as well as their ADDRESS now, and
     * this is where the halves that used to be held apart came back together.</b>
     * <p>
     * Both moved to the platform plane on 2026-08-17, and the retirement ran from the address side
     * first: a platform service was given the {@code <env>-<app>} alias BESIDE its bare name, so
     * both spellings resolved and a dialer could move without an estate-wide flag day. What stayed
     * bare through that window was the pair of things compared rather than resolved — the seed
     * stack's service key and the idp client id, which name a row every deployed peer already holds
     * a credential for. Qualifying those mid-window would not have renamed a client, it would have
     * minted a second one beside the live row: the silent-401 class.
     * <p>
     * The window is closed. The bare alias resolves nowhere, so keeping an identity on it bought
     * nothing and cost a seed service that answered to a name no consumer was configured with.
     */
    @Test
    void theDeployerAndTheBusCarryTheTierInIdentityAndAddressAlike() {
        String compose = ComposeTemplate.compose(tokens());

        // The seed service key IS the qualified address, and it is also the client id.
        assertThat(compose).contains("\n  " + ENV + "-qits-deployments:\n")
                .contains("\n  " + ENV + "-qits-events-goservice:\n");
        assertThat(compose).doesNotContain("\n  qits-deployments:\n")
                .doesNotContain("\n  qits-events:\n")
                .doesNotContain("\n  " + ENV + "-qits-events:\n");
        // So neither declares an alias beside it. The long networks: form existed to make the
        // qualified name resolve during the seed window, before any deployer could grant it.
        assertThat(serviceBlock(compose, ENV + "-qits-deployments"))
                .contains("networks: [qits-net, qits-private]");
        assertThat(serviceBlock(compose, ENV + "-qits-events-goservice"))
                .contains("networks: [qits-net, qits-private]");
        // And its idp client id is the same alias, on the seed stack where the credential is
        // spelled at all. The deployer's settings spell no identity for anybody.
        assertThat(ComposeTemplateTest.serviceBlock(compose, ENV + "-qits-deployments"))
                .contains("QITS_RESOURCE_IDP_CLIENT_ID: " + ENV + "-qits-deployments");
    }

    /**
     * <b>THE DEPLOYER IS TOLD WHICH TIER IT BELONGS TO, and it is the one that was not.</b>
     * <p>
     * This is the inverse of the assertion it replaces, and the inversion is the fix. The deployer
     * records a resource row per application under the environment this variable names,
     * {@code orElse(null)}. While there was a platform plane its own rows were keyed by that null —
     * which the unique index treats as ONE value however many applications share it — so handing it
     * a tier recorded rows its own first self-deploy would not find: it took the reconcile arm and
     * rotated the database passwords this bootstrap had issued, mid-boot. Withholding the line was
     * the guard.
     * <p>
     * There is no platform target left for a row to be keyed null under, so the guard has nothing
     * to protect and withholding the line is now the dangerous half: an application with no tier IS
     * the null-keyed case.
     * <p>
     * <b>Scoped to the seed deployer on purpose.</b> Every deployed application learns its tier
     * from the deployer at deploy time rather than from a line in this file.
     */
    @Test
    void theDeployerIsToldWhichTierItBelongsTo() {
        String compose = ComposeTemplate.compose(tokens());
        assertThat(serviceBlock(compose, ENV + "-qits-deployments"))
                .contains("QITS_ENVIRONMENT: " + ENV);
        // THE FRAGMENT IS NEVER EMPTY NOW, and the deployer is the proof: it was the one
        // application whose TIER_ENV rendered "" — the guard against a null-keyed resource row —
        // and there is no plane left for such a row to hang off.
        assertThat(PlatformModel.modelTokens(ENV, EstateFixture.estate()).get("TIER_ENV_DEPLOYMENTS"))
                .endsWith("      QITS_ENVIRONMENT: prod");
        assertThat(PlatformModel.modelTokens(ENV, EstateFixture.estate()).get("TIER_ENV_CI"))
                .endsWith("      QITS_ENVIRONMENT: prod");
        // No fragment leaves a blank line or an orphan comment where it renders.
        assertThat(compose).doesNotContain("\n\n\n");
    }

    @Test
    void theDeployerCarriesItsDatabaseItsConfigVolumeAndTheSocket() {
        String compose = ComposeTemplate.compose(tokens());
        String block = serviceBlock(compose, ENV + "-qits-deployments");

        assertThat(compose).contains("image: qits/deployments:latest");
        // Adopter #1 of the generic resource contract: its own store arrives as the same triple it
        // hands every application that declares one.
        assertThat(block).contains("QITS_RESOURCE_DB_URL: "
                + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_deployments");
        assertThat(block).contains("QITS_RESOURCE_DB_USERNAME: qits_deployments");
        assertThat(block).contains("QITS_RESOURCE_DB_PASSWORD: \"fedcba9876543210\"");
        // Two stores, two Flyway lineages: its own, and the outbox of the eventstream library it
        // joined on 2026-08-10. Compose starts it before any deployer exists to inject either.
        assertThat(block).contains("QITS_RESOURCE_EVENTSTREAM_URL: jdbc:postgresql://"
                        + "prod-qits-oci-postgresql-private:5432/qits_deployments_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_USERNAME: qits_deployments_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_PASSWORD: \"1111222233334444\"");
        // The bus, at its wire alias — bare since the bus moved plane, and stated anyway because
        // this service SUBSCRIBES: a BuildSuccessful never received deploys nothing.
        assertThat(block).contains("QITS_EVENTS_URL: http://prod-qits-events-goservice:8080");
        // AND ITS TIER, which this block deliberately withheld while the deployer was on the
        // platform plane: its resource rows were keyed by the absence of it. See
        // theDeployerIsToldWhichTierItBelongsTo for why the absence stopped being a guard.
        assertThat(block).contains("QITS_ENVIRONMENT: " + ENV);
        // What makes it a provisioner rather than only a consumer.
        assertThat(block).contains("QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD: "
                + "\"0123456789abcdef\"");
        // The H2 file store and the volume that held it are gone together.
        assertThat(block).doesNotContain("QUARKUS_DATASOURCE_PLATFORMDEPLOYMENTS_JDBC_URL");
        assertThat(block).doesNotContain("- qits-deployments-data:/data");
        assertThat(compose).doesNotContain("qits-deployments-data:\n");
        // The config volume and its DOCKER_CONFIG mount are gone (qits-2266): the deployer writes
        // its own docker config.json under /tmp/qits-docker from its idp client at boot.
        assertThat(block).doesNotContain("qits-deployments-config")
                .doesNotContain("/work/config")
                .doesNotContain("DOCKER_CONFIG");
        assertThat(block).contains("- /var/run/docker.sock:/var/run/docker.sock");
        // Machine auth inbound only: it validates a bearer and mints none, so no oidc-client.
        assertThat(block).contains("QITS_AUTH_MACHINE_REQUIRED: \"true\"")
                .contains("QUARKUS_OIDC_AUTH_SERVER_URL: http://prod-qits-idp:8080/idp")
                .doesNotContain("QUARKUS_OIDC_CLIENT_CLIENT_ENABLED");
    }

    /**
     * <b>NO SERVICE IS TOLD WHICH AUDIENCE TO VALIDATE ANY MORE, and that is one line per service
     * removed rather than a gate weakened.</b> Every image ships
     * {@code quarkus.oidc.token.audience=qits-platform} as one literal name, and the idp puts that
     * name on every token it mints, so a bearer is accepted without the stack file naming an audience.
     * There is no per-service name left for an env line to say.
     * <p>
     * What stays is the GATE — whether a bearer is demanded at all — and the ISSUER,
     * which is one address per platform rather than one per service.
     */
    @Test
    void noServiceIsToldAnAudienceAndEachCarriesTheGateAndTheIssuer() {
        String compose = ComposeTemplate.compose(tokens());

        // The KEYS rather than the text: the comments that explain the absence name the variable,
        // and a comment is not a setting.
        assertThat(compose.lines().filter(line -> !line.strip().startsWith("#")))
                .noneMatch(line -> line.contains("QITS_AUTH_MACHINE_AUDIENCE"));

        assertThat(serviceBlock(compose, ENV + "-qits-ci"))
                .contains("QITS_AUTH_MACHINE_REQUIRED: \"true\"")
                .contains("QUARKUS_OIDC_AUTH_SERVER_URL: http://prod-qits-idp:8080/idp");
    }

    /**
     * <b>The seed deployer is pointed at no configuration service</b>: qits-configuration is retired
     * (qits-1396), and the deployer reads its own settings store. A seed deployer holding the old
     * url would refuse every deployment it could not resolve through a service nobody deploys.
     */
    @Test
    void theSeedDeployerIsPointedAtNoConfigurationService() {
        String compose = ComposeTemplate.compose(tokens());

        assertThat(serviceBlock(compose, ENV + "-qits-deployments"))
                .doesNotContain("QITS_PLATFORM_DEPLOYMENTS_EXTRAS_URL")
                .doesNotContain("QUARKUS_OIDC_CLIENT_CONFIGURATION_");
    }

    /**
     * <b>THE BYTE PLANE, in the seed stack.</b> Three services where there was one, each with its
     * own store and none with a door of its own — the edge is the door for all three — and the split
     * runs through every client's configuration, which is what the rest of this class checks one
     * consumer at a time.
     * <p>
     * All three stores are a DATABASE now, so all three services are pinned to the same shape: no
     * {@code volumes:} key and no blobs directory anywhere. The negative is asserted per service
     * rather than once over the file, because a mount that came back would come back under one name.
     */
    @Test
    void theByteplaneIsThreeServicesWithThreeStoresAndThreeDoors() {
        String compose = ComposeTemplate.compose(tokens());
        String artifacts = serviceBlock(compose, ENV + "-qits-artifacts-goservice");
        String mirror = serviceBlock(compose, ENV + "-qits-mirror");
        String githost = serviceBlock(compose, ENV + "-qits-githost-goservice");

        // The hosted store: the Go registry since qits-3560. Its seed twin serves 443 itself
        // (qits-3273). Its database holds metadata, the eventstream library has its own, and the
        // bytes are files on the volume its successor mounts too, beside the seed TLS volume.
        assertThat(compose).contains("image: qits/artifacts-goservice:latest")
                .doesNotContain("image: qits/artifacts:latest");
        assertThat(artifacts).contains("published: 443")
                .contains("QITS_RESOURCE_DB_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_artifacts_goservice")
                .contains("QITS_RESOURCE_DB_USERNAME: qits_artifacts_goservice")
                .contains("QITS_RESOURCE_DB_PASSWORD: \"cafecafecafecafe\"")
                .contains("QITS_RESOURCE_EVENTSTREAM_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_artifacts_goservice_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_PASSWORD: \"efacefacefacefac\"")
                // Nothing to copy from on a fresh platform.
                .contains("QITS_ARTIFACTS_JAVA_ORIGIN: \"off\"")
                .contains("QITS_EVENTS_URL: http://prod-qits-events-goservice:8080")
                .contains("QITS_ENVIRONMENT: prod")
                .doesNotContain("QUARKUS_DATASOURCE_ARTIFACTS_JDBC_URL")
                .doesNotContain("QITS_ARTIFACTS_BLOBS_DIR")
                .contains("volumes:\n      - qits-artifacts-goservice-data:/data\n"
                        + "      - qits-certificates-seed-tls:/run/qits/seed-tls:ro\n")
                // The git host left, and every knob it owned left with it.
                .doesNotContain("QITS_REPOSITORIES_GIT_")
                .doesNotContain("QITS_CI_INTAKE_URL");

        // The caches: a platform service with its own database, reached at mirror.<env>.localhost
        // through the edge — and the cached bytes are rows in that same database, so this container
        // is stateless too.
        assertThat(compose).contains("image: qits/mirror:latest");
        assertThat(mirror).doesNotContain("ports:")
                .contains("QITS_RESOURCE_DB_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_platform_mirror")
                .contains("QITS_RESOURCE_DB_PASSWORD: \"1234123412341234\"")
                .doesNotContain("QITS_ARTIFACTS_BLOBS_DIR")
                .doesNotContain("volumes:");

        // The git host: two databases, because the outbox is a lineage of its own, and the
        // repositories on a volume — the Go service keeps them as bare repositories on disk
        // (qits-3155), on the volume its successor mounts too.
        assertThat(compose).contains("image: qits/githost-goservice:latest");
        assertThat(githost).doesNotContain("ports:")
                .contains("QITS_RESOURCE_DB_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_githost_goservice")
                .contains("QITS_RESOURCE_EVENTSTREAM_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_githost_goservice_eventstream")
                .doesNotContain("QITS_ARTIFACTS_BLOBS_DIR")
                .contains("QITS_GITHOST_DATA_DIR: /data")
                .contains("- qits-githost-goservice-data:/data")
                // A push is a durable event now, not an HTTP call to two consumers.
                .contains("QITS_EVENTS_URL: http://prod-qits-events-goservice:8080")
                .doesNotContain("QITS_CI_INTAKE_URL")
                // The git host keeps the name table itself now; no variable spells a resolver.
                .doesNotContain("QITS_PROJECTS_")
                .contains("QITS_REPOSITORIES_GIT_PUSH_TOKEN: \"local-dev\"")
                .contains("QITS_REPOSITORIES_GIT_PROTECT_DEFAULT_BRANCH: \"true\"");
    }

    /**
     * <b>The step container's limits are qits-ci's own, and nothing in the stack file sizes the
     * runner.</b> How many builds run at once is the {@code localhost} runner's slot count, which
     * the {@code runner-localhost} phase takes from {@link TargetSlots} when it declares the row
     * — a number that has to be right on this host cannot live in a template.
     */
    @Test
    void theStepLimitsAreCisAndNoFileSizesTheRunner() {
        assertThat(ComposeTemplate.compose(tokens())).doesNotContain("QITS_CI_RUNNER_SLOTS");
    }

    /**
     * <b>qits-ci carries none of the retired in-process executor's keys.</b> qits-443
     * deleted the executor; qits-ci reads no such thing and never calls qits-containers.
     */
    @Test
    void ciCarriesNoRetiredExecutorKeys() {
        String ci = serviceBlock(ComposeTemplate.compose(tokens()), ENV + "-qits-ci");
        assertThat(ci).doesNotContain("QITS_CONTAINERS_URL:")
                .doesNotContain("QITS_CI_CONCURRENT_BUILDS:")
                .doesNotContain("QITS_CI_IN_PROCESS_EXECUTOR_ENABLED:");
    }

    /**
     * <b>Hosted content is this tier's qits-artifacts</b>: ci reaches the hosted Maven repository on
     * qits-net (HttpImagePins), and every other root a step container used to be handed here is
     * retired with the internal step-address plane (qits-515).
     */
    @Test
    void hostedContentIsTheStore() {
        String ci = serviceBlock(ComposeTemplate.compose(tokens()), ENV + "-qits-ci");

        assertThat(ci).contains("QITS_ARTIFACTS_MAVEN_REGISTRY_URL: http://prod-qits-artifacts-goservice:8080"
                        + "/artifacts/maven/maven")
                .doesNotContain("QITS_ARTIFACTS_NPM_HOSTED_URL")
                .doesNotContain("QITS_ARTIFACTS_DOCS_URL")
                .doesNotContain("QITS_ARTIFACTS_NPM_PROXY_URL");
    }

    /**
     * <b>ci HOLDS NO STATIC REGISTRY CREDENTIAL.</b> The pair this generator
     * carried for half a day lent the store's own client to every publish step, so one leaked step
     * secret was the identity that may write to every registry on the platform. ci commissions a
     * credential from the idp for the run instead, with its own client id and secret, and nothing
     * takes the pair's place here.
     */
    @Test
    void noStaticRegistryCredentialReachesCi() {
        String compose = ComposeTemplate.compose(tokens());

        assertThat(compose).doesNotContain("QITS_CI_REGISTRY_AUTH_CLIENT_ID")
                .doesNotContain("QITS_CI_REGISTRY_AUTH_CLIENT_SECRET");
        // And the store's own credential stays in the store's block: the Go registry is a seed
        // client since qits-3560, and ci's block never carries its secret.
        assertThat(serviceBlock(compose, ENV + "-qits-ci"))
                .doesNotContain("secret-prod-qits-artifacts");
    }

    /**
     * <b>THE TWO PULLERS HOLD A CREDENTIAL, and each holds its OWN.</b> The deployer and the
     * container orchestrator both shell {@code docker pull}, and since the flip a pull is
     * authenticated with a client id and a secret out of a config.json. A borrowed identity would
     * make a refused pull unattributable, so each is handed its own — as the resource triple, on
     * its own seed block, and nowhere in the deployer's settings: the deployer injects the same
     * registry row into every successor.
     */
    @Test
    void thePullersAreHandedTheirOwnCredentialOnTheSeed() {
        String compose = ComposeTemplate.compose(tokens());

        assertThat(serviceBlock(compose, ENV + "-qits-deployments"))
                .contains("QITS_RESOURCE_IDP_CLIENT_ID: " + ENV + "-qits-deployments")
                .contains("QITS_RESOURCE_IDP_CLIENT_SECRET: \"secret-" + ENV + "-qits-deployments\"");
        assertThat(serviceBlock(compose, ENV + "-qits-containers"))
                .contains("QITS_RESOURCE_IDP_CLIENT_ID: prod-qits-containers")
                .contains("QITS_RESOURCE_IDP_CLIENT_SECRET: \"secret-prod-qits-containers\"");
    }

    /**
     * <b>NOT ONE COMPOSED HOSTNAME IS HANDED TO A SERVICE, and this is the assertion that says
     * so.</b> These seven keys were the fan-out: the edge's canonical origin and return-host list,
     * the idp's canonical origin, return-host list and cookie domain, its rp id and its ceremony
     * origins — seven spellings of the ONE stated domain, composed here and written into two generated files
     * where each could go stale on its own. The edge's list and the idp's did exactly that, and
     * sign-in broke on the live platform.
     * <p>
     * The comments are excluded rather than the keys quoted loosely: this file still EXPLAINS the
     * retirement at each site, and a test that could not tell a paragraph from a setting would go
     * red on the explanation.
     */
    @Test
    void noServiceIsHandedAHostnameComposedFromTheDomain() {
        List<String> retired = List.of(
                "QITS_EDGE_SESSIONS_CANONICAL_ORIGIN", "QITS_EDGE_SESSIONS_BROWSER_HOSTS",
                "QITS_IDP_BROWSER_SSO_CANONICAL_ORIGIN", "QITS_IDP_BROWSER_SSO_BROWSER_HOSTS",
                "QITS_IDP_BROWSER_SSO_COOKIE_DOMAIN",
                "QITS_IDP_WEBAUTHN_RP_ID", "QITS_IDP_WEBAUTHN_ORIGINS",
                // The edge's ACME domain went with them: it is the stated domain a second time,
                // and the edge reads the one QITS_DOMAIN the deployer injects.
                "QITS_EDGE_ACME_DOMAIN");
        Map<String, String> values = tokens();
        assertThat(settings(ComposeTemplate.compose(values)))
                .noneMatch(line -> retired.stream().anyMatch(line::contains));
    }

    /**
     * <b>ONE VARIABLE, TWO WRITERS — and the seed stack is the half this file owns.</b>
     * qits-deployments writes {@code QITS_DOMAIN} into every container IT deploys. The seed stack is
     * where qits-deployments is not the deployer, this program is, so every seed service the
     * bootstrap starts is told by the bootstrap.
     * <p>
     * <b>The seed edge is the provable break and the reason this is a sweep rather than a line.</b>
     * {@code qits.edge.domain} defaults to {@code localhost}, so a seed edge told nothing does not
     * fail loudly — it believes the domain is {@code localhost}, reads every name it serves one tier
     * out and orders a certificate for nothing. The seed idp has the same default. Asserting the
     * SWEEP rather than those two is the point: a service that starts deriving from the domain
     * tomorrow must need no edit here, which is exactly why the deployer writes it for every
     * container too.
     * <p>
     * <b>The upstream postgres is the one exclusion, and it is not a special case</b> — it is not a
     * qits application, which is the same reason it carries no observability url and no tier.
     */
    @Test
    void everySeedServiceIsToldTheDomainTheBootstrapStartsItWith() {
        String domain = ComposeTemplate.compose(tokens(DOMAIN));

        // THE SWEEP: every seed service the file starts, discovered rather than listed, minus the
        // upstream postgres. A hand-picked pair would still pass while the next reader of the
        // domain silently got nothing.
        List<String> qitsServices = serviceKeys(domain).stream()
                .filter(service -> !service.endsWith("-qits-oci-postgresql")
                        && !service.endsWith("-qits-oci-postgresql-private"))
                .toList();
        assertThat(qitsServices).isNotEmpty();
        for (String service : qitsServices) {
            assertThat(serviceBlock(domain, service))
                    .as("seed service %s is told the domain", service)
                    .contains("QITS_DOMAIN: " + DOMAIN);
        }
        // Exactly one line per service and not one more, so a stray second copy is a failure.
        assertThat(settings(domain).stream().filter(line -> line.contains("QITS_DOMAIN: ")).toList())
                .hasSameSizeAs(qitsServices);
        // qits-certificates and the idp by name as well: both derive names from it, and a sweep
        // that silently covered neither would still pass the count above.
        assertThat(serviceBlock(domain, ENV + "-qits-certificates-goservice")).contains("QITS_DOMAIN: " + DOMAIN);
        assertThat(serviceBlock(domain, ENV + "-qits-idp")).contains("QITS_DOMAIN: " + DOMAIN);
        // And NOT the upstream postgres image, which is no qits application.
        assertThat(serviceBlock(domain, ENV + "-qits-oci-postgresql"))
                .doesNotContain("QITS_DOMAIN");
    }

    /**
     * <b>NEITHER PULLER IS GIVEN A DOCKER CONFIG VOLUME ANY MORE</b> (qits-2266). Each of the
     * three pullers — the deployer, the orchestrator, qits-system — writes its own
     * {@code config.json} under {@code /tmp/qits-docker} at boot, from the
     * {@code QITS_RESOURCE_IDP_CLIENT_ID}/{@code _SECRET} pair the seed stack already hands it, so
     * there is no {@code DOCKER_CONFIG} line, no {@code qits-*-config} mount and no such volume
     * declared at all.
     */
    @Test
    void noPullerIsGivenADockerConfigVolume() {
        String compose = ComposeTemplate.compose(tokens());
        String deployer = serviceBlock(compose, ENV + "-qits-deployments");
        String containers = serviceBlock(compose, ENV + "-qits-containers");
        String system = serviceBlock(compose, ENV + "-qits-system");

        assertThat(deployer).doesNotContain("DOCKER_CONFIG")
                .doesNotContain("qits-deployments-config");
        // The socket stays: it is the whole component.
        assertThat(containers).doesNotContain("DOCKER_CONFIG")
                .doesNotContain("qits-containers-config")
                .contains("- /var/run/docker.sock:/var/run/docker.sock");
        assertThat(system).doesNotContain("DOCKER_CONFIG")
                .doesNotContain("qits-system-config");
        // No volume declaration for any of the three, anywhere in the file.
        assertThat(compose).doesNotContain("qits-deployments-config:")
                .doesNotContain("qits-containers-config:")
                .doesNotContain("qits-system-config:")
                .doesNotContain("/work/config");
    }

    /**
     * <b>THE LANDING PAGE STAYS BEHIND THE LOGIN WALL, by the owner's decision on ticket
     * qits-374.</b> An earlier change carved out an anonymous-read exemption for it; that decision
     * was reversed, so {@code QITS_EDGE_AUTH_ANONYMOUS_READ_APPS} is gone from the seed stack, and
     * the deployer's settings carry it nowhere. No key means no list means every name this edge serves needs a
     * bearer on every method, reads included — the byte plane stays closed exactly as before, and
     * now so does the landing page.
     * <p>
     * <b>This test is what stops either being reopened by an edit to the template.</b> It asserts
     * the key is ABSENT from the stack file — not merely that its value is not {@code landing},
     * {@code registry} or {@code mirror}, but that the key does not appear at all — asked of the
     * KEY lines rather than of the file whole, so a comment mentioning the key does not trip it.
     * Beside it stands the flip of 2026-08-14's other surviving value, kept exactly as it was: the
     * deployer told to authenticate its pulls. ci's own half of that flip, the docker-auth-hosts
     * list a step logged in with, is retired with the internal step-address plane (qits-515) — a
     * step now logs in with its per-run commissioned credential instead.
     */
    @Test
    void nothingIsAnonymousAndTheBytePlaneStaysClosed() {
        String compose = ComposeTemplate.compose(tokens());
        String key = "QITS_EDGE_AUTH_ANONYMOUS_READ_APPS";

        // No declaration. Asked of the KEY lines rather than of the file whole, so a
        // comment mentioning the key is free to do so without tripping this assertion.
        List<String> composeLines = compose.lines()
                .map(String::strip)
                .filter(line -> line.startsWith(key + ":"))
                .toList();
        assertThat(composeLines).as("seed edge anonymous-read declarations").isEmpty();

        // In particular, no KEY LINE — never a comment — names the key with any of the three labels
        // the flip and the landing exemption ever touched. Asked of key lines only, the same
        // discipline as above, so a comment explaining the absence cannot trip this assertion.
        assertThat(compose.lines().map(String::strip)
                .filter(line -> line.startsWith(key + ":")))
                .noneMatch(line -> line.contains("landing") || line.contains("registry")
                        || line.contains("mirror"));

        // The deployer authenticates its own pull AND serialises the credential into every service
        // spec it creates. Spelled in the seed too: that deployer pulls before any setting exists.
        assertThat(serviceBlock(compose, ENV + "-qits-deployments"))
                .contains("QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH: \"true\"");

        // ci names no docker-auth-hosts list any more: a step now logs in with the
        // per-run credential ci commissions, against the public names ci composes from QITS_DOMAIN.
        assertThat(serviceBlock(compose, ENV + "-qits-ci")).doesNotContain("QITS_CI_DOCKER_AUTH_HOSTS");
    }

    /**
     * <b>Every git address is qits-githost's, and none of them carries {@code /artifacts}.</b> The
     * git host is a service of its own since the byte-plane split, so a value still pointing at the
     * store is a clone of nothing.
     */
    @Test
    void everyGitAddressIsTheGitHostsOwn() {
        String compose = ComposeTemplate.compose(tokens());
        String host = "http://prod-qits-githost-goservice:8080";

        // ci itself uses the direct bearer route; its untrusted step containers are told the git
        // host's PUBLIC name instead, composed by ci from QITS_DOMAIN — the internal step-address
        // plane's QITS_CI_CONTAINER_GIT_URL is retired (qits-515) and states nowhere in this file.
        assertThat(serviceBlock(compose, ENV + "-qits-ci"))
                .contains("QITS_CI_GIT_HOST_URL: " + host)
                .doesNotContain("QITS_CI_CONTAINER_GIT_AUDIENCE")
                .doesNotContain("QITS_CI_CONTAINER_GIT_URL");
        assertThat(serviceBlock(compose, ENV + "-qits-workspaces-goservice"))
                .contains("QITS_GITHOST_URL: " + host)
                .doesNotContain("QITS_GITHOST_AUDIENCE");
        assertThat(ComposeTemplate.compose(tokens()))
                .contains("QITS_PLATFORM_DEPLOYMENTS_GIT_HOST_URL: " + host);
    }

    /**
     * <b>The deployer's own settings are env on the seed service.</b> What its successor needs
     * beyond its image's defaults is in its settings store rows (see {@link DeploymentSettings}).
     */
    @Test
    void theDeployersOwnSettingsAreEnvOnTheSeedService() {
        String deployer = serviceBlock(ComposeTemplate.compose(tokens()), ENV + "-qits-deployments");

        for (String pair : List.of(
                "QITS_PLATFORM_DEPLOYMENTS_GIT_HOST_URL: http://prod-qits-githost-goservice:8080",
                "QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH: \"true\"")) {
            assertThat(deployer).contains(pair);
        }
        // The retired flip's two stay off it: qits-configuration is deployed by nobody.
        assertThat(deployer).doesNotContain("QITS_PLATFORM_DEPLOYMENTS_EXTRAS_URL")
                .doesNotContain("QUARKUS_OIDC_CLIENT_CONFIGURATION_");
    }

    @Test
    void theGeneratedSeedContainsNoGatewayRouteTable() {
        String compose = ComposeTemplate.compose(tokens());
        assertThat(compose).doesNotContain("\n  " + ENV + "-qits-gateway:\n")
                .doesNotContain("QITS_GATEWAY_PROXY_HOSTS");
    }

    /**
     * <b>ci's direct door to the deployer is gone.</b> A green build travels the bus
     * now — ci -&gt; outbox -&gt; the bus -&gt; the deployer's durable subscriber — and qits-ci reads
     * no {@code qits.deployments.intake-url} any more. A generated line naming a key
     * nothing reads outlives its reader and reads like configuration for years.
     * <p>
     * What replaces it is one address, and the seed states it for the same reason the intake had to
     * be stated: the eventstream jar's shipped default is the pre-rename {@code qits-events:8080},
     * which resolves to nothing on this network.
     */
    @Test
    void ciAnnouncesOnTheBusAndTheDirectIntakeIsGone() {
        String compose = ComposeTemplate.compose(tokens());

        assertThat(compose).doesNotContain("QITS_PLATFORM_DEPLOYMENTS_INTAKE_URL:");

        assertThat(serviceBlock(compose, ENV + "-qits-ci"))
                .contains("QITS_EVENTS_URL: http://prod-qits-events-goservice:8080");
    }

    /**
     * <b>The bus is a seed service.</b> Every green build of a bootstrap travels it, so it has to
     * answer before the first deployment rather than at its own place in the deploy train — which is
     * six deployables later. Its container name is its wire alias, which is both what ci and the
     * deployer dial and what the deployer searches for when it adopts this container's successor.
     */
    @Test
    void theBusIsInTheSeedAndIsHandedItsDatabase() {
        String compose = ComposeTemplate.compose(tokens());
        String block = serviceBlock(compose, ENV + "-qits-events-goservice");

        assertThat(compose).contains("image: qits/events-goservice:latest")
                .doesNotContain("image: qits/events:latest");
        // The deployer's own default derivation of the database name, so the row it registers on the
        // first pipeline deployment is the row the bootstrap created.
        assertThat(block).contains("QITS_RESOURCE_DB_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_events_goservice")
                .contains("QITS_RESOURCE_DB_USERNAME: qits_events_goservice")
                .contains("QITS_RESOURCE_DB_PASSWORD: \"bbbbccccddddeeee\"")
                .contains("QITS_RESOURCE_IDP_CLIENT_ID: prod-qits-events-goservice")
                .contains("QITS_ENVIRONMENT: prod");
        assertThat(block).doesNotContain("volumes:")
                .doesNotContain("QITS_AUTH_MACHINE_")
                .doesNotContain("QUARKUS_OIDC_");
    }

    /**
     * <b>The container orchestrator is a seed service, and the SOCKET is what it is.</b> qits-ci runs
     * every pipeline step as a container it asks this service for, and the first pipeline of a cold
     * boot is minutes after the seed comes up — so it is here rather than at its own place in the
     * deploy train.
     * <p>
     * The seed holds the socket here; the deployed successor holds it through the socket bind its
     * own deployments.yml declares, the deployer adding the socket's group itself.
     */
    @Test
    void theOrchestratorIsInTheSeedWithItsTwoStoresAndKeepsTheSocketAcrossACutover() {
        String compose = ComposeTemplate.compose(tokens());
        String block = serviceBlock(compose, ENV + "-qits-containers");

        assertThat(compose).contains("image: qits/containers:latest");
        // Two stores, two Flyway lineages: the registry of rows, and the eventstream outbox. Both
        // names are the deployer's own derivation, so the rows it registers later are these.
        assertThat(block).contains("QITS_RESOURCE_DB_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_containers")
                .contains("QITS_RESOURCE_DB_USERNAME: qits_containers")
                .contains("QITS_RESOURCE_DB_PASSWORD: \"def0def0def0def0\"")
                .contains("QITS_RESOURCE_EVENTSTREAM_URL: jdbc:postgresql://"
                        + "prod-qits-oci-postgresql-private:5432/qits_containers_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_USERNAME: qits_containers_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_PASSWORD: \"0f0f0f0f0f0f0f0f\"");
        assertThat(block).contains("QITS_EVENTS_URL: http://prod-qits-events-goservice:8080");
        // Every route of this service is guarded, and the gate is what the seed states: the
        // audience is qits-platform, the one name every minted token carries, which no file has
        // to say. No oidc-client either — it validates and mints nothing — but it HOLDS a
        // credential, because its `docker pull` of every workload image presents one.
        assertThat(block).contains("QITS_AUTH_MACHINE_REQUIRED: \"true\"")
                .contains("QUARKUS_OIDC_AUTH_SERVER_URL: http://prod-qits-idp:8080/idp")
                .contains("QITS_RESOURCE_IDP_CLIENT_ID: prod-qits-containers")
                .doesNotContain("QUARKUS_OIDC_CLIENT_");
        // The socket and the group, in the seed — the group as the PRIMARY one, because
        // group_add is a key a stack file refuses. No data volume: the store is the postgres
        // beside it and nothing it writes outlives the container.
        assertThat(block).contains("user: \"1001:988\"")
                .contains("- /var/run/docker.sock:/var/run/docker.sock");
        assertThat(compose).doesNotContain("qits-containers-data:");
        // No gateway route, and there must not be one: every caller is a machine on qits-net, and a
        // route would put a socket-holding orchestrator behind the platform's public door.
        assertThat(compose).doesNotContain("QITS_GATEWAY_PROXY_HOSTS_CONTAINERS");
    }

    /**
     * <b>ci calls the orchestrator for nothing, and holds no socket at all.</b> qits-443 retired
     * ci's in-process executor: it starts no step itself any more, a connected qits-ci-runner
     * does, so ci neither dials qits-containers nor holds the socket that would let it start a
     * container directly.
     * <p>
     * The socket half is the one worth a test rather than a comment. ci executes repo-controlled
     * pipelines, so it was the platform's most exposed service AND the holder of root on the host;
     * a mount left in the stack file would restore that authority silently, because nothing in the
     * image reads it and no build would fail.
     */
    @Test
    void ciCallsNoOrchestratorAndHoldsNoSocket() {
        String compose = ComposeTemplate.compose(tokens());
        String ci = serviceBlock(compose, ENV + "-qits-ci");

        // No orchestrator address anywhere: qits-443 removed the executor that
        // dialled it. As the assignment form, not prose — the seed block's own comment names the
        // retired key to explain its absence.
        assertThat(ci).doesNotContain("QITS_CONTAINERS_URL:");

        // And the grant that is gone. Not "no mount" alone — the socket group is the other half,
        // and either one without the other is a container that cannot use what it was given.
        assertThat(ci).doesNotContain("docker.sock").doesNotContain("group_add");

        // The service that DOES hold it still does. This is a concentration, not a removal.
        assertThat(serviceBlock(compose, ENV + "-qits-containers"))
                .contains("- /var/run/docker.sock:/var/run/docker.sock");
    }

    /**
     * <b>Nothing is told where a release lands any more, because a release lands on no branch.</b>
     * qits-workspaces used to be handed {@code QITS_WORKSPACES_RELEASE_ENTRY_BRANCH} so its release
     * door could fast-forward this environment's deploy ref after writing the release commit. The
     * door left that service, the ref is retired, and the key is unread by the image — so spelling
     * it would configure nothing while surviving every self-deploy, which is exactly how a dead
     * key outlives the thing it configured.
     */
    @Test
    void noApplicationIsToldAnEntryBranch() {
        assertThat(ComposeTemplate.compose(tokens()).lines()
                .filter(line -> !line.strip().startsWith("#")).toList())
                .noneMatch(line -> line.contains("environment/"));
    }

    /**
     * <b>NOTHING RELEASES DURING THE SEED WINDOW, so the seed drives no release.</b> The release
     * executor's four addresses and its three named clients are the DEPLOYED qits-projects' — the
     * pair that lets it tag through the git host and cancel the ci runs it supersedes, and two more
     * that switch nothing on: the maintenance url enriches an announcement with the repositories
     * downstream of the one being released, and the workspaces url resolves the workspace that
     * stood on the branch a release consumed. Both are best-effort by construction — unset,
     * unreachable, refused or 404 and the release lands anyway, saying so in a WARN — so a platform
     * without either releases exactly as well.
     * <p>
     * The seed carries none of it.
     * <p>
     * The workspaces url is the one address here that ships LOOKING set — the image's own default is
     * {@code http://qits-workspaces:8080}, a bare name no tiered estate answers to — so its bare
     * form is an absence worth stating beside the seed's. The pair above ship unset instead and say
     * so by refusing to release.
     */
    @Test
    void theSeedProjectsServiceDrivesNoRelease() {
        String seeded = serviceBlock(ComposeTemplate.compose(tokens()),
                ENV + "-qits-projects-goservice");

        // The Go service (qits-3398) is not told where qits-release is: the seed has none.
        assertThat(seeded).doesNotContain("QITS_PROJECTS_RELEASE_URL")
                .doesNotContain("RELEASE_REQUESTS_GITHOST_URL")
                .doesNotContain("RELEASE_REQUESTS_CI_URL")
                .doesNotContain("RELEASE_REQUESTS_MAINTENANCE_URL")
                .doesNotContain("RELEASE_REQUESTS_WORKSPACES_URL")
                .doesNotContain("QUARKUS_OIDC_CLIENT_CI_")
                .doesNotContain("QUARKUS_OIDC_CLIENT_MAINTENANCE_")
                .doesNotContain("QUARKUS_OIDC_CLIENT_WORKSPACES_");
    }

    /**
     * <b>WHAT IS PUBLISHED, AND IT IS ONE THING:</b> the edge's HTTP port. Everything else on this
     * platform is reached through it or dialled at a wire alias. A service publish has no ip field
     * in either mode, so a port that must not reach the network cannot be published at all.
     */
    @Test
    void onlyTheEdgePublishesAHostPort() {
        assertThat(ComposeTemplate.compose(tokens())).doesNotContain("5433");
    }

    /**
     * <b>{@code QITS_ARTIFACTS_REGISTRY_HOST} is retired, in both the seed stack and the deployer's
     * settings.</b> Neither ci nor the deployer is told a registry host any more: each derives
     * {@code registry.qits.<domain>} itself, from {@code QITS_DOMAIN}, which every seed service
     * already carries and which {@code DeploymentSettings} states once for the deployer's own rows.
     */
    @Test
    void noServiceIsToldARegistryHost() {
        String compose = ComposeTemplate.compose(tokens());

        assertThat(serviceBlock(compose, ENV + "-qits-ci"))
                .doesNotContain("QITS_ARTIFACTS_REGISTRY_HOST");
        assertThat(serviceBlock(compose, ENV + "-qits-deployments"))
                .doesNotContain("QITS_ARTIFACTS_REGISTRY_HOST");
        assertThat(compose).doesNotContain("QITS_ARTIFACTS_REGISTRY_HOST");
    }

    /**
     * The two qits-projects dials that used to live on the GIT HOST are both gone. The name
     * resolver used to turn a name-addressed clone into a repo id by asking qits-projects per
     * request; the git host keeps that table itself now, filled by qits-projects' own pushes to
     * {@code PUT /git/{repoId}/names}. The backup intake is gone entirely too, because a push is a
     * durable event both consumers read off the bus.
     */
    @Test
    void theGitHostNoLongerDialsProjectsAndNobodyPostsAPushAnyMore() {
        assertThat(ComposeTemplate.compose(tokens()).lines()
                .filter(line -> line.strip().startsWith("QITS_"))
                .toList())
                .allSatisfy(line -> assertThat(line).doesNotContain("QITS_CI_INTAKE_URL"));
    }

    /**
     * The database the deployer boots from, in both generated files. The mount path is the whole
     * risk: postgres 18 keeps PGDATA at {@code /var/lib/postgresql/18/docker}, so a volume mounted
     * at the pre-18 {@code /var/lib/postgresql/data} sits BESIDE the cluster — everything works and
     * every byte is written into the container layer, until the next recreate.
     */
    @Test
    void postgresIsSeededAndDeployedWithItsVolumeAtTheOnePathThatKeepsTheData() {
        String compose = ComposeTemplate.compose(tokens());
        String block = serviceBlock(compose, ENV + "-qits-oci-postgresql");

        assertThat(compose).contains("image: qits/oci-postgresql:latest");
        // The mount, not the comment beside it, which names the wrong path on purpose.
        assertThat(block).contains("- qits-oci-postgresql-data:/var/lib/postgresql\n")
                .doesNotContain("- qits-oci-postgresql-data:/var/lib/postgresql/data");
        // It publishes nothing: every consumer dials the alias on 5432, this CLI included.
        assertThat(block).doesNotContain("ports:");
        assertThat(block).contains("POSTGRES_PASSWORD: \"0123456789abcdef\"");
        assertThat(block).contains("restart_policy:");
        // No depends_on anywhere: a dependency would resurrect a compose sibling beside its
        // deployed replacement. The deployer's refuse-to-boot and restart policy are the retry.
        // The comments that say so are not one.
        assertThat(compose.lines().map(String::strip).filter(line -> line.startsWith("depends_on"))
                .toList()).isEmpty();
    }

    /**
     * ci's and the idp's stores — the bus has a test of its own above. Every one of these containers
     * is started by compose before any deployer exists, so the seed file is the only place their
     * credentials can come from, and the bootstrap created the roles and the databases over JDBC
     * minutes earlier.
     */
    @Test
    void theSeedsDatabaseConsumersAreHandedTheirTriples() {
        String compose = ComposeTemplate.compose(tokens());
        String ci = serviceBlock(compose, ENV + "-qits-ci");
        String idp = serviceBlock(compose, ENV + "-qits-idp");

        // Two stores, two Flyway lineages, two databases: ci's own and the eventstream outbox's.
        assertThat(ci).contains("QITS_RESOURCE_DB_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_ci")
                .contains("QITS_RESOURCE_DB_USERNAME: qits_ci")
                .contains("QITS_RESOURCE_DB_PASSWORD: \"aaaabbbbccccdddd\"")
                .contains("QITS_RESOURCE_EVENTSTREAM_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_ci_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_USERNAME: qits_ci_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_PASSWORD: \"eeeeffff00001111\"");
        // ci's /data held the H2 files and, before that, a git mirror per repository. The image has
        // no /data at all now — and no socket either, since it stopped starting containers itself.
        assertThat(ci).doesNotContain("QUARKUS_DATASOURCE_CI_JDBC_URL")
                .doesNotContain("QUARKUS_DATASOURCE_EVENTSTREAM_JDBC_URL")
                .doesNotContain("- qits-ci-data:/data")
                .doesNotContain("docker.sock");

        // Two stores, two Flyway lineages for the idp too, since qits-1977: its own store and the
        // eventstream outbox it joined the bus with.
        assertThat(idp).contains("QITS_RESOURCE_DB_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_platform_idp")
                .contains("QITS_RESOURCE_DB_USERNAME: qits_platform_idp")
                .contains("QITS_RESOURCE_DB_PASSWORD: \"2222333344445555\"")
                .contains("QITS_RESOURCE_EVENTSTREAM_URL: "
                        + "jdbc:postgresql://prod-qits-oci-postgresql-private:5432/qits_idp_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_USERNAME: qits_idp_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_PASSWORD: \"4444555566667777\"");
        assertThat(idp).doesNotContain("QUARKUS_DATASOURCE_IDP_JDBC_URL")
                .doesNotContain("QUARKUS_DATASOURCE_EVENTSTREAM_JDBC_URL")
                .doesNotContain("- qits-idp-data:/data");

        // A volume declaration with no mount is a volume nothing ever fills, and the next reader
        // has to work out which. Every service that lost its only mount lost its declaration too.
        assertThat(compose).doesNotContain("qits-ci-data:")
                .doesNotContain("qits-idp-data:")
                .doesNotContain("qits-events-data:")
                .doesNotContain("qits-deployments-data:")
                // ONE OF THE BYTE PLANE'S THREE. The mirror's store is a database, so it declares
                // and mounts nothing. The Go git host keeps bare repositories on a volume
                // (qits-3155), the Go registry its files (qits-3560); the Java registry's volume
                // name is not used.
                .doesNotContain("qits-artifacts-data:")
                .doesNotContain("qits-mirror-data");
        assertThat(compose).contains("name: qits-githost-goservice-data")
                .contains("name: qits-artifacts-goservice-data");
        // What is left is FILES that no database replaced, plus the postgres those databases are in
        // — which is what proves the sweep took the byte plane and not every volume in the file.
        // The Java qits-projects' mirrors went with it (qits-3398): the Go service mounts nothing.
        assertThat(compose).doesNotContain("qits-projects-data")
                // The Go workspaces service's own (qits-3354); the Java service's is not mounted.
                .contains("name: qits-workspaces-goservice-data")
                .doesNotContain("qits-workspaces-data")
                .contains("qits-stt-data:")
                .contains("qits-oci-postgresql-data:");
    }

    /**
     * <b>THE SEED CANNOT DIAL A DATABASE NOBODY CREATED.</b> Every service in this file is started
     * before any deployer exists, so its credential is spelled here and its role and database are
     * created by the {@code seed-postgres} phase. A store missing from that phase's list is not a
     * misconfiguration a person sees — it is a container that dies at Flyway's first connect, tens
     * of phases into a boot.
     * <p>
     * The two lists are the same SET, in both directions: a database nothing dials would be
     * provisioned forever after the service that wanted it left.
     */
    @Test
    void everyDatabaseTheSeedDialsIsOneTheSeedCreates() {
        // The jdbc ones only: QITS_RESOURCE_IDP_URL is the same contract for a credential rather
        // than a store, and the issuer it names is not a database anybody creates.
        List<String> dialled = ComposeTemplate.compose(tokens()).lines()
                .map(String::strip)
                .filter(line -> line.startsWith("QITS_RESOURCE_") && line.contains("_URL: jdbc:"))
                .map(line -> line.substring(line.lastIndexOf('/') + 1))
                .distinct()
                .toList();

        assertThat(dialled).contains("qits_artifacts_goservice",
                "qits_artifacts_goservice_eventstream", "qits_platform_mirror");
        assertThat(dialled)
                .containsExactlyInAnyOrderElementsOf(SeedPhases.SEED_DATABASES);
    }

    /**
     * <b>WHAT THE BOOTSTRAP'S OWN RUNNER NEEDS OF qits-ci, on the seed and on its successor.</b>
     * The owner's ruling is that the bootstrap's `localhost` runner is an EDGE runner like any
     * other — it is a machine on the far side of the public door, not a qits-net peer — so ci never
     * hands it a qits-net base to dial. {@code QITS_CI_RUNNER_INTERNAL_URL} and the internal
     * step-address plane it belonged to are retired (qits-515): the stack file does not state it, on any
     * environment, domain or no.
     * <ul>
     *   <li>The resource triple, on both: since qits-711 ci's one oidc client is resource-only and
     *       enabled by default, so the triple alone is what commissions it — no runner, and no
     *       per-run credential either, needs a switch beside it any more.
     *   <li>No {@code QITS_ARTIFACTS_REGISTRY_HOST} on either: ci derives the registry host itself
     *       from {@code QITS_DOMAIN}, which every seed service already carries — a runner's
     *       self-update image and the runner image this boot tags and pushes are addressed from
     *       that derivation now, never from a value stated here.
     * </ul>
     */
    @Test
    void ciCommissionsARunnerOverThePublicEdgeNotAQitsNetAddress() {
        String seed = serviceBlock(ComposeTemplate.compose(tokens()),
                PlatformModel.wireAlias("ci", ENV));
                // What the token endpoint a runner is told is derived from.
        assertThat(seed).doesNotContain("QITS_ARTIFACTS_REGISTRY_HOST")
                .doesNotContain("QITS_CI_RUNNER_INTERNAL_URL")
                .doesNotContain("QUARKUS_OIDC_CLIENT_")
                .contains("QITS_RESOURCE_IDP_URL: http://prod-qits-idp:8080/idp");

        // The environment is not spelled into a runner address here either, on any tier.
        Map<String, String> staging = tokens();
        staging.putAll(PlatformModel.modelTokens("staging", EstateFixture.estate()));
        staging.put("ENV_NAME", "staging");
        assertThat(serviceBlock(ComposeTemplate.compose(staging),
                PlatformModel.wireAlias("ci", "staging")))
                .doesNotContain("QITS_CI_RUNNER_INTERNAL_URL")
                .doesNotContain("QITS_ARTIFACTS_REGISTRY_HOST");
    }

    /**
     * <b>THE PROJECTS ARE IN THE SEED, and this is everything the Go service needs there</b>
     * (qits-3398). A repository's public address is {@code /git/<projectId>/<repoName>}, and the
     * project in it is created here before the first push.
     */
    @Test
    void theSeedProjectsServiceIsTheGoServiceWithItsTwoStores() {
        String compose = ComposeTemplate.compose(tokens());
        String block = serviceBlock(compose, ENV + "-qits-projects-goservice");

        // TWO STORES, TWO TRIPLES — its own rows and the eventstream outbox, as its deployments.yml
        // declares them. Its own names: nothing of the Java service's three is reused.
        assertThat(block).contains("image: qits/projects-goservice:latest")
                .contains("QITS_RESOURCE_DB_URL: jdbc:postgresql://" + ENV
                        + "-qits-oci-postgresql-private:5432/qits_projects_goservice")
                .contains("QITS_RESOURCE_DB_USERNAME: qits_projects_goservice")
                .contains("QITS_RESOURCE_DB_PASSWORD: \"7777888899990000\"")
                .contains("QITS_RESOURCE_EVENTSTREAM_URL: jdbc:postgresql://" + ENV
                        + "-qits-oci-postgresql-private:5432/qits_projects_goservice_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_USERNAME: qits_projects_goservice_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_PASSWORD: \"abcdabcdabcdabcd\"")
                .doesNotContain("EPICS");
        // Its own idp client, and its peers at their aliases: the names it derives from the
        // domain are the edge's, which this seed container does not resolve.
        assertThat(block)
                .contains("QITS_RESOURCE_IDP_URL: http://prod-qits-idp:8080/idp")
                .contains("QITS_RESOURCE_IDP_CLIENT_ID: " + ENV + "-qits-projects-goservice")
                .contains("QITS_RESOURCE_IDP_CLIENT_SECRET: \"secret-" + ENV
                        + "-qits-projects-goservice\"")
                .contains("QITS_PROJECTS_GITHOST_URL: http://" + ENV + "-qits-githost-goservice:8080")
                .contains("QITS_PROJECTS_WORKSPACES_URL: http://" + ENV
                        + "-qits-workspaces-goservice:8080")
                .contains("QITS_PROJECTS_SYSTEM_URL: http://" + ENV + "-qits-system:8080")
                .contains("QITS_EVENTS_URL: http://" + ENV + "-qits-events-goservice:8080")
                .contains("networks: [qits-net, qits-private]");
        // What it owns, as the deployment settings say, and event names with no prefix.
        assertThat(block).contains("QITS_PROJECTS_DESKS_OWNED: \"true\"")
                .contains("QITS_PROJECTS_DISPATCH_OWNED: \"true\"")
                .contains("QITS_EVENTSTREAM_NAME_PREFIX: \"\"");
        // No self-seed to hold, no mirrors to keep, no push token to present.
        assertThat(block).doesNotContain("QITS_STARTUP_SEED")
                .doesNotContain("QITS_PROJECTS_DATA_DIR")
                .doesNotContain("volumes:")
                .doesNotContain("QITS_REPOSITORIES_GIT_PUSH_TOKEN");
        // The Java service has no block.
        assertThat(compose).doesNotContain("qits/projects:latest")
                .doesNotContain("  " + ENV + "-qits-projects:\n");
    }

    @Test
    void everythingGeneratedIsToldWhereTelemetryGoes() {
        // The images ship the bare qits-observability, and the 2026-08-08 rename killed that name.
        // An exporter dialling a name that does not resolve drops every trace and every log AND
        // retries, so a missing line here is a dark platform and a container log full of attempts.
        String url = "http://prod-qits-observability:8080";
        String compose = ComposeTemplate.compose(tokens());

        // qits-oci-postgresql is one exception, and it is not an omission: it is upstream
        // postgres, which has no exporter to point anywhere.
        for (String name : PlatformModel.CORE) {
            if (name.equals("oci-postgresql")) {
                assertThat(serviceBlock(compose, PlatformModel.wireAlias(name, ENV)))
                        .doesNotContain("QITS_OBSERVABILITY_URL");
                continue;
            }
            // PlatformModel.SEED_DEPLOY_ONLY are the others: no block in this file at all
            // (qits-certificates, qits-network-access), so there is no service to look for
            // either, and serviceBlock refuses an empty one.
            if (PlatformModel.SEED_DEPLOY_ONLY.contains(name)) {
                continue;
            }
            assertThat(serviceBlock(compose, PlatformModel.wireAlias(name, ENV)))
                    .as("seed service %s", name)
                    .contains("QITS_OBSERVABILITY_URL: " + url);
        }
    }

    /**
     * <b>THE NAMESERVER IS GONE, from the stack file and from the seed's databases.</b> The zone is
     * at Hetzner, and the edge writes its records there.
     */
    @Test
    void theStackCarriesNoRetiredNameserver() {
        assertThat(ComposeTemplate.compose(tokens())).doesNotContain("qits-platform-dns")
                .doesNotContain("qits/platform-dns")
                .doesNotContain("qits_platform_dns")
                .doesNotContain("8053");
    }

    /**
     * <b>THE INVARIANT OF THE WHOLE DOMAIN FEATURE.</b> Every fragment a domain adds is appended to a
     * line the template already had, so taking the fragments back out of the rendered files leaves
     * the same file whichever domain was rendered — the domain reaches nothing else.
     * <p>
     * <b>It is now the WHOLE of what a domain does, and that is the change worth reading.</b> The
     * test used to have to put six values back by hand before it could compare: the rp id, the
     * ceremony origins, the two canonical origins, the allow-list and the cookie domain were
     * composed from the domain and REPLACED into lines the template already had, so a domain both
     * added fragments and moved values. Those six are gone — every service derives its own names
     * from the one QITS_DOMAIN the deployer propagates — so two domains' files, each with its
     * own fragments removed, are the same file, with nothing to restore.
     */
    @Test
    void aDomainAddsItsFragmentsAndChangesNothingElse() {
        String other = "other.example";
        String compose = withoutFragments(ComposeTemplate.compose(tokens(DOMAIN)), DOMAIN);

        assertThat(compose).isEqualTo(
                withoutFragments(ComposeTemplate.compose(tokens(other)), other));
    }

    private static String withoutFragments(String rendered, String domain) {
        for (String fragment : DomainTokens.of(domain).values()) {
            assertThat(fragment).isNotEmpty();
            rendered = rendered.replace(fragment, "");
        }
        return rendered;
    }

    @Test
    void aDomainCanReuseAnExistingDnsSecret() {
        String existing = "qits-dns-hetzner-token-v1";
        Map<String, String> values = tokens(DOMAIN);
        values.putAll(DomainTokens.of(DOMAIN, "staging",
                "hostmaster@" + DOMAIN, "", Optional.of(existing)));

        String compose = ComposeTemplate.compose(values);
        assertThat(compose).contains("secrets:\n  " + existing + ":\n    external: true")
                .contains("- source: " + existing)
                .doesNotContain("qits-dns-hetzner-token-e3b0c44298fc");
    }

    @Test
    void theEnvironmentNameReachesEveryGeneratedAddress() {
        Map<String, String> other = tokens();
        other.put("ENV_NAME", "preprod");
        other.putAll(PlatformModel.modelTokens("preprod", EstateFixture.estate()));

                // ci's own client id follows the tier, on the seed where it is spelled at all.
                // Neither ci nor the deployer is told a registry vhost any more — each derives
                // registry.qits.<domain> itself, from QITS_DOMAIN, which carries no tier.
        assertThat(ComposeTemplate.compose(other))
                .contains("\n  preprod-qits-ci:\n")
                .contains("\n  preprod-qits-certificates-goservice:\n")
                .contains("QITS_RESOURCE_IDP_CLIENT_ID: preprod-qits-ci")
                .doesNotContain("QITS_ARTIFACTS_REGISTRY_HOST");
    }

    // --- the identity seam: which side of the cutover each key is delivered on ---------------------

    /**
     * <b>THE GUARD IS ON FROM THE SEED.</b> {@code QITS_GITHOST_STORAGE_CLIENT} closes
     * {@code /git/<repoId>} to the Go qits-projects' client (qits-3398). The Java git host's seed
     * left it open, because the boot creates every repository over that scheme with its own credential. The Go
     * service has no open arm and admits {@code qits:system} to every API, which the bootstrap's
     * token holds, so the seed names the same client the deployment does.
     */
    @Test
    void theStorageClientGuardIsOnTheSeed() {
        // The Go git host has no open arm (qits-3155): it refuses to start without a storage
        // client, and the bootstrap's qits:system token opens the scheme all the same.
        assertThat(serviceBlock(ComposeTemplate.compose(tokens()), ENV + "-qits-githost-goservice"))
                .contains("QITS_GITHOST_STORAGE_CLIENT: " + ENV + "-qits-projects-goservice");
        // And it names the projects service's own client id, which is the only one qits-idp ever
        // stamps clients/<that> into. Naming anything else would close the scheme to everybody.
        // That id is the wire alias, which is also what the seed block hands the service as its
        // QITS_RESOURCE_IDP_CLIENT_ID.
        assertThat(PlatformModel.wireAlias(PlatformModel.PROJECTS, ENV))
                .isEqualTo(ENV + "-qits-projects-goservice");
    }

    /**
     * <b>The resolver is gone from BOTH sides.</b> The git host keeps {@code (projectId, repoName)
     * -> repository} in its own database now, filled by qits-projects' own pushes to
     * {@code PUT /git/{repoId}/names} after every name change and a five-minute reconcile — neither
     * the seed stack nor the deployment hands it a url to ask.
     */
    @Test
    void theNameResolverIsGoneFromTheSeedAndFromTheDeployment() {
        assertThat(serviceBlock(ComposeTemplate.compose(tokens()), ENV + "-qits-githost-goservice"))
                .doesNotContain("QITS_PROJECTS_");
    }

    /**
     * <b>ci's catalogue is on the seed.</b> The seed once withheld
     * it: qits-projects was said to arrive fourteen phases later. It is a seed service in the same
     * stack now, and a seed ci without the key builds runs that carry no project — whose
     * {@code QITS_CI_REPOSITORY_URL} is {@code /git/<storage uuid>}, from which the recipes'
     * frontend-submodule clones derive a {@code /git/<name>} that 404s (trial boot 2026-09-05).
     */
    @Test
    void theProjectsCatalogueIsOnTheSeed() {
        String url = "http://" + ENV + "-qits-projects-goservice:8080";
        assertThat(serviceBlock(ComposeTemplate.compose(tokens()), ENV + "-qits-ci"))
                .contains("QITS_CI_PROJECTS_URL: " + url);
    }

    /**
     * <b>The workspaces seed service is the Go one</b> (qits-3354): its image, its own two
     * databases on the private server, its volume, and every peer at its wire alias, because the
     * names it derives from the domain are the private edge's. No socket, no qits-containers: every
     * workspace is a qits-system lease. The Java service has no block.
     */
    @Test
    void theWorkspacesSeedServiceIsTheGoService() {
        String compose = ComposeTemplate.compose(tokens());
        String workspaces = serviceBlock(compose, ENV + "-qits-workspaces-goservice");

        assertThat(workspaces).contains("image: qits/workspaces-goservice:latest")
                .contains("QITS_RESOURCE_DB_URL: jdbc:postgresql://"
                        + "prod-qits-oci-postgresql-private:5432/qits_workspaces_goservice")
                .contains("QITS_RESOURCE_DB_USERNAME: qits_workspaces_goservice")
                .contains("QITS_RESOURCE_DB_PASSWORD: \"c3c3c3c3c3c3c3c3\"")
                .contains("QITS_RESOURCE_EVENTSTREAM_URL: jdbc:postgresql://"
                        + "prod-qits-oci-postgresql-private:5432/qits_workspaces_goservice_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_USERNAME: qits_workspaces_goservice_eventstream")
                .contains("QITS_RESOURCE_EVENTSTREAM_PASSWORD: \"3c3c3c3c3c3c3c3c\"")
                .contains("QITS_SYSTEM_URL: http://prod-qits-system:8080")
                .contains("QITS_PROJECTS_URL: http://prod-qits-projects-goservice:8080")
                .contains("QITS_GITHOST_URL: http://prod-qits-githost-goservice:8080")
                .contains("QITS_CI_URL: http://prod-qits-ci:8080")
                .contains("QITS_EVENTS_URL: http://prod-qits-events-goservice:8080")
                .contains("QITS_ENVIRONMENT: prod")
                .contains("- qits-workspaces-goservice-data:/data")
                .contains("networks: [qits-net, qits-private]")
                .doesNotContain("QITS_CONTAINERS_URL")
                .doesNotContain("docker.sock")
                .doesNotContain("QITS_WORKSPACES_DAEMON_HOST:");
        assertThat(compose).doesNotContain("qits/workspaces:latest")
                .doesNotContain("  " + ENV + "-qits-workspaces:\n")
                .doesNotContain("qits_workspaces\n")
                .doesNotContain("/qits_workspaces_eventstream");
    }
}

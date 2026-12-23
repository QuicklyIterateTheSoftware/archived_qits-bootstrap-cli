package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The seed file is a STACK file, and the four things swarm does not take are what this asserts.
 * Every one of them was measured against this host's docker rather than assumed: a root
 * {@code name:} key and a {@code group_add:} key each REFUSE the whole file, {@code container_name}
 * is accepted and ignored, and a publish with an ip in it is accepted with its address dropped.
 */
class StackFileTest {

    private static final String ENV = "prod";

    private static String stack() {
        return ComposeTemplate.compose(ComposeTemplateTest.tokens());
    }

    /**
     * The file with its comments taken out — what docker actually reads. The comments name every
     * key this file must not carry, so a test that asserts an absence has to ask the keys.
     */
    private static String keysOnly(String stack) {
        return stack.lines().filter(line -> !line.trim().startsWith("#"))
                .reduce("", (all, line) -> all + line + "\n");
    }

    /** One service's own lines: from its key to the next 2-space key that is not a comment. */
    private static String block(String stack, String service) {
        List<String> lines = stack.lines().toList();
        StringBuilder found = new StringBuilder();
        boolean inside = false;
        for (String line : lines) {
            boolean key = line.startsWith("  ") && !line.startsWith("   ")
                    && !line.startsWith("  #") && line.endsWith(":");
            if (key) {
                if (inside) {
                    break;
                }
                inside = line.equals("  " + service + ":");
            }
            if (inside) {
                found.append(line).append('\n');
            }
        }
        assertThat(found.toString()).as("the block of %s", service).isNotEmpty();
        return found.toString();
    }

    private static String alias(String app) {
        return PlatformModel.wireAlias(app, ENV);
    }

    /** The stack name is the deploy command's argument, and the key is refused outright. */
    @Test
    void thereIsNoProjectNameKey() {
        assertThat(stack().lines()).noneMatch(line -> line.startsWith("name:"));
    }

    /**
     * A stack ignores it and names the container {@code <stack>_<service>.<slot>.<taskid>}, so a
     * name left here would read as an address that nothing answers to.
     */
    @Test
    void noServiceIsNamedByContainerName() {
        assertThat(keysOnly(stack())).doesNotContain("container_name");
    }

    /** Not merely unsupported: the loader refuses the file, so it cannot be left in to be ignored. */
    @Test
    void noServiceCarriesGroupAdd() {
        assertThat(keysOnly(stack())).doesNotContain("group_add");
    }

    /**
     * The socket group is delivered as the PRIMARY group instead, and 1001 is the images' own user
     * — naming a group means naming the user too.
     * <p>
     * <b>Two holders since qits-4264</b>: the deployer and qits-system (the container
     * orchestrator was the third until it retired). qits-system always held the socket in steady state (its deployments.yml binds it, see
     * qits-system-plan.md decision 1); what changed is that it is a seed service now, because every
     * CI run is a lease on one of its targets, so its seed block carries the same grant.
     */
    @Test
    void theSocketHoldersGetTheirGroupThroughUser() {
        String stack = stack();

        assertThat(block(stack, alias(PlatformModel.DEPLOYMENTS))).contains("user: \"1001:988\"");
        assertThat(block(stack, alias("system"))).contains("user: \"1001:988\"");
        // And nobody else: a group this platform grants is a deliberate act, one service at a time.
        assertThat(stack.lines().filter(line -> line.contains("user: \"1001:")).count())
                .isEqualTo(2);
    }

    /** {@code restart:} is a compose word swarm ignores; the policy lives under deploy. */
    @Test
    void everyServiceRestartsThroughItsDeployBlock() {
        String stack = stack();

        assertThat(keysOnly(stack)).doesNotContain("restart: unless-stopped");
        for (String app : PlatformModel.SEED_STACK) {
            // PlatformModel.SEED_DEPLOY_ONLY has no block in this file at all (qits-certificates,
            // qits-network-access): nothing hand-starts them, so there is no deploy block of
            // their own to check.
            if (PlatformModel.SEED_DEPLOY_ONLY.contains(app)) {
                continue;
            }
            assertThat(block(stack, alias(app))).as("the deploy block of %s", app)
                    .contains("    deploy:")
                    .contains("      replicas: 1")
                    .contains("      restart_policy:")
                    .contains("        condition: any");
        }
    }

    /** No update_config anywhere: swarm's default order is stop-first, which is the only one these
     * services can take — each holds a volume or a host port a second task would collide on. */
    @Test
    void noServiceAsksForAnUpdateOrder() {
        assertThat(keysOnly(stack())).doesNotContain("update_config");
    }

    /**
     * External, because the bootstrap creates both networks before any of this: qits-net as an
     * attachable overlay, and qits-private as the deployer's encrypted one (qits-2811), which a
     * stack would make with none of the deployer's flags.
     */
    @Test
    void theNetworksAreExternalAndDeclaredOnce() {
        assertThat(stack()).contains("  qits-net:\n").contains("    name: qits-net\n")
                .contains("    external: true\n");
        assertThat(stack()).contains("  qits-private:\n").contains("    name: qits-private\n");
        // Declared once each. The one other external object is the SEED qits-certificates' DNS-01
        // token, a swarm secret this run creates before the stack is deployed (the deployed one
        // has none: it calls through qits-egress).
        assertThat(stack().lines().filter(line -> line.equals("  qits-net:")).count())
                .isEqualTo(1);
        assertThat(stack().lines().filter(line -> line.equals("  qits-private:")).count())
                .isEqualTo(1);
        assertThat(stack().lines().filter(line -> line.equals("    external: true")).count())
                .isEqualTo(3);
        assertThat(stack()).contains("secrets:\n  qits-dns-hetzner-token-missing:\n"
                + "    external: true");
        // The seed qits-certificates alone talks to Hetzner directly (qits-3273); the deployed
        // one's default is the egress gateway.
        assertThat(block(stack(), alias(PlatformModel.CERTIFICATES)))
                .contains("QITS_CERTIFICATES_ACME_HETZNER_API_URL: https://api.hetzner.cloud/v1/");
    }

    /**
     * <b>The one host port that is nobody's now.</b> Every consumer dials the alias on 5432, this
     * CLI included, and a swarm publish could not have kept the loopback bind in any case.
     */
    @Test
    void postgresPublishesNothing() {
        assertThat(block(stack(), alias(PlatformModel.PRIVATE_POSTGRES))).doesNotContain("ports:")
                .doesNotContain("5433");
    }

    /**
     * <b>The one host door the seed stack opens: the registry's 443</b> (qits-3273). Host mode:
     * the task holds the port, so it is free the moment the registry's seed deploy removes this
     * twin. No plain HTTP port: the edge that published one is retired, and the bootstrap ingress
     * keeps 80 for the progress page.
     */
    @Test
    void onlyTheRegistryPublishesAndOnly443() {
        String stack = stack();

        assertThat(block(stack, alias(PlatformModel.ARTIFACTS))).contains("""
                      - target: 443
                        published: 443
                        protocol: tcp
                        mode: host
                """.stripTrailing());
        for (String app : List.of(PlatformModel.GITHOST, PlatformModel.CERTIFICATES, "idp")) {
            assertThat(block(stack, alias(app))).as("the ports of %s", app)
                    .doesNotContain("ports:");
        }
        assertThat(keysOnly(stack)).doesNotContain("published: 8080").doesNotContain("published: 80\n");
    }

    /** No publish can say 127.0.0.1 any more: neither publish mode has an ip field. */
    @Test
    void nothingClaimsToBindLoopback() {
        assertThat(keysOnly(stack())).doesNotContain("127.0.0.1");
    }

    // --- the subset a rerun deploys ---------------------------------------------------------------

    /**
     * {@code docker stack deploy} takes a file and no service list, so what a rerun starts is
     * decided by leaving services OUT of the file — and what is left out is what the deployer
     * already manages.
     */
    @Test
    void onlyKeepsTheNamedServicesAndTheFileTheyNeed() {
        String subset = ComposeTemplate.only(stack(),
                List.of(ENV + "-qits-idp-goservice", alias("system"), alias(PlatformModel.PRIVATE_POSTGRES)));

        assertThat(subset).contains("  " + ENV + "-qits-idp-goservice:\n")
                .contains("  " + alias("system") + ":\n")
                .contains("  " + alias(PlatformModel.PRIVATE_POSTGRES) + ":\n");
        assertThat(subset).doesNotContain("  " + alias("deployments") + ":\n")
                .doesNotContain("  " + alias(PlatformModel.WORKSPACES) + ":\n")
                .doesNotContain("qits/deployments:latest");
        // The file the kept services need is still whole: the header, the network and the volumes.
        assertThat(subset).contains("networks:").contains("    external: true")
                .contains("    name: qits-net\n").contains("    name: qits-private\n")
                .contains("  qits-oci-postgresql-private-data:").contains("A STACK FILE");
    }

    /** A service's comment paragraph is read with the service, so it travels with it. */
    @Test
    void aKeptServiceKeepsTheCommentAboveIt() {
        String subset = ComposeTemplate.only(stack(), List.of(alias("system")));

        assertThat(subset).contains("THE TARGETS' OWNER")
                .doesNotContain("THE BUS, and last in this file");
    }

    /** Everything named, a bootstrap from nothing, is the file itself and not a copy of it. */
    @Test
    void keepingEveryServiceChangesNothingThatMatters() {
        String stack = stack();
        // SEED_STACK: the private postgres (qits-3210) is a stack service with no CORE entry.
        List<String> all = PlatformModel.SEED_STACK.stream().map(StackFileTest::alias).toList();

        assertThat(ComposeTemplate.only(stack, all).stripTrailing())
                .isEqualTo(stack.stripTrailing());
    }
}

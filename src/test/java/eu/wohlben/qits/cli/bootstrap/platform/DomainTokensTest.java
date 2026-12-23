package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The seed TLS contract, on the seed stack and in the deployed settings (qits-3273): the SEED
 * qits-certificates alone talks to Hetzner directly, with the swarm secret, for the first
 * certificate, and writes what it serves for the seed registry; the deployed one holds no token
 * and calls through qits-egress, whose route secret is the deployer setting this run writes.
 */
class DomainTokensTest {

    private static final String TOKEN = "hetzner-token-value";

    private static Map<String, String> tokens() {
        return DomainTokens.of("wohlben.dev", "staging", "hostmaster@wohlben.dev",
                TOKEN, Optional.empty(), List.of(), "198.51.100.4");
    }

    /**
     * <b>The token is qits-egress's route secret, as a VALUE, and the edge has none</b>
     * (qits-2618). The edge sends its Hetzner calls to qits-egress's {@code hetzner} route with its
     * own bearer; qits-egress injects {@code QITS_EGRESS_SECRET_HETZNER_DNS}. The deployer mounts
     * no swarm secrets, so it is the value form, and masked.
     */
    @Test
    void theTokenIsQitsEgressesRouteSecretAndTheEdgeHasNone() {
        List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                new DeploymentSettings.Inputs("prod", "wohlben.dev", 8080, true, "staging",
                        "hostmaster@wohlben.dev", TOKEN, "198.51.100.4", List.of(), "pg", "push", "sealing-key-secret",
                        new SourceNames("qits.wohlben.dev")));

        assertThat(settings).filteredOn(s -> s.value().equals(TOKEN))
                .singleElement()
                .satisfies(s -> assertThat(s.application()).isEqualTo("qits-egress-goservice"))
                .satisfies(s -> assertThat(s.key()).isEqualTo("QITS_EGRESS_SECRET_HETZNER_DNS"))
                .satisfies(s -> assertThat(s.secret()).isTrue());
        assertThat(settings).extracting(DeploymentSettings.Setting::key)
                .noneMatch(key -> key.startsWith("QITS_EDGE_ACME_HETZNER_TOKEN"));
    }

    /**
     * <b>qits-dns is told the node address</b> (qits-2293, qits-3256): it writes
     * {@code node.<domain>} with it. A plain row, because an address is no secret. No edge is.
     */
    @Test
    void qitsDnsIsToldTheNodeAddress() {
        List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                new DeploymentSettings.Inputs("prod", "wohlben.dev", 8080, true, "production",
                        "hostmaster@wohlben.dev", TOKEN, "198.51.100.4", List.of(), "pg", "push", "sealing-key-secret",
                        new SourceNames("qits.wohlben.dev")));
        assertThat(settings).filteredOn(s -> s.key().equals("QITS_EDGE_DNS_NODE_ADDRESS"))
                .singleElement()
                .satisfies(s -> assertThat(s.application()).isEqualTo("qits-dns"))
                .satisfies(s -> assertThat(s.value()).isEqualTo("198.51.100.4"))
                .satisfies(s -> assertThat(s.secret()).isFalse());
    }

    /**
     * <b>The seed qits-certificates is the writer and talks to Hetzner directly</b> (qits-3273):
     * the swarm secret, the file form, and the API URL pointed at Hetzner rather than at the egress
     * gateway — qits-egress is deployed by the train, which needs this certificate. It writes what
     * it serves to the seed TLS volume, and keeps its CA on the deployer's own volume name.
     */
    @Test
    void theSeedCertificatesServiceIsTheWriterAndTalksToHetznerDirectly() {
        String compose = tokens().get("CERTIFICATES_ACME");

        assertThat(compose).contains("\n      QITS_CERTIFICATES_ACME_WRITER: \"true\"\n")
                .contains("\n      QITS_CERTIFICATES_ACME_MODE: staging\n")
                .contains("\n      QITS_CERTIFICATES_ACME_EMAIL: hostmaster@wohlben.dev\n")
                .contains("\n      QITS_CERTIFICATES_ACME_HETZNER_API_URL: https://api.hetzner.cloud/v1/\n")
                .contains("QITS_CERTIFICATES_ACME_HETZNER_TOKEN_FILE: /run/secrets/qits-dns-hetzner-token")
                .contains("QITS_CERTIFICATES_ACME_EXPORT_DIR: /work/seed-tls")
                .contains("target: qits-dns-hetzner-token")
                .contains("- qits-certificates-ca:/work/ca\n")
                .contains("- qits-certificates-seed-tls:/work/seed-tls\n");
        assertThat(tokens().get("SEED_TLS_VOLUMES")).contains("qits-certificates-ca:")
                .contains("qits-certificates-seed-tls:").contains("external: true");
        // And it never carries the value: a stack file is not the place for one.
        assertThat(String.join("\n", tokens().values())).doesNotContain(TOKEN);
    }

    /**
     * <b>The seed registry serves 443 itself, from what qits-certificates writes</b> (qits-3273):
     * read-only, on the host's 443, for its one name.
     */
    @Test
    void theSeedRegistryServesTheExportedCertificateOn443() {
        assertThat(tokens().get("REGISTRY_TLS"))
                .contains("QITS_TLS_CERT_FILE: /run/qits/seed-tls/current/tls.crt")
                .contains("QITS_TLS_KEY_FILE: /run/qits/seed-tls/current/tls.key")
                .contains("QITS_SERVED_HOSTS: registry.qits.wohlben.dev");
        // The mount is one more entry of the registry's own volumes (qits-3560).
        assertThat(tokens().get("REGISTRY_TLS_VOLUME"))
                .isEqualTo("\n      - qits-certificates-seed-tls:/run/qits/seed-tls:ro");
        assertThat(tokens().get("REGISTRY_TLS_PORTS")).contains("target: 443")
                .contains("published: 443").contains("mode: host");
        assertThat(tokens()).doesNotContainKeys("EDGE_TLS", "EDGE_SEED_TLS_PORTS",
                "LETSENCRYPT_VOLUME");
    }

    /**
     * <b>A secret name alone is refused at preflight</b>, as before qits-2618. The seed edge can
     * mount it, but qits-egress's setting — which the deployed edge's DNS-01 goes through — needs
     * the value, and a swarm secret's value never leaves the swarm.
     */
    @Test
    void aSwarmSecretWithNoTokenValueIsRefused() {
        assertThat(DomainTokens.hetznerTokenRefusal(true, null, "qits-dns-hetzner-token-abc"))
                .contains("Set QITS_DNS_HETZNER_TOKEN")
                .contains("QITS_EGRESS_SECRET_HETZNER_DNS")
                .contains("no swarm secrets");
        assertThat(DomainTokens.hetznerTokenRefusal(true, "  ", "some-secret")).isNotNull();
    }

    /** Everything else is allowed: a token given, or issuance off. */
    @Test
    void aRunThatCanHandOverATokenIsNotRefused() {
        // The ordinary domain platform: a token, with or without a secret name beside it.
        assertThat(DomainTokens.hetznerTokenRefusal(true, TOKEN, "some-secret")).isNull();
        assertThat(DomainTokens.hetznerTokenRefusal(true, TOKEN, null)).isNull();
        // QITS_ACME_MODE=off: the edge keeps the placeholder on purpose.
        assertThat(DomainTokens.hetznerTokenRefusal(false, null, "some-secret")).isNull();
        // Neither configured is a different failure: dns-records names the missing token.
        assertThat(DomainTokens.hetznerTokenRefusal(true, null, null)).isNull();
    }

    /**
     * <b>THE DOMAIN IS STATED ONCE, whatever issuance is doing.</b> qits-certificates derives the
     * names it orders from {@code QITS_DOMAIN}, so no TLS fragment spells a domain of its own.
     */
    @Test
    void theDomainIsStatedOnceEvenWithIssuanceOff() {
        Map<String, String> off = DomainTokens.of("wohlben.dev", "off",
                "hostmaster@wohlben.dev", TOKEN, Optional.empty(), List.of());

        assertThat(off.get("SEED_DOMAIN")).contains("QITS_DOMAIN: wohlben.dev");
        assertThat(off.get("CERTIFICATES_ACME")).contains("QITS_CERTIFICATES_ACME_MODE: off")
                .doesNotContain("ACME_DOMAIN");
    }

    /**
     * <b>ONE VARIABLE, TWO WRITERS, and this file is the second one.</b> qits-deployments writes
     * {@code QITS_DOMAIN} into every container it deploys — but the seed stack is the half where it
     * is not the deployer, this program is, so the bootstrap states it to the services it starts
     * itself. The deployer's own successor reads it from its settings row, because nothing
     * propagates to the propagator; the stack-file tokens carry no deployer fragment any more.
     */
    @Test
    void theDomainIsWrittenForTheSeedServicesAndNoExtrasFragmentRemains() {
        Map<String, String> tokens = tokens();

        assertThat(tokens.get("SEED_DOMAIN")).contains("QITS_DOMAIN: wohlben.dev");
        assertThat(tokens).doesNotContainKeys("DEPLOYMENTS_DOMAIN_ARGS", "EDGE_TLS_ARGS",
                "EDGE_TLS_NOTE");
    }
}

package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.api.EdgeAddresses;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * What {@code QITS_DOMAIN} adds to the seed stack file, as template values.
 * <p>
 * <b>Every fragment here is APPENDED to the end of a line the template already has.</b> The
 * fragment carries its own newlines, its own indentation and its own comments, so the generated
 * file explains itself exactly where the lines appear. The domain is required — a run without one
 * is refused before anything renders — so every fragment is always filled; the one that can still
 * come out empty is the seed edge's TLS ports, which {@code SeedPhases} blanks while the bootstrap
 * ingress holds 443.
 * <p>
 * <b>The indentation is spelled out rather than written as a text block, because here it is data.</b>
 * The templates are text blocks whose common indent is stripped before these values are substituted,
 * so a fragment has to carry the OUTPUT's indentation: six spaces for a compose environment key, four
 * for a service field, two for a volume name.
 * <p>
 * The one rule the fragments encode is <b>all or none</b>. The edge refuses to start when a keystore
 * names files that are not there, so its ports, its env and its volume are written together or not
 * at all.
 */
public final class DomainTokens {

    private DomainTokens() {
    }

    /** The node address a fixture renders with: TEST-NET-3, which no real host holds. */
    public static final String FIXTURE_ADDRESS = "203.0.113.7";

    /** The token values for this domain, with the defaults a fixture wants. */
    public static Map<String, String> of(String domain) {
        return of(domain, "staging", "hostmaster@" + domain, "");
    }

    /** The complete edge runtime contract for an externally served domain. */
    public static Map<String, String> of(String domain, String mode, String email,
            String hetznerToken) {
        return of(domain, mode, email, hetznerToken, Optional.empty());
    }

    /** The complete edge runtime contract, optionally reusing an existing Swarm secret. */
    public static Map<String, String> of(String domain, String mode, String email,
            String hetznerToken, Optional<String> existingSecret) {
        return of(domain, mode, email, hetznerToken, existingSecret, List.of());
    }

    /** The same, with extra names and the fixture's node address. */
    public static Map<String, String> of(String domain, String mode, String email,
            String hetznerToken, Optional<String> existingSecret, List<String> extraSans) {
        return of(domain, mode, email, hetznerToken, existingSecret, extraSans, FIXTURE_ADDRESS);
    }

    /**
     * The complete seed TLS contract: qits-certificates as the writer, and the seed registry
     * serving what it writes on 443 (qits-3273).
     *
     * @param extraSans checked names inside the domain — see {@code ExtraSans}. Empty is the
     *     ordinary platform and spells no key at all.
     * @param nodeAddress {@code QITS_PUBLIC_IP}, checked. No seed service reads it any more: the
     *     bootstrap writes {@code node.<domain>} itself ({@code dns-records}). Kept in the
     *     signature so the callers' checks stay where they are.
     */
    public static Map<String, String> of(String domain, String mode, String email,
            String hetznerToken, Optional<String> existingSecret, List<String> extraSans,
            String nodeAddress) {
        Map<String, String> values = new LinkedHashMap<>();
        String additional = String.join(",", extraSans);
        String secret = existingSecret.map(String::strip).filter(value -> !value.isEmpty())
                .orElseGet(() -> secretName(hetznerToken));
        values.put("SEED_TLS_VOLUMES", seedTlsVolumes(secret));
        values.put("CERTIFICATES_ACME", certificatesAcme(mode, email, secret, additional));
        values.put("REGISTRY_TLS_PORTS", REGISTRY_TLS_PORTS);
        values.put("REGISTRY_TLS", registryTls(domain));
        values.put("REGISTRY_TLS_VOLUME", REGISTRY_TLS_VOLUME);
        values.put("SEED_DOMAIN", seedDomain(domain));
        values.put("CERTIFICATES_HOST", EdgeAddresses.host(
                SeedRecords.hostLabel(PlatformModel.CERTIFICATES), domain));
        return values;
    }

    /** The CA volume: the deployer's name for qits-certificates' {@code private:ca}. */
    public static final String CA_VOLUME = "qits-certificates-ca";

    /**
     * The volume qits-certificates writes the served certificate to, and the seed registry reads
     * it from. Only the seed stack mounts it; no deployment does.
     */
    public static final String SEED_TLS_VOLUME = "qits-certificates-seed-tls";

    /** Where qits-certificates writes, inside its container ({@code export-dir}). */
    static final String EXPORT_DIR = "/work/seed-tls";

    /** Where the seed registry reads, inside its container. */
    static final String REGISTRY_TLS_DIR = "/run/qits/seed-tls";

    /**
     * <b>THE STATED DOMAIN, ON EVERY SEED SERVICE THE BOOTSTRAP STARTS ITSELF.</b>
     * <p>
     * <b>{@code QITS_DOMAIN} has TWO writers, and that is the same shape {@code QITS_ENVIRONMENT}
     * has.</b> qits-deployments writes it into every container IT deploys — but the seed stack is
     * the half where qits-deployments is not the deployer, this program is, so a seed container is
     * told by whoever started it. qits-certificates derives the names it orders from it.
     * <p>
     * <b>It is pasted on every seed service rather than on the two that read it today</b>, for the
     * reason the deployer writes it for every service: a value each consumer DERIVES from is not a
     * per-service setting, and a service that starts deriving tomorrow should need no edit here.
     * The one seed container that does not get it is the upstream postgres image, which is not a
     * qits application at all — the same reason it carries no observability url and no tier.
     */
    private static String seedDomain(String domain) {
        return "\n"
            + "      # THE PLATFORM'S DOMAIN, STATED ONCE AND DERIVED FROM EVERYWHERE — origins,\n"
            + "      # allow-lists, cookie parent, rp id, ACME domain, each worked out by the\n"
            + "      # service itself. TWO WRITERS, like QITS_ENVIRONMENT: qits-deployments writes\n"
            + "      # it into every container it deploys, and this file writes it for the seed\n"
            + "      # services, which start before any deployer exists.\n"
            + "      QITS_DOMAIN: " + domain;
    }

    private static String seedTlsVolumes(String secretName) {
        return "\n"
            + "  # THE PLATFORM CA'S STORE (qits-3273): the deployer's own name for\n"
            + "  # qits-certificates' `private:ca`, so its seed deploy opens the same CA.\n"
            + "  " + CA_VOLUME + ":\n"
            + "    name: " + CA_VOLUME + "\n"
            + "  # WHAT qits-certificates SERVES, as two files the seed registry reads. The\n"
            + "  # `seed-tls` phase creates it owned by 1001, the services' user.\n"
            + "  " + SEED_TLS_VOLUME + ":\n"
            + "    name: " + SEED_TLS_VOLUME + "\n"
            + "secrets:\n"
            + "  " + secretName + ":\n"
            + "    external: true";
    }

    /**
     * The seed registry's 443. Host mode: the task holds the port, so it is free the moment the
     * seed deploy of the registry removes this twin. DNS-01 needs no port 80.
     */
    private static final String REGISTRY_TLS_PORTS = "\n"
            + "    # 443 FOR registry.qits.<domain> (qits-3273): the host's docker daemon pushes\n"
            + "    # here by name before any edge or tunnel exists.\n"
            + "    ports:\n"
            + "      - target: 443\n"
            + "        published: 443\n"
            + "        protocol: tcp\n"
            + "        mode: host";

    /**
     * The extra SANs, as one env line or as nothing. The certificate qits-certificates derives is
     * a wildcard set; this key carries a name of some other shape, and on an ordinary platform
     * there is none.
     *
     * @param names already checked and joined with commas, or empty for the ordinary platform
     */
    private static String acmeAdditionalNames(String names) {
        return names.isEmpty() ? ""
                : "\n      QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES: " + names;
    }

    private static String certificatesAcme(String mode, String email, String secretName,
            String additionalNames) {
        return "\n"
            + "      # THE WRITER FROM ITS FIRST START (qits-3273): it serves the temporary\n"
            + "      # platform-CA certificate at once and orders the real one over DNS-01.\n"
            + "      QITS_CERTIFICATES_ACME_WRITER: \"true\"\n"
            + "      QITS_CERTIFICATES_ACME_MODE: " + mode + "\n"
            + "      QITS_CERTIFICATES_ACME_EMAIL: " + email + "\n"
            + "      # HETZNER DIRECTLY, with the operator's token: qits-egress is deployed\n"
            + "      # only by the train, which needs this certificate. The deployed service\n"
            + "      # has no token file and calls through qits-egress, its default.\n"
            + "      QITS_CERTIFICATES_ACME_HETZNER_API_URL: https://api.hetzner.cloud/v1/\n"
            + "      QITS_CERTIFICATES_ACME_HETZNER_TOKEN_FILE: /run/secrets/qits-dns-hetzner-token\n"
            + "      # WHAT IT SERVES, written for the seed registry. No deployment sets it.\n"
            + "      QITS_CERTIFICATES_ACME_EXPORT_DIR: " + EXPORT_DIR
            + acmeAdditionalNames(additionalNames) + "\n"
            + "    volumes:\n"
            + "      - " + CA_VOLUME + ":/work/ca\n"
            + "      - " + SEED_TLS_VOLUME + ":" + EXPORT_DIR + "\n"
            + "    secrets:\n"
            + "      - source: " + secretName + "\n"
            + "        target: qits-dns-hetzner-token";
    }

    /**
     * The seed registry's certificate settings. The volume they name is mounted by
     * {@link #REGISTRY_TLS_VOLUME}: the registry's block holds a data volume as well (qits-3560), so
     * the template owns the {@code volumes:} key.
     */
    private static String registryTls(String domain) {
        return "\n"
            + "      # DIRECT INGRESS ON 443 (qits-3273), from what qits-certificates serves:\n"
            + "      # the temporary platform-CA certificate first, the real one later. The\n"
            + "      # registry starts from these files and then fetches each newer\n"
            + "      # certificate from qits-certificates itself.\n"
            + "      QITS_TLS_CERT_FILE: " + REGISTRY_TLS_DIR + "/current/tls.crt\n"
            + "      QITS_TLS_KEY_FILE: " + REGISTRY_TLS_DIR + "/current/tls.key\n"
            + "      QITS_SERVED_HOSTS: registry.qits." + domain;
    }

    /** The seed TLS volume, as one more entry of the seed registry's {@code volumes:}. Read-only. */
    private static final String REGISTRY_TLS_VOLUME = "\n"
            + "      - " + SEED_TLS_VOLUME + ":" + REGISTRY_TLS_DIR + ":ro";

    /**
     * <b>Why a swarm-secret-only configuration is refused.</b> {@code QITS_DNS_HETZNER_SECRET} names
     * a secret this program can create and the SEED edge can mount; nothing deployed can. Since
     * qits-2618 the deployed edge holds no token and calls Hetzner through qits-egress, whose route
     * secret {@code QITS_EGRESS_SECRET_HETZNER_DNS} is a settings row — env, no swarm secrets — so
     * the token has to be a value the CLI can write there, and a run that holds only a secret name
     * has nothing to hand over.
     * <p>
     * <b>Refused at preflight rather than discovered at the cutover.</b> The seed edge serves TLS
     * from the mounted secret for the whole boot; the failure arrives an hour later, as a deployed
     * edge on the self-signed placeholder logging {@code NoSuchFileException} once a minute, which
     * is what happened on 2026-09-05. The option stays because the secret is the direction; the
     * deployer's gap is what blocks it.
     *
     * @return the refusal, or null when this run can hand the deployed edge a token
     */
    public static String hetznerTokenRefusal(boolean acmeEnabled, String token, String secret) {
        boolean haveToken = token != null && !token.isBlank();
        boolean haveSecret = secret != null && !secret.isBlank();
        if (!acmeEnabled || haveToken || !haveSecret) {
            return null;
        }
        return "QITS_DNS_HETZNER_SECRET names a swarm secret and QITS_DNS_HETZNER_TOKEN is unset, "
                + "so this run cannot write qits-egress's setting QITS_EGRESS_SECRET_HETZNER_DNS, "
                + "which the DEPLOYED edge's DNS-01 goes through: settings carry env and no swarm "
                + "secrets, so the deployed edge would fail every certificate order and record "
                + "write. Set QITS_DNS_HETZNER_TOKEN to the token's value and rerun; the seed edge "
                + "keeps using the secret either way.";
    }

    public static String secretName(String token) {
        if (token == null || token.isBlank()) {
            return "qits-dns-hetzner-token-missing";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return "qits-dns-hetzner-token-" + java.util.HexFormat.of().formatHex(digest, 0, 6);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}

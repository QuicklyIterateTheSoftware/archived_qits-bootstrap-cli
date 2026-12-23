package eu.wohlben.qits.cli.bootstrap.platform;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>What this installation tells the deployer that no image can ship</b> (qits-765): the
 * per-application environment variables the bootstrap writes into qits-deployments' settings
 * store, {@code PUT /deployments/api/settings/{application}/{environment}/{key}}.
 * <p>
 * <b>The deployer reads nothing else.</b> Every deployment takes its environment from the
 * {@code pd_setting} rows of its (application, environment), and its shape — volumes, binds,
 * publishes, aliases — from the repository's own {@code .config/qits/deployments.yml}. What used to
 * be the generated extras file, imported into qits-configuration, is gone with both: the values that
 * are the same on every platform became each image's code defaults, and what is left here is what
 * only this run knows — a domain, a password it generated, the port it was told, the ACME account.
 * <p>
 * <b>Only what applies is stated.</b> {@code QITS_PORT} names only when the port is not the
 * images' default of 8080, the DNS token
 * (qits-egress's route secret) and qits-dns's node address beside it only when there is a token,
 * the additional certificate names only when there are any, and the names the sources carry
 * ({@link SourceNames}) only on another domain than theirs. A key a run has
 * nothing to say about is left unwritten rather than written empty.
 * <p>
 * <b>Values are never printed.</b> {@link Setting#toString} names the place and the key alone,
 * because a setting is the one object here that holds a password in clear.
 */
public final class DeploymentSettings {

    /** The Go registry's setting for the Java registry it copies from (qits-3560). */
    public static final String JAVA_ORIGIN_KEY = "QITS_ARTIFACTS_JAVA_ORIGIN";

    /** Its value that turns the copy off. */
    public static final String JAVA_ORIGIN_OFF = "off";

    /** The Go qits-projects' event name prefix (qits-3398). */
    public static final String EVENT_PREFIX_KEY = "QITS_EVENTSTREAM_NAME_PREFIX";

    /** Its value for no prefix: one space, which the service trims to nothing. */
    public static final String NO_EVENT_PREFIX = " ";

    /** The deployer's own default for {@code QITS_PORT}, which a setting need not repeat. */
    public static final int DEFAULT_PORT = 8080;

    private DeploymentSettings() {
    }

    /**
     * One row of the settings store.
     *
     * @param application the APPLICATION name ({@code qits-edge}), never the repository's
     * @param key         an environment variable name
     * @param value       the value, in clear — never logged
     * @param secret      whether the deployer masks it on every read
     */
    public record Setting(String application, String key, String value, boolean secret) {
        @Override
        public String toString() {
            return application + " " + key + (secret ? " (secret)" : "");
        }
    }

    /** What this run knows that the settings are made of. */
    public record Inputs(String envName, String domain, int port, boolean acmeEnabled,
            String acmeMode, String acmeEmail, String hetznerToken, String nodeAddress,
            List<String> extraSans, String postgresPassword, String pushToken,
            String releaseSealingKey, SourceNames sourceNames) {
    }

    /**
     * Every setting this installation states, in the order they are written: the deployer first,
     * because its self-update is what reads its own rows, then each application in the order the
     * seed deploys meet them.
     */
    public static List<Setting> of(Inputs in) {
        List<Setting> settings = new ArrayList<>();
        String deployments = PlatformModel.application(PlatformModel.DEPLOYMENTS);
        // NOTHING PROPAGATES TO THE PROPAGATOR. The deployer writes QITS_DOMAIN into every container
        // it deploys, so this is the one application whose own rows must carry it: its successor
        // is started from them.
        settings.add(plain(deployments, "QITS_DOMAIN", in.domain()));
        // The credential it provisions every other application's database with. The seed stack
        // spells the same value, and the deployer starts its postgres server with it.
        settings.add(secret(deployments, "QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD",
                in.postgresPassword()));
        // Every pull carries a bearer since the registry flip; false is a deployer that can pull
        // nothing.
        settings.add(plain(deployments, "QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH", "true"));
        // The host side of the edge's `${QITS_PORT}:8080` publish, resolved by the deployer from
        // its own QITS_PORT. Stated only when it is not the default the deployer already has.
        // NO registry-host row beside it any more: the deployer DERIVES the registry host from
        // QITS_DOMAIN above (registry.qits.<domain>) rather than reading one stated here.
        if (in.port() != DEFAULT_PORT) {
            settings.add(plain(deployments, "QITS_PORT", String.valueOf(in.port())));
        }

        String certificates = PlatformModel.application(PlatformModel.CERTIFICATES);
        // qits-certificates ORDERS THE PUBLIC CERTIFICATE, FROM ITS FIRST START (qits-3273): the
        // seed stack starts it as the writer, and its seed deploy keeps it the writer. No edge is
        // deployed, so no edge row is written.
        settings.add(plain(certificates, "QITS_CERTIFICATES_ACME_WRITER", "true"));
        // The mode it orders from, always: its own default is staging.
        settings.add(plain(certificates, "QITS_CERTIFICATES_ACME_MODE",
                in.acmeEnabled() ? in.acmeMode() : "off"));
        settings.add(plain(certificates, "QITS_CERTIFICATES_ACME_EMAIL", in.acmeEmail()));
        if (in.acmeEnabled()) {
            // THE TOKEN IS qits-egress'S (qits-2523, qits-2618). The DEPLOYED qits-certificates
            // (DNS-01 TXT records) and qits-dns (the zone) send their Hetzner calls to
            // qits-egress's `hetzner` route with their own qits bearer, and qits-egress injects the
            // token held in its route secret QITS_EGRESS_SECRET_<NAME>. A VALUE, because the
            // deployer mounts no swarm secrets. (The SEED qits-certificates alone calls Hetzner
            // directly, from the swarm secret the stack file mounts — see DomainTokens.)
            if (present(in.hetznerToken())) {
                settings.add(secret(PlatformModel.application(PlatformModel.EGRESS),
                        "QITS_EGRESS_SECRET_HETZNER_DNS", in.hetznerToken()));
                // The address qits-dns writes node.<domain> with, as the zone's writer (qits-3256).
                settings.add(plain(PlatformModel.application("dns"), "QITS_EDGE_DNS_NODE_ADDRESS",
                        in.nodeAddress()));
            }
            // Names the derived wildcards cannot reach; usually none, and then no key.
            if (in.extraSans() != null && !in.extraSans().isEmpty()) {
                settings.add(plain(certificates,
                        "QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES", String.join(",", in.extraSans())));
            }
        }
        // qits-dns WRITES THE ZONE (qits-3256, D6), from its first deployment on. Before qits-dns
        // is up, the bootstrap creates node.<domain> and registry.qits.<domain> itself
        // (dns-records, qits-3273). qits-dns writes through qits-egress once the train deploys it,
        // and until then the zone keeps those two.
        settings.add(plain(PlatformModel.application("dns"), "QITS_DNS_ZONE_MODE", "write"));

        // No qits-ci row (qits-4058): its QITS_CI_DAEMON_VERSION_OVERRIDE went with it.
        // THE REGISTRY COPIES NOTHING FROM THE JAVA ONE (qits-3560). Unset, the Go registry asks
        // the Java qits-artifacts for every miss and before every release publish, and fails a
        // publish it cannot check. On a fresh platform the Java store is empty or not deployed, so
        // there is nothing to copy: the seed container and every deployment of the registry get
        // `off`.
        settings.add(plain(PlatformModel.application(PlatformModel.ARTIFACTS),
                JAVA_ORIGIN_KEY, JAVA_ORIGIN_OFF));
        // THE PUSH TOKEN: the git host checks it. The Java qits-projects presented it too; the Go
        // service (qits-3398) pushes nothing.
        settings.add(secret(PlatformModel.application(PlatformModel.GITHOST),
                "QITS_REPOSITORIES_GIT_PUSH_TOKEN", in.pushToken()));
        // THE GO qits-projects OWNS ITS WORK (qits-3398). Each switch below is off by default,
        // because the Go service started beside the Java one. With the Java service retired, a
        // fresh platform states what the live one has: it owns the desks and the dispatch, and its
        // events carry no name prefix (unset, every name starts with "shadow.", which no consumer
        // reads). The service trims the prefix, so one space is the empty prefix, as on the live
        // platform.
        String projects = PlatformModel.application(PlatformModel.PROJECTS);
        settings.add(plain(projects, "QITS_PROJECTS_DESKS_OWNED", "true"));
        settings.add(plain(projects, "QITS_PROJECTS_DISPATCH_OWNED", "true"));
        settings.add(new Setting(projects, EVENT_PREFIX_KEY, NO_EVENT_PREFIX, false));

        // qits-release (qits-4061): a step start budget long enough for a cold image pull on a
        // fresh platform.
        String release = PlatformModel.application(PlatformModel.RELEASE);
        settings.add(plain(release, "QITS_RELEASE_STEP_START_TIMEOUT", "1800s"));
        // The deployer by its alias, not at https://deployments.qits.<domain> (qits-4841): the seed
        // deployer serves plain http and holds no public name until the train's last deployment,
        // and the host check of every release before that asks it. The deployed one keeps the alias
        // and serves http on 8080 beside its TLS, so the row stays right afterwards.
        settings.add(plain(release, "QITS_RELEASE_DEPLOYMENTS_URL", "http://"
                + PlatformModel.wireAlias(PlatformModel.DEPLOYMENTS, in.envName()) + ":8080"));
        // The key qits-release seals the Android signing key with (qits-2397). A setting of the
        // deployer, so it lives in another database on another volume than the sealed key: a dump
        // of qits-release's database alone opens nothing. Kept in .qits-bootstrap.env, because a
        // different one leaves the stored key unreadable.
        settings.add(secret(release, "QITS_RELEASE_SEALING_KEY", in.releaseSealingKey()));
        // On another domain than the sources': what they call the platform (qits-4823).
        settings.addAll(in.sourceNames().settings(in.domain()));
        return List.copyOf(settings);
    }

    private static Setting plain(String application, String key, String value) {
        return new Setting(application, key, required(application, key, value), false);
    }

    private static Setting secret(String application, String key, String value) {
        return new Setting(application, key, required(application, key, value), true);
    }

    /**
     * A blank where a value is owed is a bug in the run, not something to write: an empty
     * password row would deploy a database nobody can log in to.
     */
    private static String required(String application, String key, String value) {
        if (!present(value)) {
            throw new IllegalStateException("no value for " + application + " " + key
                    + " — the phase that resolves it has not run");
        }
        return value;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}

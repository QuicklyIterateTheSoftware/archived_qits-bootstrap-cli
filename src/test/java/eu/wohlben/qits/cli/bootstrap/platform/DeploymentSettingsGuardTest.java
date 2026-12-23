package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>What the bootstrap writes into the deployer's settings store, and what it must never write
 * anywhere else</b> (qits-765). It replaced the guard over the generated extras file, which is gone
 * with qits-configuration: the deployer takes every deployment's environment from its
 * {@code pd_setting} rows, and {@link DeploymentSettings} is the bootstrap's whole contribution to
 * them.
 * <p>
 * The list is asserted EXACTLY. A key the run stops writing is a deployed service that loses a
 * per-installation value at its next deployment — the edge its certificate, postgres its password —
 * and a key that creeps in is a value the image should ship as a default instead.
 */
class DeploymentSettingsGuardTest {

    private static DeploymentSettings.Inputs inputs(int port, List<String> extraSans,
            String hetznerToken) {
        return new DeploymentSettings.Inputs("prod", "qits-dev.eu", port, true, "production",
                "hostmaster@qits-dev.eu", hetznerToken, "203.0.113.7", extraSans, "pg-superuser-secret",
                "push-token-secret", "sealing-key-secret",
                new SourceNames("qits.qits-dev.eu"));
    }

    private static List<String> keys(List<DeploymentSettings.Setting> settings) {
        return settings.stream().map(s -> s.application() + " " + s.key()).toList();
    }

    @Test
    void theSettingsCoverEveryPerInstallationKeyAndNothingElse() {
        List<DeploymentSettings.Setting> settings =
                DeploymentSettings.of(inputs(8080, List.of(), "hetzner-secret"));

        // qits-certificates orders, as the writer from the start, and no edge is deployed at all
        // (qits-3273), so no edge row is written.
        assertThat(keys(settings)).containsExactly(
                "qits-deployments-goservice QITS_DOMAIN",
                "qits-deployments-goservice QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD",
                "qits-deployments-goservice QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH",
                "qits-certificates-goservice QITS_CERTIFICATES_ACME_WRITER",
                "qits-certificates-goservice QITS_CERTIFICATES_ACME_MODE",
                "qits-certificates-goservice QITS_CERTIFICATES_ACME_EMAIL",
                // The Hetzner token is qits-egress's route secret since qits-2618; the deployed
                // qits-certificates and qits-dns call through it and hold none.
                "qits-egress-goservice QITS_EGRESS_SECRET_HETZNER_DNS",
                // qits-dns's node address (qits-3256): it writes node.<domain>.
                "qits-dns QITS_EDGE_DNS_NODE_ADDRESS",
                // qits-dns writes the zone (qits-3256, D6).
                "qits-dns QITS_DNS_ZONE_MODE",
                // No qits-ci row: qits-ci left the seed (qits-4058).
                // The Go registry copies nothing from the Java one (qits-3560).
                "qits-artifacts-goservice QITS_ARTIFACTS_JAVA_ORIGIN",
                "qits-githost-goservice QITS_REPOSITORIES_GIT_PUSH_TOKEN",
                // The Go qits-projects owns its work and names its events plainly (qits-3398).
                "qits-projects-goservice QITS_PROJECTS_DESKS_OWNED",
                "qits-projects-goservice QITS_PROJECTS_DISPATCH_OWNED",
                "qits-projects-goservice QITS_EVENTSTREAM_NAME_PREFIX",
                // qits-release's step start wait (qits-4061). No event-name prefix.
                "qits-release QITS_RELEASE_STEP_START_TIMEOUT",
                // The deployer by its alias, which the seed one answers too (qits-4841).
                "qits-release QITS_RELEASE_DEPLOYMENTS_URL",
                // The key qits-release seals the Android signing key with (qits-2397).
                "qits-release QITS_RELEASE_SEALING_KEY");
    }

    @Test
    void theValuesAreThisRunsAndOneSecretIsOneValue() {
        List<DeploymentSettings.Setting> settings =
                DeploymentSettings.of(inputs(8080, List.of(), "hetzner-secret"));

        assertThat(value(settings, "qits-deployments-goservice", "QITS_DOMAIN")).isEqualTo("qits-dev.eu");
        assertThat(value(settings, "qits-deployments-goservice", "QITS_PLATFORM_DEPLOYMENTS_REGISTRY_AUTH"))
                .isEqualTo("true");
        assertThat(value(settings, "qits-certificates-goservice", "QITS_CERTIFICATES_ACME_EMAIL"))
                .isEqualTo("hostmaster@qits-dev.eu");
        // The admin password the deployer provisions with IS the superuser's postgres password.
        assertThat(value(settings, "qits-deployments-goservice",
                "QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD"))
                .isEqualTo("pg-superuser-secret");
        // No row for the postgres server: the deployer injects its admin password (qits-4323).
        assertThat(settings).noneMatch(setting -> setting.application().startsWith("qits-oci-postgresql"));
        // One push token, checked by the git host. The Go qits-projects presents none.
        assertThat(value(settings, "qits-githost-goservice", "QITS_REPOSITORIES_GIT_PUSH_TOKEN"))
                .isEqualTo("push-token-secret");
        // The Go qits-projects owns the desks and the dispatch, and its events carry no prefix:
        // one space, which it trims to nothing (qits-3398).
        assertThat(value(settings, "qits-projects-goservice", "QITS_PROJECTS_DESKS_OWNED"))
                .isEqualTo("true");
        assertThat(value(settings, "qits-projects-goservice", "QITS_PROJECTS_DISPATCH_OWNED"))
                .isEqualTo("true");
        assertThat(value(settings, "qits-projects-goservice", "QITS_EVENTSTREAM_NAME_PREFIX"))
                .isEqualTo(" ").isBlank();
        assertThat(value(settings, "qits-egress-goservice", "QITS_EGRESS_SECRET_HETZNER_DNS"))
                .isEqualTo("hetzner-secret");
        assertThat(value(settings, "qits-release", "QITS_RELEASE_DEPLOYMENTS_URL"))
                .isEqualTo("http://prod-qits-deployments-goservice:8080");
        assertThat(value(settings, "qits-release", "QITS_RELEASE_STEP_START_TIMEOUT"))
                .isEqualTo("1800s");
    }

    @Test
    void everyCredentialIsMaskedByTheDeployerAndNeverPrinted() {
        List<DeploymentSettings.Setting> settings =
                DeploymentSettings.of(inputs(8080, List.of(), "hetzner-secret"));

        assertThat(settings).filteredOn(DeploymentSettings.Setting::secret)
                .extracting(s -> s.application() + " " + s.key())
                .containsExactlyInAnyOrder(
                        "qits-deployments-goservice QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD",
                        "qits-egress-goservice QITS_EGRESS_SECRET_HETZNER_DNS",
                        "qits-githost-goservice QITS_REPOSITORIES_GIT_PUSH_TOKEN",
                        "qits-release QITS_RELEASE_SEALING_KEY");
        // A blank value names nothing to hide; the one blank, the event prefix, is no credential.
        for (DeploymentSettings.Setting setting : settings) {
            if (!setting.value().isBlank()) {
                assertThat(setting.toString()).doesNotContain(setting.value());
            }
        }
    }

    /**
     * <b>Only what applies.</b> The port is stated only when it differs from the images' default;
     * the DNS token and the node address beside it only when there is a token; the extra certificate names only when there are any.
     * {@code QITS_ARTIFACTS_REGISTRY_HOST} is retired and is never written at all, whatever the
     * port: the deployer derives its registry host from {@code QITS_DOMAIN} now.
     */
    @Test
    void aSettingARunHasNothingToSayAboutIsLeftUnwritten() {
        List<String> plain = keys(DeploymentSettings.of(inputs(8080, List.of(), "")));
        assertThat(plain).doesNotContain("qits-deployments-goservice QITS_PORT",
                "qits-deployments-goservice QITS_ARTIFACTS_REGISTRY_HOST", "qits-ci QITS_ARTIFACTS_REGISTRY_HOST",
                "qits-egress-goservice QITS_EGRESS_SECRET_HETZNER_DNS", "qits-dns QITS_EDGE_DNS_NODE_ADDRESS");

        List<DeploymentSettings.Setting> moved = DeploymentSettings.of(
                inputs(9090, List.of("status.support.qits-dev.eu"), "hetzner-secret"));
        assertThat(value(moved, "qits-deployments-goservice", "QITS_PORT")).isEqualTo("9090");
        assertThat(keys(moved)).doesNotContain("qits-deployments-goservice QITS_ARTIFACTS_REGISTRY_HOST",
                "qits-ci QITS_ARTIFACTS_REGISTRY_HOST");
        // qits-certificates gets the extra names (qits-3273), and none when there are none;
        // qits-dns gets the node address only with the token.
        assertThat(value(moved, "qits-certificates-goservice", "QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES"))
                .isEqualTo("status.support.qits-dev.eu");
        assertThat(plain).doesNotContain("qits-certificates-goservice QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES",
                "qits-dns QITS_EDGE_DNS_NODE_ADDRESS");
        assertThat(value(moved, "qits-dns", "QITS_EDGE_DNS_NODE_ADDRESS")).isEqualTo("203.0.113.7");
    }

    /**
     * <b>qits-dns writes the zone</b> (qits-3256, D6) on every boot, ACME or not, token or not.
     * No edge row is written, because no edge is deployed (qits-3273).
     */
    @Test
    void qitsDnsWritesTheZoneAndNoEdgeRowIsWritten() {
        for (DeploymentSettings.Inputs in : List.of(inputs(8080, List.of(), "hetzner-secret"),
                inputs(8080, List.of(), ""),
                new DeploymentSettings.Inputs("prod", "qits-dev.eu", 8080, false, "off",
                        "hostmaster@qits-dev.eu", "", "203.0.113.7", List.of(), "pg", "push", "sealing-key-secret",
                        new SourceNames("qits.qits-dev.eu")))) {
            List<DeploymentSettings.Setting> settings = DeploymentSettings.of(in);
            assertThat(value(settings, "qits-dns", "QITS_DNS_ZONE_MODE")).isEqualTo("write");
            assertThat(settings).noneMatch(setting -> setting.application().equals("qits-edge"));
        }
    }

    /**
     * <b>qits-certificates is told its mode on every boot</b>, because its own default is
     * staging; ACME off is mode {@code off}. And it is the writer from the first deploy on
     * (qits-3273): the seed stack starts it as the writer, so its seed deploy has to keep it one.
     */
    @Test
    void qitsCertificatesGetsItsModeAndIsTheWriterFromTheStart() {
        for (String mode : List.of("production", "staging", "off")) {
            List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                    new DeploymentSettings.Inputs("prod", "qits-dev.eu", 8080, !"off".equals(mode),
                            mode, "hostmaster@qits-dev.eu", "token", "203.0.113.7", List.of(),
                            "pg", "push", "sealing-key-secret",
                        new SourceNames("qits.qits-dev.eu")));

            assertThat(value(settings, "qits-certificates-goservice", "QITS_CERTIFICATES_ACME_MODE"))
                    .as(mode).isEqualTo(mode);
            assertThat(value(settings, "qits-certificates-goservice", "QITS_CERTIFICATES_ACME_WRITER"))
                    .as(mode).isEqualTo("true");
            // No edge is deployed, so no edge row is written (qits-3273).
            assertThat(keys(settings)).as(mode).noneMatch(key -> key.startsWith("qits-edge "));
        }
    }

    /** A blank password is a bug in the run, never a row: it would deploy a database nobody opens. */
    @Test
    void aMissingRequiredValueStopsRatherThanWritingAnEmptyRow() {
        assertThatThrownBy(() -> DeploymentSettings.of(new DeploymentSettings.Inputs("prod",
                "qits-dev.eu", 8080, true, "production", "a@b", "", "203.0.113.7", List.of(), null, "push", "sealing-key-secret",
                        new SourceNames("qits.qits-dev.eu"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("QITS_PLATFORM_DEPLOYMENTS_POSTGRES_ADMIN_PASSWORD")
                .hasMessageNotContaining("push");
    }

    /**
     * <b>An application's credential is a resource the deployer injects, never a setting.</b> A
     * row would be written after the injected triple, win, and outlive every rotation of it.
     */
    @Test
    void noSettingCarriesAnIdentity() {
        assertThat(keys(DeploymentSettings.of(inputs(9090, List.of("x.qits-dev.eu"), "t"))))
                .noneMatch(key -> key.contains(" QITS_RESOURCE_") || key.contains(" QITS_IDP_CLIENT")
                        || key.contains(" QITS_OIDC_CLIENT_") || key.contains(" QUARKUS_OIDC_CLIENT_"));
    }

    /**
     * <b>Every row names an application a {@code deployments.yml} declares</b> (qits-4836). The
     * deployer stores a row for any name and says nothing, so a row for {@code qits-certificates}
     * left the deployed qits-certificates-goservice on its default, which orders nothing. The names
     * are the estate fixture's; {@code SeedSiblingsTest} asks the siblings' real files the same.
     */
    @Test
    void everyRowNamesAnApplicationADeploymentsYmlDeclares() {
        Estate estate = EstateFixture.estate();
        List<String> declared = estate.deploys().stream().map(estate::application).toList();
        // Every optional row too: a port, extra names, a token, sources of another domain.
        List<DeploymentSettings.Setting> settings = DeploymentSettings.of(
                new DeploymentSettings.Inputs("prod", "qits-dev.eu", 9090, true, "production",
                        "a@b", "t", "203.0.113.7", List.of("x.qits-dev.eu"), "pg", "push", "key",
                        new SourceNames("qits.example.org")));

        assertThat(settings).extracting(DeploymentSettings.Setting::key)
                .contains("QITS_CERTIFICATES_ACME_ADDITIONAL_NAMES", SourceNames.GO_MODULE_PREFIX_KEY);
        assertThat(settings).extracting(DeploymentSettings.Setting::application)
                .isSubsetOf(declared);
    }

    /**
     * <b>Nothing writes qits-configuration, and nothing points the deployer at it.</b> The service
     * is retired (qits-1396): its import door, the flip variable and its wire alias would each be a
     * boot that waits on, or writes into, a service that is no longer deployed.
     */
    @Test
    void nothingInTheProgramWritesOrDialsQitsConfiguration() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.startsWith("*") || line.startsWith("//") || line.startsWith("/*")) {
                        continue;
                    }
                    if (line.contains("/configuration/api") || line.contains("/configuration/q")
                            || line.contains("QITS_PLATFORM_DEPLOYMENTS_EXTRAS_URL")
                            || line.contains("\"configuration\"")
                            || line.contains("qits-configuration")) {
                        offenders.add(file + ":" + (i + 1) + ": " + line);
                    }
                }
            }
        }
        assertThat(offenders).isEmpty();
        assertThat(PlatformModel.CORE).doesNotContain("configuration");
        // Retired with its submodules: the derivation has neither, because the wrapper has neither.
        assertThat(EstateFixture.estate().repos()).doesNotContain("configuration",
                "spa-configuration");
    }

    private static String value(List<DeploymentSettings.Setting> settings, String application,
            String key) {
        return settings.stream()
                .filter(s -> s.application().equals(application) && s.key().equals(key))
                .map(DeploymentSettings.Setting::value)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + application + " " + key));
    }
}

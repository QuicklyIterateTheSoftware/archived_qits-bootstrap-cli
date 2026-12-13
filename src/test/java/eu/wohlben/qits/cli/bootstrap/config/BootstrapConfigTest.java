package eu.wohlben.qits.cli.bootstrap.config;

import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The knobs arrive the way the script's did: as environment names, from a {@code .env} file in the
 * working directory or from the real environment. Quarkus reads that file as an environment
 * source, so this proves the same conversion the running program relies on.
 */
class BootstrapConfigTest {

    private static BootstrapConfig from(Map<String, String> env) {
        return TestConfig.from(env);
    }

    /**
     * <b>The build concurrency is unset by default and COMPUTED, and an operator's value wins.</b>
     * The formula is {@link eu.wohlben.qits.cli.bootstrap.platform.TargetSlots}'s and is tested
     * there; what is proved here is that {@code QITS_CI_CONCURRENT_BUILDS} reaches this knob at all
     * — the override exists because the number that has to be right is the one on the host.
     */
    @Test
    void ciConcurrentBuildsIsComputedUnlessAnOperatorSaysOtherwise() {
        assertThat(from(Map.of()).ciConcurrentBuilds()).isEmpty();
        assertThat(from(Map.of()).ciConcurrentBuildsEffective()).isGreaterThanOrEqualTo(1);

        BootstrapConfig pinned = from(Map.of("QITS_CI_CONCURRENT_BUILDS", "4"));

        assertThat(pinned.ciConcurrentBuilds()).contains(4);
        assertThat(pinned.ciConcurrentBuildsEffective()).isEqualTo(4);
    }

    @Test
    void defaultsMatchTheScriptsDefaults() {
        BootstrapConfig config = from(Map.of());

        assertThat(config.port()).isEqualTo(8080);
        // 8083 is the git host's old door, kept as the number to reopen by hand. The registry's
        // and the mirror's (8081, 8082) are no knobs at all: nothing of a boot publishes them.
        assertThat(config.gitHostPort()).isEqualTo(8083);
        // NO POSTGRES PORT KNOB. The platform's postgres publishes nothing: every consumer dials
        // the wire alias on 5432, this CLI included.
        // qits-certificates on qits-net, with its path prefix (qits-3273): no edge any more.
        assertThat(config.certificatesUrl())
                .isEqualTo("http://prod-qits-certificates-goservice:8080/certificates");
        // No default — and unset is REFUSED before a run starts, so there is nothing to default.
        assertThat(config.domain()).isEmpty();
        // Mandatory beside the domain, so there is nothing to default it to either.
        assertThat(config.publicIp()).isEmpty();
        // STAGING by default: the first order is the one most likely to meet a delegation the world
        // has not seen yet, and production counts failed orders per domain per week.
        assertThat(config.acmeMode()).isEqualTo("staging");
        // No default value, because the default is DERIVED: hostmaster@<domain>, the same role the
        // zone's SOA already names.
        assertThat(config.acmeEmail()).isEmpty();
        assertThat(config.dnsHetznerToken()).isEmpty();
        assertThat(config.dnsHetznerSecret()).isEmpty();
        assertThat(config.pushToken()).isEqualTo("local-dev");
        assertThat(config.machineAuth()).isTrue();
        assertThat(config.skipBuild()).isFalse();
        // The host settings this program owns are on unless a person says otherwise.
        assertThat(config.hostOom()).isTrue();
        assertThat(config.hostBbr()).isTrue();
        // RESTORE IS THE DEFAULT: a boot deploys each deployable's newest release tag, and
        // shipping the local mains takes saying --ship-mains.
        assertThat(config.shipMains()).isFalse();
        // The platform's own events are followed by default: free when nothing answers, and for
        // most of a bootstrap nothing does.
        assertThat(config.eventsFeed()).isTrue();
        assertThat(config.deployTimeout()).isEqualTo(Duration.ofHours(1));
        assertThat(config.envName()).isEqualTo("prod");
        assertThat(config.orgUrl()).isEqualTo("https://github.com/QuicklyIterateTheSoftware");
        // No default: unset means "find it by walking up from here" (WrapperDir), not ".".
        assertThat(config.wrapperDir()).isEmpty();
    }

    @Test
    void everyKnobIsSetByItsEnvironmentName() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("QITS_PORT", "9090");
        env.put("QITS_GIT_HOST_PORT", "9093");
        env.put("QITS_DOMAIN", "qits-dev.eu");
        env.put("QITS_PUBLIC_IP", "203.0.113.7");
        env.put("QITS_ACME_MODE", "production");
        env.put("QITS_ACME_EMAIL", "ops@qits-dev.eu");
        env.put("QITS_PUSH_TOKEN", "not-local-dev");
        env.put("QITS_SKIP_BUILD", "1");
        env.put("QITS_SHIP_MAINS", "1");
        env.put("QITS_MACHINE_AUTH", "0");
        env.put("QITS_DEPLOY_TIMEOUT", "600");
        env.put("QITS_WRAPPER_DIR", "/home/me/code/qits-qits");
        env.put("QITS_SRC", "/tmp/sources");
        env.put("QITS_ENV_NAME", "preprod");
        env.put("QITS_EVENTS_FEED", "0");
        env.put("QITS_HOST_OOM", "0");
        env.put("QITS_HOST_BBR", "0");

        BootstrapConfig config = from(env);

        assertThat(config.port()).isEqualTo(9090);
        assertThat(config.gitHostPort()).isEqualTo(9093);
        assertThat(config.domain()).contains("qits-dev.eu");
        assertThat(config.publicIp()).contains("203.0.113.7");
        assertThat(config.acmeMode()).isEqualTo("production");
        assertThat(config.acmeEmail()).contains("ops@qits-dev.eu");
        assertThat(config.pushToken()).isEqualTo("not-local-dev");
        // The script's knobs are 1 and 0, not true and false.
        assertThat(config.skipBuild()).isTrue();
        assertThat(config.shipMains()).isTrue();
        assertThat(config.machineAuth()).isFalse();
        assertThat(config.eventsFeed()).isFalse();
        assertThat(config.hostOom()).isFalse();
        assertThat(config.hostBbr()).isFalse();
        assertThat(config.deployTimeout()).isEqualTo(Duration.ofMinutes(10));
        assertThat(config.wrapperDir()).contains("/home/me/code/qits-qits");
        assertThat(config.src()).isEqualTo("/tmp/sources");
        assertThat(config.envName()).isEqualTo("preprod");
    }

    /**
     * <b>The derived addresses are wire aliases and no longer follow the ports.</b> This CLI runs
     * as a container on qits-net, so it dials what every other member dials; the published ports
     * stay configurable because the generated files and a person's browser still use them.
     */
    @Test
    void theDerivedAddressesAreWireAliasesWhateverThePortsAre() {
        BootstrapConfig config = from(Map.of("QITS_PORT", "9090", "QITS_GIT_HOST_PORT", "9093",
                "QITS_ENV_NAME", "preprod"));

        // THE BYTE PLANE'S THREE ADDRESSES, and all three carry the environment name now. The store
        // and the git host have since the split; the cache is still a PLATFORM service — one
        // instance for the estate — and its address gained the qualifier anyway, which is the
        // platform-service retirement seen from the address side.
        assertThat(config.artifactsUrl())
                .isEqualTo("http://preprod-qits-artifacts-goservice:8080/artifacts");
        assertThat(config.gitHostUrl()).isEqualTo("http://preprod-qits-githost-goservice:8080/git");
        // TWO PREFIXES, one service. /git is the wire protocol, which git holds opaque; /githost is
        // the service's own root, and its API and health live there. A health poll at /git/q is a
        // 404 now.
        assertThat(config.gitHostApiUrl())
                .isEqualTo("http://preprod-qits-githost-goservice:8080/githost");
        // Scheme, host and port with NO path: this service answers under /mirror/q for health and
        // under the registries' own literals for content, so each caller appends what it wants.
        assertThat(config.mirrorUrl()).isEqualTo("http://preprod-qits-mirror:8080");
        // Seed services are reached at fixed aliases before deployment endpoints are projected.
        assertThat(config.ciUrl()).isEqualTo("http://preprod-qits-ci:8080/ci");
        // AND EVERY ADDRESS CARRIES THE TIER NOW, the platform plane's included. These four were
        // the exceptions until the platform-service concept began to be retired: the deployer, the
        // bus and the store moved to the platform plane and answered to a bare name, and the cache
        // never left it. qits-deployments gives a platform service the <env>-<app> alias BESIDE
        // its bare name and recreates a live service that lacks it, so both spellings resolve —
        // which is what lets these four move without a flag day.
        //
        // They stay DERIVED for the reason they always were, and the reason cuts both ways now: a
        // concatenation here could not follow the plane list when an application moved plane,
        // and it cannot follow this either. dialAlias is the one place the qualifier is decided.
        assertThat(config.platformDeploymentsUrl())
                .isEqualTo("http://preprod-qits-deployments:8080/deployments");
        assertThat(config.eventsUrl()).isEqualTo("http://preprod-qits-events-goservice:8080/events");
        // THE IDP'S ADDRESS IS QUALIFIED LIKE EVERY OTHER. Its issuer is no longer this program's
        // concern at all (qits-730): the idp derives its own `iss` from QITS_DOMAIN in code and
        // there is no BootstrapConfig accessor for it any more.
        assertThat(config.idpDialUrl()).isEqualTo("http://preprod-qits-idp:8080/idp");
    }

    /**
     * <b>Names are read right to left, {@code <app>[.<env>].<project>.<domain>}</b>, every label
     * inside the one to its right — so the parent of each application host is the INNERMOST DOOR of
     * this platform's own project — {@code qits.<domain>}, because the {@code qits} project has
     * environments disabled. The project label is mandatory:
     * there is no unqualified application tier and no top-level {@code <env>.<domain>} tier, and
     * the platform is simply the project called {@code qits}. A domain's browser names carry no
     * port.
     * <p>
     * Whether an env label is in it is {@link PlatformModel#innermostDoor}'s choice alone.
     */
    @Test
    void theInnermostDoorOfThePlatformProjectIsTheParentOfEveryServiceHost() {
        BootstrapConfig hosted = from(Map.of("QITS_PORT", "9090", "QITS_ENV_NAME", "dev",
                "QITS_DOMAIN", "qits-dev.eu"));
        assertThat(hosted.domainAuthority()).isEqualTo("qits-dev.eu");
        assertThat(hosted.projectAuthority()).isEqualTo("qits.qits-dev.eu");
        assertThat(hosted.envAuthority()).isEqualTo("qits.qits-dev.eu");
    }

    /**
     * <b>Where a BROWSER arrives.</b> The passkey binding follows it and cannot be told anything
     * else: a credential registered under an rp id asserts on that host and its children only, and
     * an origin the ceremony was not told is refused.
     */
    @Test
    void theBrowsersDoorIsTheProjectDoor() {
        // The door is TLS on THIS PLATFORM'S PROJECT DOOR. It was the apex, and the
        // apex is not a name any more: every application address carries a project label, so an
        // edge pointed at the apex composes nothing and answers an honest 404 instead of a
        // redirect to a name that 404s one hop later.
        BootstrapConfig hosted = from(Map.of("QITS_PORT", "9090", "QITS_ENV_NAME", "dev",
                "QITS_DOMAIN", "qits-dev.eu"));

        assertThat(hosted.publicOrigin()).isEqualTo("https://qits.qits-dev.eu");
        // AND THE RP ID DOES NOT MOVE WITH IT. It is the bare apex, a credential asserts on the rp
        // id and its children, so idp.qits.qits-dev.eu is covered exactly as idp.qits-dev.eu
        // was — and changing it would invalidate every passkey this platform ever registered.
        assertThat(hosted.webauthnRpId()).isEqualTo("qits-dev.eu");
        // THE CEREMONY HAPPENS ON THE IDP'S OWN HOST, not on a door, which serves no /idp path.
        // It is a child of the rp id, so the binding holds.
        assertThat(hosted.idpOrigin()).isEqualTo("https://idp.qits.qits-dev.eu");
    }

    /**
     * <b>The domain stops being optional in exactly one place.</b> A run without one is refused
     * before either half starts, so nothing past the refusal threads an {@code Optional}; a caller
     * that ever runs ahead of it is told the refusal's own words rather than handed a fallback.
     */
    @Test
    void theRequiredDomainIsThePlainValueOrTheRefusal() {
        assertThat(from(Map.of("QITS_DOMAIN", "qits-dev.eu")).requiredDomain())
                .isEqualTo("qits-dev.eu");
        assertThatThrownBy(() -> from(Map.of()).requiredDomain())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(DomainName.missingRefusal(false));
        // And no browser name is composed without one: every accessor goes through it.
        assertThatThrownBy(() -> from(Map.of()).publicOrigin())
                .isInstanceOf(IllegalStateException.class);
    }

    /**
     * <b>The parent a session cookie is shared with, which is the one session value this program
     * still answers.</b> The return-host allow-list used to be derived beside it and rendered into
     * the idp's and the edge's configuration; the two copies drifted apart and sign-in broke, so
     * the allow-list is the services' own business now, derived from the one {@code QITS_DOMAIN}
     * the deployer propagates. What survives here is what the CLOSING REPORT says to a person.
     */
    @Test
    void theSessionCookiesParentIsTheDomain() {
        BootstrapConfig hosted = from(Map.of("QITS_PORT", "9090", "QITS_ENV_NAME", "dev",
                "QITS_DOMAIN", "qits-dev.eu"));

        // A cookie domain is a host: no port, and no leading dot. It is the domain, which parents
        // every project's names and not only this platform's.
        assertThat(hosted.browserSsoCookieDomain()).isEqualTo("qits-dev.eu");
    }

    @Test
    void domainIsAnsweredOnTheCommandLineAndABlankOneIsNotAnAnswer() {
        BootstrapConfig base = from(Map.of("QITS_DOMAIN", "from-env.eu"));

        assertThat(new OverridableConfig(base).domain("from-argv.eu").domain())
                .contains("from-argv.eu");
        assertThat(new OverridableConfig(base).domain(null).domain()).contains("from-env.eu");
        assertThat(new OverridableConfig(base).domain("  ").domain()).contains("from-env.eu");
        // Unset stays unset: there is no default domain to fall back on.
        assertThat(new OverridableConfig(from(Map.of())).domain(null).domain()).isEmpty();
    }

    @Test
    void commandLineAnswersWinOverTheFile() {
        BootstrapConfig base = from(Map.of("QITS_WRAPPER_DIR", "/from/env", "QITS_SKIP_BUILD", "0"));

        BootstrapConfig effective = new OverridableConfig(base)
                .wrapperDir("/from/the/command/line")
                .skipBuild(Boolean.TRUE)
                .shipMains(Boolean.TRUE)
                .tui(Boolean.FALSE);

        assertThat(effective.wrapperDir()).contains("/from/the/command/line");
        assertThat(effective.skipBuild()).isTrue();
        assertThat(effective.shipMains()).isTrue();
        assertThat(effective.tui()).isFalse();
        // Everything not answered on the command line still comes from the file.
        assertThat(effective.port()).isEqualTo(8080);
    }

    @Test
    void anOverrideThatWasNotGivenChangesNothing() {
        BootstrapConfig base = from(Map.of("QITS_WRAPPER_DIR", "/from/env"));

        BootstrapConfig effective = new OverridableConfig(base).wrapperDir(null).skipBuild(null)
                .shipMains(null);

        assertThat(effective.wrapperDir()).contains("/from/env");
        assertThat(effective.skipBuild()).isFalse();
        // Not given on the command line and not in the file: the boot restores.
        assertThat(effective.shipMains()).isFalse();
        assertThat(effective.tui()).isTrue();
    }

    /**
     * {@code --platform-env} names the standing environment, and with it every address the run
     * dials. There is no deploy ref beside it any more — {@code envBranch()} is gone with the
     * branch nothing listens to — so what an override has to move is the wire aliases.
     */
    @Test
    void platformEnvNamesTheEnvironmentAndEveryAddressDerivedFromIt() {
        BootstrapConfig base = from(Map.of());

        BootstrapConfig effective = new OverridableConfig(base).platformEnv("staging");

        assertThat(effective.envName()).isEqualTo("staging");
        assertThat(effective.ciUrl()).isEqualTo("http://staging-qits-ci:8080/ci");
        assertThat(effective.artifactsUrl())
                .isEqualTo("http://staging-qits-artifacts-goservice:8080/artifacts");
    }

    @Test
    void platformEnvOutranksTheEnvFileAndABlankOneDoesNot() {
        BootstrapConfig base = from(Map.of("QITS_ENV_NAME", "from-env"));

        assertThat(new OverridableConfig(base).platformEnv("from-argv").envName())
                .isEqualTo("from-argv");
        // picocli hands an absent option through as null, and a shell wrapper can pass "" for one
        // it did not receive. Neither is an answer.
        assertThat(new OverridableConfig(base).platformEnv(null).envName()).isEqualTo("from-env");
        assertThat(new OverridableConfig(base).platformEnv("  ").envName()).isEqualTo("from-env");
    }
}

package eu.wohlben.qits.cli.bootstrap.config;

import java.time.Duration;
import java.util.Optional;

/**
 * The configured values with a few command-line answers on top. Only the knobs a person changes
 * per invocation are overridable; everything else belongs in {@code .env}, where it is recorded
 * rather than retyped.
 */
public class OverridableConfig implements BootstrapConfig {

    private final BootstrapConfig base;
    private String wrapperDir;
    private Boolean skipBuild;
    private Boolean shipMains;
    private Boolean tui;
    private String platformEnv;
    private String domain;
    private String publicIp;
    private String acmeMode;
    private String acmeEmail;
    private String acmeExtraSans;
    private String androidSigningKey;
    private String androidSigningKeyPasswordFile;
    private String androidSigningKeyOut;

    public OverridableConfig(BootstrapConfig base) {
        this.base = base;
    }

    public OverridableConfig wrapperDir(String value) {
        this.wrapperDir = value;
        return this;
    }

    public OverridableConfig skipBuild(Boolean value) {
        this.skipBuild = value;
        return this;
    }

    /** {@code --ship-mains}; unset is no answer, so {@code .env} keeps it. */
    public OverridableConfig shipMains(Boolean value) {
        this.shipMains = value;
        return this;
    }

    public OverridableConfig tui(Boolean value) {
        this.tui = value;
        return this;
    }

    /** {@code --platform-env}; blank is no answer, so {@code .env} keeps it. */
    public OverridableConfig platformEnv(String value) {
        this.platformEnv = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    /** {@code --domain}; blank is no answer, so {@code .env} keeps it. */
    public OverridableConfig domain(String value) {
        this.domain = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    /** {@code --public-ip}; blank is no answer, so {@code .env} keeps it. */
    public OverridableConfig publicIp(String value) {
        this.publicIp = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    /** {@code --acme-mode}; blank is no answer, so {@code .env} keeps it. */
    public OverridableConfig acmeMode(String value) {
        this.acmeMode = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    /** {@code --acme-email}; blank is no answer, so {@code .env} keeps it. */
    public OverridableConfig acmeEmail(String value) {
        this.acmeEmail = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    /**
     * {@code --acme-extra-san}, repeatable: the option's values joined with commas, which is the
     * one spelling {@link ExtraSans} parses. Blank is no answer, so {@code .env} keeps it.
     */
    public OverridableConfig acmeExtraSans(String value) {
        this.acmeExtraSans = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    /** {@code --android-signing-key}; blank is no answer, so {@code .env} keeps it. */
    public OverridableConfig androidSigningKey(String value) {
        this.androidSigningKey = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    /** {@code --android-signing-key-password-file}; blank is no answer. */
    public OverridableConfig androidSigningKeyPasswordFile(String value) {
        this.androidSigningKeyPasswordFile = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    /** {@code --android-signing-key-out}; blank is no answer. */
    public OverridableConfig androidSigningKeyOut(String value) {
        this.androidSigningKeyOut = value == null || value.isBlank() ? null : value.strip();
        return this;
    }

    @Override
    public Optional<String> wrapperDir() {
        return wrapperDir != null ? Optional.of(wrapperDir) : base.wrapperDir();
    }

    @Override
    public boolean skipBuild() {
        return skipBuild != null ? skipBuild : base.skipBuild();
    }

    @Override
    public boolean hostOom() {
        return base.hostOom();
    }

    @Override
    public boolean hostBbr() {
        return base.hostBbr();
    }

    @Override
    public boolean shipMains() {
        return shipMains != null ? shipMains : base.shipMains();
    }

    /**
     * Delegated and not overridable: this is standing configuration of the MACHINE — a dev loop
     * keeps the warm cache, a server does not — rather than an answer one run gives.
     */
    @Override
    public boolean keepBuilder() {
        return base.keepBuilder();
    }

    @Override
    public boolean tui() {
        return tui != null ? tui : base.tui();
    }

    @Override
    public String orgUrl() {
        return base.orgUrl();
    }

    @Override
    public String src() {
        return base.src();
    }

    @Override
    public int port() {
        return base.port();
    }

    /** The githost's loopback diagnostic port; user Git goes through the edge. */
    @Override
    public int gitHostPort() {
        return base.gitHostPort();
    }

    @Override
    public Optional<String> domain() {
        return domain != null ? Optional.of(domain) : base.domain();
    }

    @Override
    public Optional<String> publicIp() {
        return publicIp != null ? Optional.of(publicIp) : base.publicIp();
    }

    @Override
    public String acmeMode() {
        return acmeMode != null ? acmeMode : base.acmeMode();
    }

    @Override
    public Optional<String> acmeEmail() {
        return acmeEmail != null ? Optional.of(acmeEmail) : base.acmeEmail();
    }

    @Override
    public Optional<String> acmeExtraSans() {
        return acmeExtraSans != null ? Optional.of(acmeExtraSans) : base.acmeExtraSans();
    }

    @Override
    public Optional<String> androidSigningKey() {
        return androidSigningKey != null ? Optional.of(androidSigningKey) : base.androidSigningKey();
    }

    @Override
    public Optional<String> androidSigningKeyPasswordFile() {
        return androidSigningKeyPasswordFile != null ? Optional.of(androidSigningKeyPasswordFile)
                : base.androidSigningKeyPasswordFile();
    }

    @Override
    public Optional<String> androidSigningKeyOut() {
        return androidSigningKeyOut != null ? Optional.of(androidSigningKeyOut)
                : base.androidSigningKeyOut();
    }

    @Override
    public Optional<String> dnsHetznerToken() {
        return base.dnsHetznerToken();
    }

    @Override
    public Optional<String> dnsHetznerSecret() {
        return base.dnsHetznerSecret();
    }

    @Override
    public Duration deployTimeout() {
        return base.deployTimeout();
    }

    @Override
    public Duration releaseTimeout() {
        return base.releaseTimeout();
    }

    @Override
    public Duration maintenanceTimeout() {
        return base.maintenanceTimeout();
    }

    @Override
    public Duration healthTimeout() {
        return base.healthTimeout();
    }

    @Override
    public Duration edgeReadyTimeout() {
        return base.edgeReadyTimeout();
    }

    @Override
    public Duration pollInterval() {
        return base.pollInterval();
    }

    @Override
    public String pushToken() {
        return base.pushToken();
    }

    @Override
    public Optional<String> targetName() {
        return base.targetName();
    }

    @Override
    public boolean machineAuth() {
        return base.machineAuth();
    }

    @Override
    public String envName() {
        return platformEnv != null ? platformEnv : base.envName();
    }

    @Override
    public String logFile() {
        return base.logFile();
    }

    @Override
    public boolean inContainer() {
        return base.inContainer();
    }

    @Override
    public int tailLines() {
        return base.tailLines();
    }

    @Override
    public boolean eventsFeed() {
        return base.eventsFeed();
    }

    @Override
    public boolean web() {
        return base.web();
    }

    @Override
    public int webPort() {
        return base.webPort();
    }

    @Override
    public String webHost() {
        return base.webHost();
    }

    @Override
    public boolean bootstrapIngress() {
        return base.bootstrapIngress();
    }

    @Override
    public boolean bootstrapIngressPublic() {
        return base.bootstrapIngressPublic();
    }

    @Override
    public int bootstrapIngressPort() {
        return base.bootstrapIngressPort();
    }

    @Override
    public String bootstrapIngressBind() {
        return base.bootstrapIngressBind();
    }

    @Override
    public String bootstrapIngressHost() {
        return base.bootstrapIngressHost();
    }

    @Override
    public Duration bootstrapIngressTtl() {
        return base.bootstrapIngressTtl();
    }
}

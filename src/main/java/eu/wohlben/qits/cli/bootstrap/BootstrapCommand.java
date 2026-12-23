package eu.wohlben.qits.cli.bootstrap;

import eu.wohlben.qits.cli.bootstrap.config.Acme;
import eu.wohlben.qits.cli.bootstrap.config.AndroidSigningKey;
import eu.wohlben.qits.cli.bootstrap.config.BootstrapConfig;
import eu.wohlben.qits.cli.bootstrap.config.DomainName;
import eu.wohlben.qits.cli.bootstrap.config.ExtraSans;
import eu.wohlben.qits.cli.bootstrap.config.OverridableConfig;
import eu.wohlben.qits.cli.bootstrap.config.PublicIp;
import eu.wohlben.qits.cli.bootstrap.engine.Phase;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseEngine;
import eu.wohlben.qits.cli.bootstrap.engine.RunResult;
import eu.wohlben.qits.cli.bootstrap.host.DockerLogin;
import eu.wohlben.qits.cli.bootstrap.host.HostLauncher;
import eu.wohlben.qits.cli.bootstrap.phases.Boot;
import eu.wohlben.qits.cli.bootstrap.phases.BootstrapPlan;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.ui.EventFeed;
import eu.wohlben.qits.cli.bootstrap.ui.Ui;
import eu.wohlben.qits.cli.bootstrap.ui.UiFactory;
import io.quarkus.runtime.annotations.CommandLineArguments;
import jakarta.inject.Inject;
import picocli.CommandLine;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * The full boot: hand-build the platform's build and deploy core once, then let the platform
 * deploy every one of its components through its own pipeline.
 * <p>
 * Cost, honestly: every seed image and every pipeline run is a cold GraalVM native build. A first
 * run is measured in hours. What this program adds over the shell script it replaces is that you
 * can see which one of them is running, and what it is doing right now.
 */
@CommandLine.Command(
        name = "bootstrap",
        mixinStandardHelpOptions = true,
        description = "Build the seed, start it, and push the platform through its own pipeline.")
public class BootstrapCommand implements Callable<Integer> {

    @Inject
    BootstrapConfig config;

    /**
     * This run's own arguments, so the host half can relay them verbatim into the container. Taken
     * as they were typed rather than rebuilt from the options above: a flag added later is passed
     * on without anyone remembering to.
     */
    @Inject
    @CommandLineArguments
    String[] args;

    @CommandLine.Option(names = "--wrapper-dir",
            description = "The wrapper repository whose submodule checkouts are the sources.")
    String wrapperDir;

    @CommandLine.Option(names = "--skip-build",
            description = "The seed images and the daemon binary exist; skip to compose and the pushes.")
    Boolean skipBuild;

    /**
     * The dev loop's flag, and the whole of what it changes is where the deploy ref points.
     * <p>
     * A bootstrap RESTORES: every deployable comes back at the commit of its newest release tag.
     * Shipping the mains in your checkouts is the other thing a person may want — it is how this
     * program was used daily — and it now takes saying so, which is the fix for the 2026-08-08
     * accident at the root: an unreleased local main cannot deploy by not being noticed.
     */
    @CommandLine.Option(names = "--ship-mains",
            description = "IGNORED. A deployment is qits/<app>:<version> and an unreleased main "
                    + "has none; every checkout is stood at its release (QITS_SHIP_MAINS).")
    Boolean shipMains;

    @CommandLine.Option(names = "--no-tui",
            description = "Plain sequential output, even on a terminal that could take the live display.")
    boolean noTui;

    /**
     * The standing environment's name, and with it every derived name: the wire alias
     * {@code <name>-qits-<app>} inside every generated address, the deployed container names, and
     * the idp client ids. There is no deploy ref among them any more — a release deploys, and it
     * enters at this environment because it is the designated one.
     * <p>
     * It is also the PLATFORM environment — the one the platform plane is deployed into — which is
     * why the option says so rather than being called {@code --env-name}. Making a different
     * environment the platform one later is a PATCH on the deployer, and is not this.
     * <p>
     * This is a knob for a FIRST boot. Re-bootstrapping with a different name is refused, not
     * honoured as a rename — see the {@code environment} phase.
     */
    @CommandLine.Option(names = "--platform-env", paramLabel = "<name>",
            description = "The standing environment to build the platform in. It holds the "
                    + "platform plane and names every wire alias. Default: prod (QITS_ENV_NAME).")
    String platformEnv;

    /**
     * The domain this platform serves, and REQUIRED: every service is addressed by a subdomain of
     * it, and CI reaches the platform only through those public names. Its dns records are held
     * in a Hetzner zone, written by the edge.
     */
    @CommandLine.Option(names = "--domain", paramLabel = "<domain>",
            description = "The domain to serve: the name every service is addressed under and the "
                    + "edge's certificate is issued for. Required. Its zone must exist at Hetzner; "
                    + "the edge writes the records (QITS_DOMAIN).")
    String domain;

    /**
     * This host's public address, and <b>mandatory with {@link #domain}</b>: it is what the edge
     * writes the node record with, and every public name is a CNAME to that record. The run cannot
     * learn it — it is a container behind a NAT.
     */
    @CommandLine.Option(names = "--public-ip", paramLabel = "<ipv4>",
            description = "This host's public IPv4 address. Mandatory with --domain: it is what "
                    + "the edge writes the node record with (QITS_PUBLIC_IP).")
    String publicIp;

    /**
     * Which Let's Encrypt directory the edge's certificate is ordered from, or {@code off} to keep
     * the placeholder. Staging by default: the first order is the one most likely to meet a
     * record the world has not seen yet, and a failure there costs nothing.
     */
    @CommandLine.Option(names = "--acme-mode", paramLabel = "<mode>",
            description = "staging (default), production or off. Which Let's Encrypt directory the "
                    + "edge's certificate is ordered from (QITS_ACME_MODE).")
    String acmeMode;

    @CommandLine.Option(names = "--acme-email", paramLabel = "<address>",
            description = "The ACME account's contact address. Default: hostmaster@<domain>, the "
                    + "convention for the role that answers for a domain (QITS_ACME_EMAIL).")
    String acmeEmail;

    /**
     * Names the certificate must carry beyond the wildcards the edge derives. Repeatable; the
     * values are joined with commas, which is the spelling {@code .env} uses for the same knob.
     */
    @CommandLine.Option(names = "--acme-extra-san", paramLabel = "<name>",
            description = "An extra name for the edge's certificate, whole or relative to the "
                    + "domain (status.acme). Repeatable. Only for names outside the wildcards "
                    + "the edge derives, which already cover every project "
                    + "(QITS_ACME_EXTRA_SANS).")
    String[] acmeExtraSans;

    /**
     * The platform's Android signing key (qits-2397): a keystore to import, or {@code new}. See
     * {@link AndroidSigningKey}; an estate holding an Android app refuses to run without it.
     */
    @CommandLine.Option(names = "--android-signing-key", paramLabel = "<path>|new",
            description = "The Android signing key: a PKCS#12 keystore to import, or new to make "
                    + "one. Required when the estate holds an Android app "
                    + "(QITS_ANDROID_SIGNING_KEY).")
    String androidSigningKey;

    @CommandLine.Option(names = "--android-signing-key-password-file", paramLabel = "<path>",
            description = "The file holding the keystore's password. Required with a keystore "
                    + "path (QITS_ANDROID_SIGNING_KEY_PASSWORD_FILE).")
    String androidSigningKeyPasswordFile;

    @CommandLine.Option(names = "--android-signing-key-out", paramLabel = "<dir>",
            description = "Where --android-signing-key=new writes the made key and its password, "
                    + "mode 0600. Required with new (QITS_ANDROID_SIGNING_KEY_OUT).")
    String androidSigningKeyOut;

    @Override
    public Integer call() throws Exception {
        BootstrapConfig effective = new OverridableConfig(config)
                .wrapperDir(wrapperDir)
                .skipBuild(skipBuild)
                .shipMains(shipMains)
                .platformEnv(platformEnv)
                .domain(domain)
                .publicIp(publicIp)
                .acmeMode(acmeMode)
                .acmeEmail(acmeEmail)
                .acmeExtraSans(acmeExtraSans == null ? null : String.join(",", acmeExtraSans))
                .androidSigningKey(androidSigningKey)
                .androidSigningKeyPasswordFile(androidSigningKeyPasswordFile)
                .androidSigningKeyOut(androidSigningKeyOut)
                .tui(noTui ? Boolean.FALSE : null);

        // BEFORE either half does anything, and on the host half too: every one of these values
        // LEAVES this machine — into the records the edge writes at Hetzner, and into a
        // certificate request to Let's Encrypt — and none of them is undone by rerunning with the
        // spelling fixed. The pair rule is checked in the same breath: a domain with no address is a
        // name that resolves to nothing, and it is far cheaper to say so here than four hours in.
        // The message is the whole output — no stack trace, since there is no bug here to report.
        try {
            // A boot without a domain can never pass: the platform is addressed by subdomain and
            // CI reaches it only through its public names. Said first, so a missing domain is not
            // reported as a public address given without one.
            String missing = DomainName.missingRefusal(DomainName.of(effective).isPresent());
            if (missing != null) {
                throw new IllegalArgumentException(missing);
            }
            PublicIp.of(effective);
            Acme.mode(effective);
            // The extra SANs leave the machine the same way, inside the same order — and one bad
            // name fails the WHOLE order, taking the names that would have worked with it.
            ExtraSans.of(effective, effective.requiredDomain());
            // And the certificate has to be one this host's runner can trust — which the boot
            // only finds out at the names-ready gate, after the whole local build.
            String refusal = Acme.edgeRunnerRefusal(Acme.mode(effective));
            if (refusal != null) {
                throw new IllegalArgumentException(refusal);
            }
            // Which signing-key options go together, and that a named file is one — on the host
            // half too, where a missing path would otherwise become a root-owned mount point.
            AndroidSigningKey.of(effective);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            return 2;
        }

        // The host half. Every address the phases dial is a wire alias on qits-net or, for a
        // private application, on qits-private (qits-2811), so they only ever run inside the
        // payload image — this builds it and runs this same program in it, and relays whatever
        // exit code comes back.
        if (!effective.inContainer()) {
            return HostLauncher.run(effective, List.of(args), true, System.out);
        }
        DockerLogin.adopt(System.getenv("HOME"));

        try (RunLog log = new RunLog(Path.of(effective.logFile()))) {
            log.section("bootstrap");
            Boot boot = new Boot(effective, log);
            List<Phase> phases = BootstrapPlan.build(boot);
            Ui ui = UiFactory.create(effective, System.out);
            // Ctrl-C in the middle of a four-hour build must still hand the terminal back.
            Thread restore = new Thread(ui::close, "ui-restore");
            Runtime.getRuntime().addShutdownHook(restore);
            // Started with the boot rather than by a phase: the platform's events run across the
            // whole run, and for the first phases there is no service to read them from yet.
            // With the bootstrap's own token once it has one: the deployed qits-events refuses a
            // bare read. A token that cannot be made reads bare, and the feed says it stopped.
            EventFeed feed = EventFeed.start(effective, ui, () -> {
                try {
                    return boot.storeReadAuthorization();
                } catch (RuntimeException noToken) {
                    return null;
                }
            });
            RunResult result;
            try {
                // THROUGH THE BOOT, so the publishing identity goes back even when the run did
                // not finish: a publish that FAILED ends the run before the phase that hands it
                // back, and that is exactly when a credential would otherwise be left standing at
                // the idp. See Boot.runPhases.
                result = boot.runPhases(new PhaseEngine(ui), phases);
            } finally {
                feed.close();
                // The bootstrap edge is deliberately NOT stopped here. It owns the public door
                // while a worker is retried, and only the successful platform-edge cutover takes
                // it down. Its expiry is the recovery path for an abandoned machine.
                try {
                    Runtime.getRuntime().removeShutdownHook(restore);
                } catch (IllegalStateException alreadyShuttingDown) {
                    // Ctrl-C got here first; the hook is doing exactly what it is for.
                }
                ui.close();
            }
            if (ui.live()) {
                boot.state.summary.forEach(System.out::println);
            }
            System.out.println();
            System.out.println("full log: " + log.path().toAbsolutePath());
            return result.exitCode();
        }
    }
}

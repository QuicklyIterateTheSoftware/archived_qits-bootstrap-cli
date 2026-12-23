package eu.wohlben.qits.cli.bootstrap.host;

import eu.wohlben.qits.cli.bootstrap.config.AndroidSigningKey;
import eu.wohlben.qits.cli.bootstrap.config.BootstrapConfig;
import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;
import eu.wohlben.qits.cli.bootstrap.platform.GitModules;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * <b>What a run needs of its host and would otherwise miss hours in</b> (qits-4837). The launcher
 * asks, because it runs on the host: the payload is a container, with a filesystem and a
 * {@code /etc/resolv.conf} of its own. Every refusal is found before the first one is printed, so a
 * person corrects them in one go.
 */
final class HostChecks {

    /** The Android app of the platform's own estate, whose release needs a signing key. */
    static final String ANDROID_APP = "qits-landing-kotlinapp";

    /** An estimate and no measurement, so less than this is a warning and never a refusal. */
    static final long DISK_GB = 200;

    /** {@code qits-buildkitd} is created with {@code --cpuset-cpus 0-3}, which docker refuses below. */
    static final int CPUS = 4;

    private static final long GB = 1_000_000_000L;

    private HostChecks() {
    }

    /** Why this host cannot finish a bootstrap, one entry per reason. {@code root} is {@code /}. */
    static List<String> hostRefusals(Path root, int cpus) {
        List<String> refusals = new ArrayList<>();
        if (cpus < CPUS) {
            refusals.add("this machine has " + cpus + " CPUs, and the build container is pinned to "
                    + CPUS + ". Use a machine with " + CPUS + " or more; 8 are advised.");
        }
        if (!Files.exists(root.resolve("dev/net/tun"))) {
            refusals.add("this machine has no /dev/net/tun, and host-join needs it for the "
                    + "platform's private network. Try `sudo modprobe tun`. A container such as LXC "
                    + "needs the device passed through by its host.");
        }
        if (!splitDns(root)) {
            refusals.add("""
                    this machine does not look names up through systemd-resolved. Docker then cannot \
                    find the platform's private registry, and the first image pull through the \
                    tunnel fails. There is no way without it. On Debian or Ubuntu:
                      sudo apt-get install -y systemd-resolved
                      sudo systemctl enable --now systemd-resolved
                      sudo ln -sf /run/systemd/resolve/stub-resolv.conf /etc/resolv.conf
                      sudo systemctl restart docker
                      resolvectl query github.com
                    If the last one finds nothing, write `DNS=<your provider's nameserver>` under \
                    [Resolve] in /etc/systemd/resolved.conf and run \
                    `sudo systemctl restart systemd-resolved`.""");
        }
        return refusals;
    }

    /**
     * <b>Do the lookups of the host's docker daemon go through systemd-resolved?</b> It sends the
     * platform's names, and only those, into the tunnel ({@code qits-node-tunnel}'s {@code splitDNS},
     * which asks for the same directory). Until the train has deployed qits-egress, qits-dns cannot
     * write the registry's private address into the public zone, so no other resolver knows it. A
     * resolved that runs beside an {@code /etc/resolv.conf} naming other servers is not asked.
     */
    private static boolean splitDns(Path root) {
        if (!Files.isDirectory(root.resolve("run/systemd/resolve"))) {
            return false;
        }
        try {
            return Files.readAllLines(root.resolve("etc/resolv.conf")).stream()
                    .anyMatch(line -> line.strip().matches("nameserver\\s+127\\.0\\.0\\.5[34]"));
        } catch (IOException unreadable) {
            return false;
        }
    }

    /**
     * Why the Android signing key would stop this run. Whether an estate holds an app is read off
     * its checkouts by {@code android-signing-key-check}; before there are any, this knows the
     * platform's own app by name, in the wrapper's {@code .gitmodules} or, on a cold start, in the
     * default org. Any other estate is left to that phase.
     */
    static Optional<String> keyRefusal(BootstrapConfig config, Path wrapper) throws IOException {
        BootstrapState recorded = new BootstrapState(wrapper.resolve(BootstrapState.FILE_NAME));
        recorded.read();
        AndroidSigningKey key;
        try {
            key = AndroidSigningKey.asked(config, recorded);
        } catch (IllegalArgumentException refused) {
            return Optional.of(refused.getMessage());
        }
        return switch (key.mode()) {
            case NEW -> Optional.empty();
            case IMPORT -> unusable(key);
            case NONE -> {
                boolean app = Files.isRegularFile(wrapper.resolve(GitModules.FILE))
                        ? GitModules.of(wrapper).declaresAny(List.of(ANDROID_APP))
                        : BootstrapConfig.ORG_URL.equals(config.orgUrl());
                yield app ? Optional.of(AndroidSigningKey.refusal(ANDROID_APP) + " The README's "
                        + "Trial section has the commands that make one.") : Optional.empty();
            }
        };
    }

    /** Opened here as qits-release opens it hours later: its password, one key, one certificate. */
    private static Optional<String> unusable(AndroidSigningKey key) {
        try (InputStream in = Files.newInputStream(key.keystore())) {
            char[] password = Files.readString(key.passwordFile()).replaceAll("[\\r\\n]+$", "")
                    .toCharArray();
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(in, password);
            List<String> aliases = Collections.list(store.aliases());
            if (aliases.size() == 1 && store.isKeyEntry(aliases.getFirst())
                    && store.getCertificateChain(aliases.getFirst()).length == 1) {
                return Optional.empty();
            }
            return Optional.of("the Android signing key " + key.keystore() + " must hold exactly "
                    + "one private key and its one certificate.");
        } catch (IOException | GeneralSecurityException refused) {
            return Optional.of("the Android signing key " + key.keystore() + " does not open with "
                    + "the password in " + key.passwordFile() + ": " + refused.getMessage());
        }
    }

    /** What a person should know before the run starts and may decide to go on with. */
    static List<String> warnings(BootstrapConfig config, Path wrapper, long freeBytes) {
        List<String> warnings = new ArrayList<>();
        // On a rerun the platform itself fills the disk, and the key was made or is about to be.
        if (Files.exists(wrapper.resolve(BootstrapState.FILE_NAME))) {
            return warnings;
        }
        if (freeBytes < DISK_GB * GB) {
            warnings.add("docker has " + freeBytes / GB + " GB of free disk. A bootstrap is "
                    + "estimated to need about " + DISK_GB + " GB; that figure is not measured.");
        }
        if (AndroidSigningKey.of(config).mode() == AndroidSigningKey.Mode.NEW) {
            warnings.add("QITS_ANDROID_SIGNING_KEY=new stops this run after seed-deploy-release, "
                    + "hours in, until you run again with the key it made. A key you make "
                    + "yourself beforehand avoids that stop: see the README's Trial section.");
        }
        return warnings;
    }

    /** The free bytes where docker keeps its data, or of the nearest directory above it. */
    static long freeBytes(String dockerRoot) throws IOException {
        Path dir = Path.of(dockerRoot.isBlank() ? "/" : dockerRoot);
        while (!Files.exists(dir)) {
            dir = dir.getParent();
        }
        return Files.getFileStore(dir).getUsableSpace();
    }
}

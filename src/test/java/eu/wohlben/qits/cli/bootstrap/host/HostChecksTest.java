package eu.wohlben.qits.cli.bootstrap.host;

import eu.wohlben.qits.cli.bootstrap.config.BootstrapConfig;
import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** What the launcher says of its host before anything is built (qits-4837). */
class HostChecksTest {

    private static final long PLENTY = 500_000_000_000L;

    @TempDir
    Path temp;

    private Path root;
    private Path wrapper;

    /** A host that is fit for a bootstrap; each test takes one thing away. */
    @BeforeEach
    void aFitHost() throws IOException {
        root = temp.resolve("root");
        wrapper = temp.resolve("qits-qits");
        Files.createDirectories(root.resolve("dev/net"));
        Files.createFile(root.resolve("dev/net/tun"));
        Files.createDirectories(root.resolve("run/systemd/resolve"));
        Files.createDirectories(root.resolve("etc"));
        resolvConf("# stub\nnameserver 127.0.0.53\noptions edns0 trust-ad\n");
    }

    private void resolvConf(String text) throws IOException {
        Files.writeString(root.resolve("etc/resolv.conf"), text);
    }

    private static BootstrapConfig anotherEstate() {
        return TestConfig.from(Map.of("QITS_ORG_URL", "https://git.example/acme"));
    }

    private static BootstrapConfig importing(Path keystore, Path password) {
        return TestConfig.from(Map.of("QITS_ANDROID_SIGNING_KEY", keystore.toString(),
                "QITS_ANDROID_SIGNING_KEY_PASSWORD_FILE", password.toString()));
    }

    private String said;

    private boolean fit(BootstrapConfig config, int cpus, long free) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean fit = HostLauncher.hostFit(config, wrapper, root, cpus, free,
                new PrintStream(out, true, StandardCharsets.UTF_8));
        said = out.toString(StandardCharsets.UTF_8);
        return fit;
    }

    @Test
    void aFitHostIsToldNothing() throws IOException {
        assertThat(fit(anotherEstate(), 4, PLENTY)).isTrue();
        assertThat(said).isEmpty();
    }

    @Test
    void aHostWithoutTheTunDeviceIsRefused() throws IOException {
        Files.delete(root.resolve("dev/net/tun"));

        assertThat(fit(anotherEstate(), 8, PLENTY)).isFalse();
        assertThat(said).contains("/dev/net/tun").contains("modprobe tun");
    }

    @Test
    void aHostWithoutSystemdResolvedIsRefusedWithTheCommandsThatInstallIt() throws IOException {
        Files.delete(root.resolve("run/systemd/resolve"));
        resolvConf("nameserver 192.0.2.1\n");

        assertThat(fit(anotherEstate(), 8, PLENTY)).isFalse();
        assertThat(said).contains("apt-get install -y systemd-resolved")
                .contains("systemctl enable --now systemd-resolved")
                .contains("stub-resolv.conf /etc/resolv.conf");
    }

    /** It runs and nobody asks it: docker reads the servers in /etc/resolv.conf. */
    @Test
    void aResolvedThatResolvConfPassesByIsRefusedToo() throws IOException {
        resolvConf("nameserver 192.0.2.1\n# nameserver 127.0.0.53\n");

        assertThat(fit(anotherEstate(), 8, PLENTY)).isFalse();
        assertThat(said).contains("systemd-resolved");
    }

    @Test
    void fewerCpusThanTheBuildContainerIsPinnedToAreRefused() throws IOException {
        assertThat(fit(anotherEstate(), 2, PLENTY)).isFalse();
        assertThat(said).contains("has 2 CPUs");
    }

    @Test
    void everyReasonIsNamedInOneRun() throws IOException {
        Files.delete(root.resolve("dev/net/tun"));
        resolvConf("nameserver 192.0.2.1\n");

        assertThat(fit(TestConfig.from(Map.of()), 2, PLENTY)).isFalse();
        assertThat(said.lines().filter(line -> line.startsWith("refused: "))).hasSize(4);
    }

    @Test
    void littleDiskIsAWarningOnAFirstBootOnly() throws IOException {
        assertThat(fit(anotherEstate(), 8, 80_000_000_000L)).isTrue();
        assertThat(said).contains("80 GB of free disk").contains("200 GB");

        Files.createDirectories(wrapper);
        Files.writeString(wrapper.resolve(BootstrapState.FILE_NAME), "A=b\n");
        assertThat(fit(anotherEstate(), 8, 80_000_000_000L)).isTrue();
        assertThat(said).isEmpty();
    }

    @Test
    void theDiskIsReadAboveADirectoryThatIsNotThere() throws IOException {
        assertThat(HostChecks.freeBytes(temp.resolve("no/such/root").toString())).isPositive();
    }

    // --- the Android signing key -------------------------------------------------------------------

    @Test
    void aColdStartOfThePlatformsOwnEstateNeedsTheKeyNamed() throws IOException {
        assertThat(fit(TestConfig.from(Map.of()), 8, PLENTY)).isFalse();
        assertThat(said).contains(HostChecks.ANDROID_APP).contains("--android-signing-key");
    }

    @Test
    void aWrapperOnThisHostSaysWhetherItHoldsTheApp() throws IOException {
        Files.createDirectories(wrapper);
        Files.writeString(wrapper.resolve(".gitmodules"), "[submodule \"other\"]\n"
                + "\tpath = components/other/other\n\turl = ../other.git\n");
        assertThat(fit(TestConfig.from(Map.of()), 8, PLENTY)).isTrue();

        Files.writeString(wrapper.resolve(".gitmodules"), "[submodule \"" + HostChecks.ANDROID_APP
                + "\"]\n\tpath = components/qits-landing/" + HostChecks.ANDROID_APP
                + "\n\turl = ../" + HostChecks.ANDROID_APP + ".git\n");
        assertThat(fit(TestConfig.from(Map.of()), 8, PLENTY)).isFalse();
    }

    @Test
    void aRecordedKeyIsAnAnswerAndAMissingFileOfItIsNot() throws Exception {
        Path[] key = readmeKey();
        Files.createDirectories(wrapper);
        BootstrapState state = new BootstrapState(wrapper.resolve(BootstrapState.FILE_NAME));
        state.put(BootstrapState.ANDROID_SIGNING_KEY, key[0].toString());
        state.put(BootstrapState.ANDROID_SIGNING_KEY_PASSWORD_FILE, key[1].toString());
        state.write();
        assertThat(fit(TestConfig.from(Map.of()), 8, PLENTY)).isTrue();

        Files.delete(key[0]);
        assertThat(fit(TestConfig.from(Map.of()), 8, PLENTY)).isFalse();
        assertThat(said).contains("which is not a file");
    }

    @Test
    void aMadeKeyStopsTheRunLateAndIsSaidAtTheStart() throws IOException {
        assertThat(fit(TestConfig.from(Map.of("QITS_ANDROID_SIGNING_KEY", "new",
                "QITS_ANDROID_SIGNING_KEY_OUT", temp.toString())), 8, PLENTY)).isTrue();
        assertThat(said).contains("stops this run after seed-deploy-release");
    }

    @Test
    void theKeyTheReadmeMakesIsTakenAndAnotherPasswordIsNot() throws Exception {
        Path[] key = readmeKey();
        assertThat(fit(importing(key[0], key[1]), 8, PLENTY)).isTrue();

        Files.writeString(key[1], "another password\n");
        assertThat(fit(importing(key[0], key[1]), 8, PLENTY)).isFalse();
        assertThat(said).contains("does not open");
    }

    /** The README's own keytool command, run as it is written there, with this JVM's keytool. */
    private Path[] readmeKey() throws Exception {
        Matcher command = Pattern.compile("^ *(keytool -genkeypair(?:.*\\\\\\n)*.*)$",
                Pattern.MULTILINE).matcher(Files.readString(Path.of("README.md")));
        assertThat(command.find()).isTrue();
        Path password = Files.writeString(temp.resolve("qits-android-signing.password"),
                "0123456789abcdef\n");
        ProcessBuilder shell = new ProcessBuilder("sh", "-c", command.group(1))
                .directory(temp.toFile()).redirectErrorStream(true);
        shell.environment().merge("PATH", Path.of(System.getProperty("java.home"), "bin") + ":",
                (path, jdk) -> jdk + path);
        Process keytool = shell.start();
        String output = new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(keytool.waitFor()).as(output).isZero();
        return List.of(temp.resolve("qits-android-signing.p12"), password).toArray(Path[]::new);
    }
}

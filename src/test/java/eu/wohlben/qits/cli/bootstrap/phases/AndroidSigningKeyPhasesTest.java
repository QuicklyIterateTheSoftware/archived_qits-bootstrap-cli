package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.bootstrap.graph.manifest.GitmodulesParser;
import eu.wohlben.qits.bootstrap.graph.manifest.RepositoryFiles;
import eu.wohlben.qits.cli.bootstrap.config.AndroidSigningKey;
import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;
import eu.wohlben.qits.cli.bootstrap.platform.CheckoutProjectSource;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Android signing key's two phases (qits-2397): the refusal on an estate holding an app, and
 * each branch of settling the key against qits-release's doors. Nothing here reaches a platform:
 * the doors are canned, and no real key is made.
 */
class AndroidSigningKeyPhasesTest {

    private static final String KEY = "http://prod-qits-release:8080/release/api/signing-keys/android";
    private static final String STORED = "02:FE:EF:64:91:37:29:1D:6A:12:4C:FD:8D:1A:0E:D9:FC:00:0D:B8"
            + ":C6:13:61:04:07:A3:20:37:F3:77:59:18";
    private static final String OTHER = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD"
            + ":EE:FF:00:11:22:33:44:55:66:77:88:99";

    @TempDir
    Path temp;

    private Boot boot(CannedHttp http, Map<String, String> env) {
        Map<String, String> config = new HashMap<>(env);
        config.put("QITS_SRC", temp.resolve("src").toString());
        Boot boot = new Boot(TestConfig.from(config), new RunLog(temp.resolve("run.log")),
                new ScriptedRunner(command -> ScriptedRunner.ok()), http);
        boot.state.wrapperDir = temp;
        boot.state.bootstrapClientId = "qits-bootstrap";
        boot.state.bootstrapSecret = "bootstrap-secret";
        return boot;
    }

    private static CannedHttp http() {
        return PipelinePhasesTest.commissioning(new CannedHttp());
    }

    /** One repository, {@code qits-demo-app}, whose release.yml names {@code archetype}. */
    private static CheckoutProjectSource.Checkouts estate(String archetype) {
        String gitmodules = """
                [submodule "qits-demo-app"]
                	path = components/qits-demo/qits-demo-app
                	url = ../qits-demo-app.git
                """;
        RepositoryFiles files = new RepositoryFiles() {
            @Override
            public List<String> paths() {
                return List.of(".config/qits/release.yml");
            }

            @Override
            public Optional<String> read(String path) {
                return ".config/qits/release.yml".equals(path)
                        ? Optional.of("archetype: " + archetype + "\n") : Optional.empty();
            }

            @Override
            public Map<String, String> gitlinks() {
                return Map.of();
            }
        };
        return new CheckoutProjectSource.Checkouts() {
            @Override
            public String gitmodules() {
                return gitmodules;
            }

            @Override
            public RepositoryFiles files(GitmodulesParser.Submodule submodule) {
                return files;
            }
        };
    }

    private Path[] keystore() throws Exception {
        Path ks = Files.writeString(temp.resolve("release.p12"), "not-really-a-keystore");
        Path pw = Files.writeString(temp.resolve("release.password"), "hunter2\n");
        return new Path[] {ks, pw};
    }

    private Map<String, String> importing(Path[] files) {
        return Map.of("QITS_ANDROID_SIGNING_KEY", files[0].toString(),
                "QITS_ANDROID_SIGNING_KEY_PASSWORD_FILE", files[1].toString());
    }

    private static String dto(String fingerprint, String source) {
        return "{\"kind\":\"android\",\"certificateSha256\":\"" + fingerprint + "\",\"source\":\""
                + source + "\",\"createdAt\":\"2026-01-01T00:00:00Z\",\"createdBy\":\"a-person\"}";
    }

    private BootstrapState recorded() throws Exception {
        BootstrapState state = new BootstrapState(temp.resolve(BootstrapState.FILE_NAME));
        state.read();
        return state;
    }

    // --- the refusal -------------------------------------------------------------------------------

    @Test
    void anEstateHoldingAnAndroidAppRefusesWithoutTheOption() {
        Boot boot = boot(http(), Map.of());
        boot.deriveEstateFrom(estate("android-app"));

        assertThatThrownBy(() -> new AndroidSigningKeyPhases(boot).check().action()
                .run(new Recorder()))
                .hasMessage("the estate holds an Android app (qits-demo-app): pass "
                        + "--android-signing-key=<path> to reuse its key, or "
                        + "--android-signing-key=new to make one. Apps signed with one key can "
                        + "never be updated by another.");
    }

    @Test
    void anEstateHoldingAnAndroidAppPassesWithTheOption() throws Exception {
        Boot boot = boot(http(), Map.of("QITS_ANDROID_SIGNING_KEY", "new",
                "QITS_ANDROID_SIGNING_KEY_OUT", temp.resolve("out").toString()));
        boot.deriveEstateFrom(estate("android-app"));

        new AndroidSigningKeyPhases(boot).check().action().run(new Recorder());
    }

    @Test
    void anEstateHoldingAnAndroidAppPassesWithARecordedImport() throws Exception {
        Path[] files = keystore();
        BootstrapState state = recorded();
        state.put(BootstrapState.ANDROID_SIGNING_KEY, files[0].toString());
        state.put(BootstrapState.ANDROID_SIGNING_KEY_PASSWORD_FILE, files[1].toString());
        state.write();
        Boot boot = boot(http(), Map.of());
        boot.deriveEstateFrom(estate("android-app"));

        new AndroidSigningKeyPhases(boot).check().action().run(new Recorder());
    }

    @Test
    void anEstateWithoutAnAndroidAppNeedsNoKeyAndMakesNone() throws Exception {
        CannedHttp http = http();
        Boot boot = boot(http, Map.of());
        boot.deriveEstateFrom(estate("java-service"));

        new AndroidSigningKeyPhases(boot).check().action().run(new Recorder());
        new AndroidSigningKeyPhases(boot).settle().action().run(new Recorder());

        assertThat(http.calls).noneMatch(call -> call.contains("/signing-keys/"));
    }

    // --- <path>: import ----------------------------------------------------------------------------

    @Test
    void aKeystorePathIsImportedAndRemembered() throws Exception {
        Path[] files = keystore();
        CannedHttp http = http().answer("PUT " + KEY + "/keystore", 201, dto(STORED, "imported"));
        Recorder ctx = new Recorder();

        new AndroidSigningKeyPhases(boot(http, importing(files))).settle().action().run(ctx);

        assertThat(http.bodies.get("PUT " + KEY + "/keystore")).isEqualTo("{\"keystore\":\""
                + Base64.getEncoder().encodeToString("not-really-a-keystore".getBytes(
                        StandardCharsets.UTF_8)) + "\",\"password\":\"hunter2\"}");
        assertThat(http.headers.get("PUT " + KEY + "/keystore"))
                .containsEntry("Authorization", "Bearer publish-token");
        assertThat(ctx.logs).anyMatch(line -> line.contains("imported") && line.contains(STORED));
        BootstrapState state = recorded();
        assertThat(state.value(BootstrapState.ANDROID_SIGNING_KEY)).contains(files[0].toString());
        assertThat(state.value(BootstrapState.ANDROID_SIGNING_KEY_PASSWORD_FILE))
                .contains(files[1].toString());
        assertThat(String.join("\n", ctx.logs)).doesNotContain("hunter2");
    }

    @Test
    void theSameKeyAlreadyStoredIsANoOp() throws Exception {
        Path[] files = keystore();
        CannedHttp http = http().answer("PUT " + KEY + "/keystore", 200, dto(STORED, "generated"));
        Recorder ctx = new Recorder();

        new AndroidSigningKeyPhases(boot(http, importing(files))).settle().action().run(ctx);

        assertThat(http.calls).filteredOn(call -> call.contains("/signing-keys/"))
                .containsExactly("PUT " + KEY + "/keystore");
        assertThat(ctx.logs).anyMatch(line -> line.contains("holds this key already")
                && line.contains(STORED));
        assertThat(recorded().value(BootstrapState.ANDROID_SIGNING_KEY))
                .contains(files[0].toString());
    }

    @Test
    void aDifferentKeyStopsTheRunNamingBothFingerprints() throws Exception {
        Path[] files = keystore();
        CannedHttp http = http().answer("PUT " + KEY + "/keystore", 409,
                "{\"code\":\"signing-key-differs\",\"message\":\"Another Android signing key is "
                        + "stored (" + STORED + "); this keystore holds " + OTHER + ".\"}");

        assertThatThrownBy(() -> new AndroidSigningKeyPhases(boot(http, importing(files))).settle()
                .action().run(new Recorder()))
                .hasMessageContaining(STORED).hasMessageContaining(OTHER)
                .hasMessageContaining("never replaced");
        assertThat(recorded().value(BootstrapState.ANDROID_SIGNING_KEY)).isEmpty();
    }

    // --- new ---------------------------------------------------------------------------------------

    @Test
    void newMakesExportsWritesTheFilesAndStops() throws Exception {
        Path out = temp.resolve("keys");
        String keystore = Base64.getEncoder().encodeToString(new byte[] {1, 2, 3});
        CannedHttp http = http().answer("GET " + KEY, 404,
                        "{\"code\":\"no-signing-key\",\"message\":\"No Android signing key is stored.\"}")
                .answer("POST " + KEY, 201, dto(STORED, "generated"))
                .answer("POST " + KEY + "/export", 200, "{\"keystore\":\"" + keystore
                        + "\",\"password\":\"made-password\",\"alias\":\"qits-release\","
                        + "\"certificateSha256\":\"" + STORED + "\"}");
        Recorder ctx = new Recorder();
        Boot boot = boot(http, Map.of("QITS_ANDROID_SIGNING_KEY", "new",
                "QITS_ANDROID_SIGNING_KEY_OUT", out.toString()));

        assertThatThrownBy(() -> new AndroidSigningKeyPhases(boot).settle().action().run(ctx))
                .hasMessageContaining(STORED)
                .hasMessageContaining("copy both files somewhere safe outside this machine, then "
                        + "run again with --android-signing-key=" + out.resolve(
                                AndroidSigningKey.KEYSTORE_FILE)
                        + " --android-signing-key-password-file=" + out.resolve(
                                AndroidSigningKey.PASSWORD_FILE))
                // Left in .env beside the path, it refuses the rerun this message asks for.
                .hasMessageContaining("delete QITS_ANDROID_SIGNING_KEY_OUT");

        assertThat(http.bodies.get("POST " + KEY)).isNull();
        assertThat(http.bodies.get("POST " + KEY + "/export"))
                .isEqualTo("{\"confirm\":\"" + STORED + "\"}");
        Path p12 = out.resolve(AndroidSigningKey.KEYSTORE_FILE);
        Path password = out.resolve(AndroidSigningKey.PASSWORD_FILE);
        assertThat(Files.readAllBytes(p12)).containsExactly(1, 2, 3);
        assertThat(Files.readString(password)).isEqualTo("made-password");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(p12)))
                .isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(password)))
                .isEqualTo("rw-------");
        assertThat(ctx.logs).anyMatch(line -> line.contains(STORED));
        assertThat(String.join("\n", ctx.logs)).doesNotContain("made-password");
        // Nothing is remembered: the rerun names the files, and that is the confirmation.
        assertThat(recorded().value(BootstrapState.ANDROID_SIGNING_KEY)).isEmpty();
    }

    @Test
    void newKeepsAKeyThePlatformAlreadyHolds() throws Exception {
        Path out = temp.resolve("keys");
        CannedHttp http = http().answer("GET " + KEY, 200, dto(STORED, "generated"));
        Recorder ctx = new Recorder();

        new AndroidSigningKeyPhases(boot(http, Map.of("QITS_ANDROID_SIGNING_KEY", "new",
                "QITS_ANDROID_SIGNING_KEY_OUT", out.toString()))).settle().action().run(ctx);

        assertThat(http.calls).filteredOn(call -> call.contains("/signing-keys/"))
                .containsExactly("GET " + KEY);
        assertThat(ctx.logs).anyMatch(line -> line.contains(STORED) && line.contains("made nothing"));
        assertThat(out).doesNotExist();
    }
}

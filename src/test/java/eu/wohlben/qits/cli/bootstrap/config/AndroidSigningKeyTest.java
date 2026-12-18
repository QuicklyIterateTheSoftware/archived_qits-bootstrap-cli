package eu.wohlben.qits.cli.bootstrap.config;

import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The signing-key options' syntax, checked in {@code call()} on both halves (qits-2397). */
class AndroidSigningKeyTest {

    @TempDir
    Path temp;

    @Test
    void nothingAskedIsNone() {
        assertThat(AndroidSigningKey.of(TestConfig.from(Map.of())).mode())
                .isEqualTo(AndroidSigningKey.Mode.NONE);
    }

    @Test
    void newNeedsAnOutDirectoryAndNoPasswordFile() {
        assertThatThrownBy(() -> AndroidSigningKey.of("new", null, null))
                .hasMessageContaining("--android-signing-key-out");
        assertThatThrownBy(() -> AndroidSigningKey.of("new", "pw", temp.toString()))
                .hasMessageContaining("belongs to a keystore path");
        AndroidSigningKey asked = AndroidSigningKey.of("new", null, temp.resolve("out").toString());
        assertThat(asked.mode()).isEqualTo(AndroidSigningKey.Mode.NEW);
        assertThat(asked.mounts()).containsExactly(temp.resolve("out"));
    }

    @Test
    void aPathNeedsItsPasswordFileAndBothMustBeFiles() throws Exception {
        Path ks = Files.writeString(temp.resolve("k.p12"), "x");
        Path pw = Files.writeString(temp.resolve("k.password"), "y");
        assertThatThrownBy(() -> AndroidSigningKey.of(ks.toString(), null, null))
                .hasMessageContaining("--android-signing-key-password-file");
        assertThatThrownBy(() -> AndroidSigningKey.of(ks.toString(), pw.toString(), "out"))
                .hasMessageContaining("belongs to --android-signing-key=new");
        assertThatThrownBy(() -> AndroidSigningKey.of(temp.resolve("absent.p12").toString(),
                pw.toString(), null)).hasMessageContaining("which is not a file");
        AndroidSigningKey asked = AndroidSigningKey.of(TestConfig.from(Map.of(
                "QITS_ANDROID_SIGNING_KEY", ks.toString(),
                "QITS_ANDROID_SIGNING_KEY_PASSWORD_FILE", pw.toString())));
        assertThat(asked.mode()).isEqualTo(AndroidSigningKey.Mode.IMPORT);
        assertThat(asked.mounts()).containsExactly(ks, pw);
    }

    @Test
    void theCompanionsAloneAreRefused() {
        assertThatThrownBy(() -> AndroidSigningKey.of(null, "pw", "out"))
                .hasMessageContaining("only mean something with --android-signing-key");
    }

    @Test
    void aRunToldNothingImportsWhatAnEarlierRunRecorded() throws Exception {
        Path ks = Files.writeString(temp.resolve("k.p12"), "x");
        Path pw = Files.writeString(temp.resolve("k.password"), "y");
        BootstrapState recorded = new BootstrapState(temp.resolve(BootstrapState.FILE_NAME));
        recorded.put(BootstrapState.ANDROID_SIGNING_KEY, ks.toString());
        recorded.put(BootstrapState.ANDROID_SIGNING_KEY_PASSWORD_FILE, pw.toString());

        AndroidSigningKey asked = AndroidSigningKey.asked(TestConfig.from(Map.of()), recorded);

        assertThat(asked).isEqualTo(new AndroidSigningKey(AndroidSigningKey.Mode.IMPORT, ks, pw, null));
        // What the run is told wins over what was recorded.
        assertThat(AndroidSigningKey.asked(TestConfig.from(Map.of("QITS_ANDROID_SIGNING_KEY", "new",
                "QITS_ANDROID_SIGNING_KEY_OUT", temp.toString())), recorded).mode())
                .isEqualTo(AndroidSigningKey.Mode.NEW);
    }
}

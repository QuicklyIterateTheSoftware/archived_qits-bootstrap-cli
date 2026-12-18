package eu.wohlben.qits.cli.bootstrap.phases;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.cli.bootstrap.api.Http;
import eu.wohlben.qits.cli.bootstrap.api.Json;
import eu.wohlben.qits.cli.bootstrap.config.AndroidSigningKey;
import eu.wohlben.qits.cli.bootstrap.engine.Phase;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseContext;
import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.List;

/**
 * <b>The platform's Android signing key</b> (qits-2397): two phases, one early and one once
 * qits-release answers.
 * <p>
 * <b>An app signed with one key can never be updated by another</b>, so a run never makes a key
 * unless it was given {@code new}, never replaces a stored one, and refuses up front when the
 * estate holds an Android app and nobody said which key it is signed with. See
 * {@link AndroidSigningKey} for the options.
 */
public final class AndroidSigningKeyPhases {

    private final Boot boot;

    public AndroidSigningKeyPhases(Boot boot) {
        this.boot = boot;
    }

    /**
     * <b>The refusal, at the earliest point it can be known</b>: right after the checkouts exist,
     * because whether the estate holds an app is read off them. Hours before qits-release deploys,
     * which is the last point it must be known by — nothing can be signed without a key.
     */
    public Phase check() {
        return new Phase("android-signing-key-check",
                "an Android app needs its signing key named", ctx -> {
            List<String> apps = boot.estate().androidApps();
            AndroidSigningKey asked = asked(recorded());
            if (apps.isEmpty()) {
                ctx.note("no Android app" + (asked.mode() == AndroidSigningKey.Mode.NONE ? ""
                        : "; the key is settled anyway"));
                return;
            }
            ctx.log("  Android apps: " + String.join(", ", apps));
            if (asked.mode() == AndroidSigningKey.Mode.NONE) {
                throw new IllegalStateException(AndroidSigningKey.refusal(String.join(", ", apps)));
            }
            ctx.note(asked.mode() == AndroidSigningKey.Mode.NEW ? "new" : "import "
                    + asked.keystore().getFileName());
        });
    }

    /**
     * <b>Settle the key, once qits-release answers</b>: after its seed deploy, whose settings carry
     * the sealing key every signing-key door needs.
     */
    public Phase settle() {
        return new Phase("android-signing-key", "qits-release: the Android signing key", ctx -> {
            BootstrapState recorded = recorded();
            AndroidSigningKey asked = asked(recorded);
            switch (asked.mode()) {
                case NONE -> ctx.note("none asked for");
                case IMPORT -> importKey(ctx, asked, recorded);
                case NEW -> newKey(ctx, asked);
            }
        });
    }

    private AndroidSigningKey asked(BootstrapState recorded) {
        return AndroidSigningKey.asked(boot.config, recorded);
    }

    private BootstrapState recorded() throws IOException {
        BootstrapState recorded = new BootstrapState(
                boot.state.wrapperDir.resolve(BootstrapState.FILE_NAME));
        recorded.read();
        return recorded;
    }

    private void importKey(PhaseContext ctx, AndroidSigningKey asked, BootstrapState recorded)
            throws IOException {
        byte[] keystore = Files.readAllBytes(asked.keystore());
        String password = withoutLineEnd(Files.readString(asked.passwordFile(),
                StandardCharsets.UTF_8));
        ctx.status("importing " + asked.keystore());
        Http.Response answer = boot.release.importSigningKey(
                Base64.getEncoder().encodeToString(keystore), password);
        String fingerprint = fingerprint(answer);
        switch (answer.status()) {
            case 201 -> ctx.log("  imported " + asked.keystore() + ": " + fingerprint);
            case 200 -> ctx.log("  the platform holds this key already: " + fingerprint);
            case 409 -> throw new IllegalStateException("the platform holds a different Android "
                    + "signing key than " + asked.keystore() + ": " + message(answer)
                    + " A key is never replaced. Pass the keystore the platform's key came from, "
                    + "or none to keep it.");
            default -> throw new IllegalStateException("qits-release refused the Android signing "
                    + "key " + asked.keystore() + ": " + problem(answer));
        }
        // Remembered so a run told nothing — a clean rebuild — imports the same key again.
        recorded.put(BootstrapState.ANDROID_SIGNING_KEY, asked.keystore().toString());
        recorded.put(BootstrapState.ANDROID_SIGNING_KEY_PASSWORD_FILE,
                asked.passwordFile().toString());
        recorded.write();
        ctx.note(fingerprint);
    }

    private void newKey(PhaseContext ctx, AndroidSigningKey asked) throws IOException {
        Http.Response stored = boot.release.signingKey();
        if (stored.status() == 200) {
            keep(ctx, fingerprint(stored));
            return;
        }
        if (stored.status() != 404) {
            throw new IllegalStateException("qits-release did not say whether it holds an Android "
                    + "signing key: " + problem(stored));
        }
        ctx.status("making the Android signing key");
        Http.Response made = boot.release.createSigningKey();
        if (made.status() == 409) {
            // Made by somebody else since the read above: theirs is the key, and nothing is made.
            keep(ctx, fingerprint(boot.release.signingKey()));
            return;
        }
        if (made.status() != 201) {
            throw new IllegalStateException("qits-release did not make the Android signing key: "
                    + problem(made));
        }
        String fingerprint = fingerprint(made);
        Http.Response exported = boot.release.exportSigningKey(fingerprint);
        if (exported.status() != 200) {
            throw new IllegalStateException("qits-release made the Android signing key "
                    + fingerprint + " but did not export it: " + problem(exported)
                    + ". Export it with `qits signing-keys export`, then run again with its path.");
        }
        JsonNode body = Json.parse(exported.body());
        Path out = asked.out();
        Files.createDirectories(out);
        Path keystoreFile = out.resolve(AndroidSigningKey.KEYSTORE_FILE);
        Path passwordFile = out.resolve(AndroidSigningKey.PASSWORD_FILE);
        writePrivate(keystoreFile, Base64.getDecoder().decode(Json.text(body, "keystore")));
        writePrivate(passwordFile, Json.text(body, "password").getBytes(StandardCharsets.UTF_8));
        ctx.log("  made the Android signing key: " + fingerprint);
        ctx.log("  wrote " + keystoreFile + " and " + passwordFile + " (mode 0600)");
        // THE RERUN IS THE CONFIRMATION: the run goes no further until a person has the files.
        throw new IllegalStateException("made the Android signing key " + fingerprint
                + " and wrote it to " + out + ". " + asked.stopAfterNew());
    }

    private static void keep(PhaseContext ctx, String fingerprint) {
        ctx.log("  the platform holds an Android signing key already: " + fingerprint
                + " — made nothing");
        ctx.note("kept " + fingerprint);
    }

    /** Owner read and write only, from the moment the file exists. */
    static void writePrivate(Path file, byte[] content) throws IOException {
        Files.deleteIfExists(file);
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException notPosix) {
            Files.createFile(file);
        }
        Files.write(file, content, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static String withoutLineEnd(String text) {
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
            end--;
        }
        return text.substring(0, end);
    }

    private static String fingerprint(Http.Response answer) {
        if (!answer.ok() || answer.body() == null || answer.body().isBlank()) {
            return "";
        }
        return Json.text(Json.parse(answer.body()), "certificateSha256");
    }

    private static String message(Http.Response answer) {
        try {
            String message = Json.text(Json.parse(answer.body()), "message");
            return message == null || message.isBlank() ? "HTTP " + answer.status() : message;
        } catch (RuntimeException notJson) {
            return "HTTP " + answer.status();
        }
    }

    /** The status and the problem's code and message — never a key, which no failure carries. */
    private static String problem(Http.Response answer) {
        try {
            JsonNode body = Json.parse(answer.body());
            String code = Json.text(body, "code");
            String message = Json.text(body, "message");
            return "HTTP " + answer.status() + (code == null || code.isBlank() ? "" : " " + code)
                    + (message == null || message.isBlank() ? "" : ": " + message);
        } catch (RuntimeException notJson) {
            return "HTTP " + answer.status();
        }
    }
}

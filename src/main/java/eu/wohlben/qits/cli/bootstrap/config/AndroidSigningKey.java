package eu.wohlben.qits.cli.bootstrap.config;

import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * <b>What this run was told about the platform's Android signing key</b> (qits-2397):
 * {@code --android-signing-key=<path>|new}, {@code --android-signing-key-password-file} and
 * {@code --android-signing-key-out}, each also {@code QITS_*}.
 * <p>
 * <b>One key for the life of an app.</b> Android accepts an update only when it is signed with the
 * key the installed app was signed with, so a platform that loses its key, or makes a second one,
 * can never update its app again. That is why a run never makes a key unless {@code new} was
 * given, why a different key stops the run instead of replacing the stored one, and why an estate
 * holding an app refuses to deploy qits-release without an answer ({@link #refusal}).
 * <ul>
 *   <li>{@code <path>}: import that PKCS#12 keystore, opened with the password in
 *       {@code --android-signing-key-password-file}. The same key already stored is a no-op.
 *   <li>{@code new}: keep the platform's key if it has one; otherwise make one, write it and its
 *       password to {@code --android-signing-key-out}, and stop until a rerun names the files.
 * </ul>
 * Paths are resolved against the working directory, which is the same directory on both halves:
 * the launcher mounts each at its own path ({@code HostLauncher.androidSigningKeyPaths}).
 *
 * @param mode         what was asked
 * @param keystore     the keystore to import, with {@link Mode#IMPORT}
 * @param passwordFile its password's file, with {@link Mode#IMPORT}
 * @param out          where a made key is written, with {@link Mode#NEW}
 */
public record AndroidSigningKey(Mode mode, Path keystore, Path passwordFile, Path out) {

    public enum Mode { NONE, IMPORT, NEW }

    /** The option's word for "make one". */
    public static final String NEW = "new";

    /** What {@code new} writes into {@code --android-signing-key-out}, mode 0600. */
    public static final String KEYSTORE_FILE = "qits-android-signing.p12";
    public static final String PASSWORD_FILE = "qits-android-signing.password";

    private static final String KEY = "--android-signing-key (QITS_ANDROID_SIGNING_KEY)";
    private static final String PASSWORD = "--android-signing-key-password-file "
            + "(QITS_ANDROID_SIGNING_KEY_PASSWORD_FILE)";
    private static final String OUT = "--android-signing-key-out (QITS_ANDROID_SIGNING_KEY_OUT)";

    public static final AndroidSigningKey NONE = new AndroidSigningKey(Mode.NONE, null, null, null);

    /**
     * The configured answer, its syntax checked: which options go together, and that a named file
     * is a file. Nothing here reads a key; that is the {@code android-signing-key} phase's.
     *
     * @throws IllegalArgumentException with the whole message for the person
     */
    public static AndroidSigningKey of(BootstrapConfig config) {
        return of(present(config.androidSigningKey()), present(config.androidSigningKeyPasswordFile()),
                present(config.androidSigningKeyOut()));
    }

    static AndroidSigningKey of(String key, String passwordFile, String out) {
        if (key == null) {
            List<String> stray = new ArrayList<>();
            if (passwordFile != null) {
                stray.add(PASSWORD);
            }
            if (out != null) {
                stray.add(OUT);
            }
            if (!stray.isEmpty()) {
                throw new IllegalArgumentException(String.join(" and ", stray)
                        + " only mean something with " + KEY + ": pass --android-signing-key=<path> "
                        + "to import a keystore, or --android-signing-key=new to make one.");
            }
            return NONE;
        }
        if (NEW.equals(key)) {
            if (passwordFile != null) {
                throw new IllegalArgumentException(PASSWORD + " belongs to a keystore path; with "
                        + "--android-signing-key=new the platform makes the password and writes it to "
                        + OUT + ".");
            }
            if (out == null) {
                throw new IllegalArgumentException("--android-signing-key=new needs " + OUT
                        + ": the directory the made key and its password are written to.");
            }
            Path dir = Path.of(out).toAbsolutePath().normalize();
            if (Files.exists(dir) && !Files.isDirectory(dir)) {
                throw new IllegalArgumentException(OUT + " is " + dir + ", which is not a "
                        + "directory.");
            }
            return new AndroidSigningKey(Mode.NEW, null, null, dir);
        }
        if (out != null) {
            throw new IllegalArgumentException(OUT + " belongs to --android-signing-key=new; a "
                    + "keystore path is imported and nothing is written.");
        }
        if (passwordFile == null) {
            throw new IllegalArgumentException("--android-signing-key=" + key + " needs " + PASSWORD
                    + ": the file holding the keystore's password.");
        }
        return imported(Path.of(key), Path.of(passwordFile), KEY, PASSWORD);
    }

    /**
     * What this run was told, or else the import an earlier run recorded in
     * {@code .qits-bootstrap.env} — what both halves act on: the launcher mounts it, the phases
     * settle it.
     */
    public static AndroidSigningKey asked(BootstrapConfig config, BootstrapState recorded) {
        AndroidSigningKey given = of(config);
        if (given.mode() != Mode.NONE) {
            return given;
        }
        Optional<String> keystore = recorded.value(BootstrapState.ANDROID_SIGNING_KEY);
        Optional<String> password = recorded.value(BootstrapState.ANDROID_SIGNING_KEY_PASSWORD_FILE);
        if (keystore.isPresent() && password.isPresent()) {
            return recorded(keystore.get(), password.get());
        }
        return NONE;
    }

    /**
     * The import an earlier run recorded in {@code .qits-bootstrap.env}, used when this run was
     * told nothing: a clean rebuild then imports the same key again rather than refusing.
     */
    public static AndroidSigningKey recorded(String keystore, String passwordFile) {
        return imported(Path.of(keystore), Path.of(passwordFile),
                "the recorded ANDROID_SIGNING_KEY", "the recorded ANDROID_SIGNING_KEY_PASSWORD_FILE");
    }

    private static AndroidSigningKey imported(Path keystore, Path passwordFile, String keyName,
                                              String passwordName) {
        Path ks = keystore.toAbsolutePath().normalize();
        Path pw = passwordFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(ks)) {
            throw new IllegalArgumentException(keyName + " is " + ks + ", which is not a file. "
                    + "Name a PKCS#12 keystore, or pass --android-signing-key=new to make one.");
        }
        if (!Files.isRegularFile(pw)) {
            throw new IllegalArgumentException(passwordName + " is " + pw + ", which is not a "
                    + "file.");
        }
        return new AndroidSigningKey(Mode.IMPORT, ks, pw, null);
    }

    /**
     * The words a run on an estate holding an Android app stops with when it was told nothing —
     * before qits-release deploys, since nothing can be signed without a key.
     */
    public static String refusal(String repository) {
        return "the estate holds an Android app (" + repository + "): pass "
                + "--android-signing-key=<path> to reuse its key, or --android-signing-key=new to "
                + "make one. Apps signed with one key can never be updated by another.";
    }

    /** The words {@code new} stops with once it has written the made key. */
    public String stopAfterNew() {
        return "copy both files somewhere safe outside this machine, then run again with "
                + "--android-signing-key=" + out.resolve(KEYSTORE_FILE)
                + " --android-signing-key-password-file=" + out.resolve(PASSWORD_FILE)
                + ". In .env, set QITS_ANDROID_SIGNING_KEY and "
                + "QITS_ANDROID_SIGNING_KEY_PASSWORD_FILE to those two paths instead, and delete "
                + "QITS_ANDROID_SIGNING_KEY_OUT, which is refused beside a path.";
    }

    /** The files the launcher has to mount for this answer, at their own paths. */
    public List<Path> mounts() {
        return switch (mode) {
            case NONE -> List.of();
            case IMPORT -> List.of(keystore, passwordFile);
            case NEW -> List.of(out);
        };
    }

    private static String present(Optional<String> value) {
        return value.map(String::strip).filter(v -> !v.isEmpty()).orElse(null);
    }
}

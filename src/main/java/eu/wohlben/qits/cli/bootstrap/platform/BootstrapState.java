package eu.wohlben.qits.cli.bootstrap.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code .qits-bootstrap.env}: what a previous bootstrap generated and this one must not change —
 * the bootstrap's own idp client secret, the postgres passwords. An older file may still hold a
 * {@code DAEMON_SHA} line, the qits-ci-daemon digest; nothing reads it since qits-ci left the seed
 * (qits-4058), and the merge keeps it.
 * <p>
 * It is read before anything needs it, so a full rerun keeps what it issued last time. Regenerating
 * the bootstrap's secret would leave this program unable to authenticate to the idp it seeded.
 * <p>
 * <b>ONE identity key, and it is the bootstrap's.</b> This file used to hold a secret per platform
 * client. It does not any more: the seed services' clients are created against a running idp and
 * their secrets recorded in qits-deployments' {@code pd_resource} registry, which is the authority
 * for every application credential on this platform. See {@link #bootstrapSecret}.
 * <p>
 * <b>Every write MERGES.</b> The file is one run's whole memory and several phases write it at
 * different points, so a write that rebuilt the file from the keys its own caller happened to hold
 * would delete the ones the other phases recorded. That is not theoretical: {@code seed-postgres}
 * records the postgres passwords minutes before {@code idp-bootstrap-client} writes the bootstrap
 * secret, and a postgres password that is on the data volume but not in this file locks the next
 * rerun out of a database nothing can reset. The merge is also what leaves an old machine's
 * retired {@code IDP_SECRET_*} lines alone rather than sweeping them.
 */
public class BootstrapState {

    public static final String FILE_NAME = ".qits-bootstrap.env";

    private final Path file;
    private final Map<String, String> values = new LinkedHashMap<>();

    public BootstrapState(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    public boolean exists() {
        return Files.isRegularFile(file);
    }

    public void read() throws IOException {
        values.clear();
        values.putAll(onDisk());
    }

    /** What the file holds right now, in the order it holds it. */
    private Map<String, String> onDisk() throws IOException {
        Map<String, String> parsed = new LinkedHashMap<>();
        if (!exists()) {
            return parsed;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String text = line.trim();
            if (text.isEmpty() || text.startsWith("#")) {
                continue;
            }
            int eq = text.indexOf('=');
            if (eq > 0) {
                parsed.put(text.substring(0, eq).trim(), unquote(text.substring(eq + 1).trim()));
            }
        }
        return parsed;
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /**
     * The one-time token the first account registers with.
     * <p>
     * <b>Its presence is what makes minting a once-per-installation act.</b> The idp mints a fresh
     * token on every call and each one creates an admin, so a boot that minted on every rerun would
     * leave a pile of live keys to this platform behind it. Recorded here instead: a rerun finds
     * one and mints nothing.
     * <p>
     * Delete the line to mint a fresh one — which is also the repair when the token was lost before
     * anyone used it.
     */
    public static final String REGISTER_TOKEN_KEY = "IDP_REGISTER_TOKEN";

    /**
     * <b>The id of the TARGET this installation declared for its own host.</b> It is what makes a
     * target in qits-system ours, whatever its name is (qits-4999; the key keeps the name every
     * target of a bootstrap had before, because installations carry it): the bootstrap starts, restarts or re-registers
     * only the target whose id it wrote here, so a platform whose targets somebody else installed
     * — an operator's, another host's — is never given a second one by a rerun. Written the moment
     * qits-system answers the create, before the container exists. It replaced
     * {@code WORKSPACES_RUNNER_ID} (qits-1535) and {@code CI_RUNNER_ID} (qits-1547) when the target
     * replaced this host's two runners; a line of either name left in an older file is read by
     * nothing.
     */
    public static final String LOCALHOST_TARGET_ID_KEY = "LOCALHOST_TARGET_ID";

    public Optional<String> localhostTargetId() {
        return value(LOCALHOST_TARGET_ID_KEY);
    }

    /**
     * <b>Which storage id the git host keys each platform repository by</b>, one line per
     * repository: {@code REPO_ID_QITS_CI=8b1f0f0e-9a0c-4c3a-9a5b-000000000001}.
     * <p>
     * <b>It is recorded because a rerun that minted a different one would orphan every bare this
     * platform stands on.</b> The id is what {@code PUT /git/<id>} created and what qits-projects'
     * row is keyed by; the NAME is what everything above the seam says, the seeded histories
     * included — those are pushed to {@code /git/<project slug>/<repoName>}. The two have nothing in
     * common ({@link PlatformModel#seedStorageId} mints a uuid), so this map is the run's only
     * memory of the pairing and never a derivation anyone may repeat.
     * <p>
     * It also survives a resumed run for the same reason the client secrets do: this file is the
     * one thing a boot carries across its own restarts.
     */
    /**
     * <b>Which applications run a SEED image under a released tag</b>, one line per application
     * with the version it was deployed at: {@code SEED_DEPLOYED_QITS_CI=2026.930.120000}.
     * <p>
     * Written by a {@code seed-deploy-*} phase BEFORE it hands the deployer the release, and
     * emptied by the train's deploy phase once the release run's own image of that version is
     * live. It has to outlive the process, because the fact it records outlives it: once the
     * deployer holds a request for that version, a SoftwareRelease of the same version is not newer
     * and deploys nothing — so the train has to know to hand the version over again, on this run
     * or on a rerun of it.
     */
    public static final String SEED_DEPLOYED_PREFIX = "SEED_DEPLOYED_";

    /** The version this application's seed image was deployed at, while it still runs it. */
    public Optional<String> seedDeployed(String application) {
        return value(SEED_DEPLOYED_PREFIX + PlatformModel.clientKey(application));
    }

    /** Records a seed deployment, or with an empty version, that it has been replaced. */
    public void putSeedDeployed(String application, String version) {
        put(SEED_DEPLOYED_PREFIX + PlatformModel.clientKey(application), version);
    }

    public static final String REPO_ID_PREFIX = "REPO_ID_";

    /** What an earlier run seeded this repository under, if it recorded one. */
    public Optional<String> repositoryId(String repo) {
        return value(REPO_ID_PREFIX + PlatformModel.clientKey(repo));
    }

    /** Records the storage id of one repository for the next {@link #write()}. */
    public void putRepositoryId(String repo, String storageId) {
        put(REPO_ID_PREFIX + PlatformModel.clientKey(repo), storageId);
    }

    /**
     * <b>The key qits-release seals its signing key with</b> (qits-2397): 32 random bytes, base64,
     * written as qits-release's secret setting {@code QITS_RELEASE_SEALING_KEY}. Made once, on the
     * first run, whether or not the estate holds an Android app, so a key made later always has a
     * sealing key. A different one would leave the sealed key unreadable — qits-release then
     * refuses to start — so a rerun keeps what this file holds. Losing this line loses the key.
     */
    public static final String RELEASE_SEALING_KEY = "RELEASE_SEALING_KEY";

    /**
     * The keystore and password file an earlier run imported as the Android signing key, so a run
     * told nothing imports the same key again — a clean rebuild then keeps the key its app was
     * signed with.
     */
    public static final String ANDROID_SIGNING_KEY = "ANDROID_SIGNING_KEY";
    public static final String ANDROID_SIGNING_KEY_PASSWORD_FILE = "ANDROID_SIGNING_KEY_PASSWORD_FILE";

    /**
     * The recorded sealing key, or a new one made from {@code random} and written at once — before
     * any setting carries it, so no rerun can make a second.
     */
    public String releaseSealingKey(java.security.SecureRandom random) throws IOException {
        Optional<String> kept = value(RELEASE_SEALING_KEY);
        if (kept.isPresent()) {
            return kept.get();
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String made = java.util.Base64.getEncoder().encodeToString(bytes);
        put(RELEASE_SEALING_KEY, made);
        write();
        return made;
    }

    /** What a previous run minted, if it minted one. */
    public Optional<String> registerToken() {
        return value(REGISTER_TOKEN_KEY);
    }

    /**
     * <b>The one client secret this file still holds</b>, under the unchanged
     * {@code IDP_SECRET_<clientKey>} spelling — {@code IDP_SECRET_PROD_QITS_BOOTSTRAP} for a
     * platform called {@code prod}.
     * <p>
     * The spelling is deliberately what it always was. A machine that has run a bootstrap before
     * already holds its bootstrap secret under that key, and the idp says a secret once: changing
     * the name here would look like a first boot and rotate the one credential this program creates
     * every other client with.
     * <p>
     * Every OTHER {@code IDP_SECRET_*} line an old machine's file still carries is left exactly
     * where it is. It is dead — those clients' secrets live in qits-deployments' {@code pd_resource}
     * registry now — but it costs a line, and the merge in {@link #write()} keeps unknown keys by
     * construction rather than by a rule anybody has to remember.
     */
    public Optional<String> bootstrapSecret(String clientId) {
        return value("IDP_SECRET_" + PlatformModel.clientKey(clientId));
    }

    /** Records one key for the next {@link #write()}. */
    public void put(String key, String value) {
        values.put(key, value == null ? "" : value);
    }

    /** What this state holds for a key, if anything. */
    public Optional<String> value(String key) {
        return Optional.ofNullable(values.get(key)).filter(s -> !s.isBlank());
    }

    /**
     * Writes the bootstrap's own client secret, keeping every other key the file holds.
     * <p>
     * ONE secret, where this used to take a map of them. The seed services' secrets are the idp's
     * to issue and qits-deployments' registry's to keep; the only credential that has nowhere else
     * to live is the one this program authenticates to the idp with.
     */
    public void write(String bootstrapClientId, String bootstrapSecret) throws IOException {
        // The client id is the caller's, not a list this class holds its own copy of: it is a wire
        // alias and so follows the environment name, which only the run knows.
        values.put("IDP_SECRET_" + PlatformModel.clientKey(bootstrapClientId),
                bootstrapSecret == null ? "" : bootstrapSecret);
        write();
    }

    /**
     * Writes what this state holds over what the file holds.
     * <p>
     * The file is re-read here rather than trusted from an earlier {@link #read()}: a phase asks
     * for this class when it has something to record, and the run that recorded the other keys is
     * this same run a few minutes earlier. Reading at write time is what makes a caller that never
     * read the file unable to erase it.
     */
    public void write() throws IOException {
        Map<String, String> merged = new LinkedHashMap<>(onDisk());
        merged.putAll(values);

        StringBuilder text = new StringBuilder();
        text.append("# Written by qits-cli-bootstrap. Keep it: a rotated client secret locks every\n")
                .append("# already-deployed service out until it too is redeployed, and a postgres\n")
                .append("# password that lives only on the data volume locks the next rerun out.\n");
        merged.forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
        try {
            Files.writeString(file, text.toString(), StandardCharsets.UTF_8);
        } catch (java.nio.file.AccessDeniedException e) {
            // A pre-CLI bootstrap wrote this file as root from inside its container. The directory
            // is the user's, so replace the file instead of failing the run on a migration relic.
            Files.deleteIfExists(file);
            Files.writeString(file, text.toString(), StandardCharsets.UTF_8);
        }
        values.clear();
        values.putAll(merged);
    }

    public List<String> keys() {
        return List.copyOf(values.keySet());
    }
}

package eu.wohlben.qits.cli.bootstrap.platform;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <b>The two tarballs the musl builder image is made of, read out of the Dockerfile that consumes
 * them</b> — qits-system-runner-daemon's {@code docker/Dockerfile} since qits-ci left the seed
 * (qits-4058) and the runner folded its builder Dockerfile into that file (qits-3883).
 * <p>
 * qits-ci-daemon's builder Dockerfile, which the runner's came from, stopped fetching its GraalVM
 * musl toolchain and its zlib source from the internet on 2026-09-05: a community host that is slow on a
 * good day was down on a bad one, and a QA run reddened on it the first time the docker layer cache
 * had been collected out from under the repository. Both tarballs are uploaded once, unmodified,
 * under {@code eu.wohlben.qits.toolchain} in the platform's own Maven store, and the Dockerfile's
 * two {@code ARG} defaults name them there.
 * <p>
 * <b>Which is a coordinate a cold platform's store does not hold.</b> Nothing in the estate seeds
 * them — they were uploaded by hand on the live platform — so the first bootstrap of a fresh host
 * reaches phase 37 and dies in the {@code ADD}, and the default ARG host makes the failure read as
 * a network fault rather than a missing artifact: {@code registry.dev.localhost:8080} is an edge
 * vhost, and no edge exists that early in a boot. Measured on 2026-09-05:
 * {@code dial tcp [::1]:8080: connection refused}.
 * <p>
 * <b>The host in front of the coordinate is not read.</b> Since qits-1402 the defaults spell the
 * public edge name, {@code https://registry.qits.${QITS_DOMAIN}/artifacts/maven/maven/…}, and the
 * older {@code http://registry.dev.localhost:8080/…} is still met while the fleet releases; both
 * are cut at {@link #MAVEN_ROOT}, so the scheme, the host and an unexpanded build-arg in it make
 * no difference to the coordinate. The seed build overrides the ARG either way.
 * <p>
 * <b>The pins are the consuming repository's, and they are read rather than copied.</b> The
 * Dockerfile records each tarball's size and sha256 beside its upstream address, because those
 * facts belong to the image that is built from them — a CLI holding its own copy would be a second
 * place to update and a silent way to disagree. So this reads them, and a Dockerfile whose comment
 * block has been reformatted past recognition fails loudly here rather than seeding unverified
 * bytes.
 */
public final class MuslToolchain {

    /** Where the store's Maven repository begins in an artifact URL. */
    private static final String MAVEN_ROOT = "/artifacts/maven/maven/";

    /** {@code ARG <name>=<default>}: real Dockerfile syntax, and the coordinate's home. */
    private static final Pattern ARG =
            Pattern.compile("(?m)^ARG[ \\t]+([A-Za-z0-9_]+)=(\\S*)[ \\t]*$");

    /** {@code $NAME}, {@code ${NAME}} or {@code ${NAME:-default}}, the innermost first. */
    private static final Pattern REFERENCE = Pattern.compile(
            "\\$\\{([A-Za-z0-9_]+)(?::-([^{}]*))?\\}|\\$([A-Za-z0-9_]+)");

    /**
     * The override example in the comment, which is where the upstream address is written. The
     * address ends at the first blank or backslash: more of the example may follow it on the line,
     * as the build context {@code .} does since qits-3883.
     */
    private static final Pattern UPSTREAM_OF =
            Pattern.compile("--build-arg\\s+%s=(https://[^\\s\\\\]+)");

    /** {@code <n> B  sha256 <hex>} on the line that names the tarball. */
    private static final Pattern PIN =
            Pattern.compile("(\\d+)\\s*B\\s+sha256\\s+([0-9a-f]{64})");

    /**
     * One tarball: where the store keeps it, where it came from, and what it has to hash to.
     *
     * @param arg        the Dockerfile ARG whose value points at it — the seed build overrides this
     * @param groupPath  the Maven group as a path, {@code eu/wohlben/qits/toolchain}
     * @param extension  the packaging, which is also the file's extension: {@code tgz}, {@code tar.gz}
     * @param upstream   the address the bytes are fetched from when the store has none
     */
    public record Tarball(String arg, String groupPath, String artifactId, String version,
                          String fileName, String extension, String upstream, String sha256,
                          long bytes) {

        /** The path under the store's Maven repository, which is also the ARG default's tail. */
        public String storePath() {
            return groupPath + "/" + artifactId + "/" + version + "/" + fileName;
        }

        /** The Maven group id the deploy is made under. */
        public String groupId() {
            return groupPath.replace('/', '.');
        }
    }

    private MuslToolchain() {
    }

    /**
     * Every store-hosted tarball the Dockerfile declares. An {@code ARG *_URL} whose default does
     * not point into the store is ignored — a dev machine's override lives in a comment, not in a
     * default — and one that does but carries no pin stops the caller.
     *
     * @param origin what to name in a refusal — the Dockerfile's repository and path
     */
    public static List<Tarball> read(String dockerfile, String origin) {
        return read(dockerfile, origin, true);
    }

    /**
     * <b>The same tarballs as references only</b> — the argument and the store path, with no
     * upstream, size or checksum — for a Dockerfile that CONSUMES the toolchain without being the
     * one that pins it. qits-platform-access-monorepo's binary Dockerfile {@code ADD}s the two tarballs
     * the musl builder pins and records no pin of its own (qits-889), so the seed copies what
     * {@code seed-toolchain} downloaded and verified against qits-system-runner-daemon's file,
     * and asks the volume whether it holds them.
     */
    public static List<Tarball> references(String dockerfile, String origin) {
        return read(dockerfile, origin, false);
    }

    private static List<Tarball> read(String dockerfile, String origin, boolean pinned) {
        List<Tarball> tarballs = new ArrayList<>();
        Map<String, String> args = new HashMap<>();
        Matcher arg = ARG.matcher(dockerfile);
        while (arg.find()) {
            String name = arg.group(1);
            String url = expand(arg.group(2), args);
            args.putIfAbsent(name, url);
            int root = url.indexOf(MAVEN_ROOT);
            if (root < 0 || !name.endsWith("_URL")) {
                continue;
            }
            String[] segments = url.substring(root + MAVEN_ROOT.length()).split("/");
            if (segments.length < 4) {
                throw new IllegalStateException("the " + name + " default in "
                        + origin + " is not a maven coordinate: " + url);
            }
            String fileName = segments[segments.length - 1];
            String version = segments[segments.length - 2];
            String artifactId = segments[segments.length - 3];
            String groupPath = String.join("/",
                    List.of(segments).subList(0, segments.length - 3));
            String prefix = artifactId + "-" + version + ".";
            if (!fileName.startsWith(prefix)) {
                throw new IllegalStateException("the " + name + " default in "
                        + origin + " names " + fileName + ", which is not "
                        + prefix + "<extension>");
            }
            tarballs.add(pinned
                    ? new Tarball(name, groupPath, artifactId, version, fileName,
                            fileName.substring(prefix.length()),
                            upstream(dockerfile, origin, name),
                            pin(dockerfile, origin, name, artifactId),
                            bytes(dockerfile, origin, name, artifactId))
                    : new Tarball(name, groupPath, artifactId, version, fileName,
                            fileName.substring(prefix.length()), "", "", 0));
        }
        if (tarballs.isEmpty()) {
            throw new IllegalStateException(origin + " declares no ARG "
                    + "pointing into " + MAVEN_ROOT + " — the toolchain seed has nothing to seed, "
                    + "and the builder image would fetch from wherever the ARG now points");
        }
        return List.copyOf(tarballs);
    }

    /**
     * A default with the ARGs declared above it filled in, as the builder does. The CLI's
     * Dockerfile writes {@code ${TOOLCHAIN_MAVEN_ROOT}/eu/wohlben/...} (qits-3883, qits-4726). An
     * ARG without a value is empty: only the path below the Maven root is read here.
     */
    private static String expand(String value, Map<String, String> args) {
        String result = value;
        for (Matcher found = REFERENCE.matcher(result); found.find();
                found = REFERENCE.matcher(result)) {
            String name = found.group(1) != null ? found.group(1) : found.group(3);
            String set = args.getOrDefault(name, "");
            if (set.isEmpty() && found.group(2) != null) {
                set = found.group(2);
            }
            result = result.substring(0, found.start()) + set + result.substring(found.end());
        }
        return result;
    }

    private static String upstream(String dockerfile, String origin, String arg) {
        Matcher matcher = Pattern.compile(UPSTREAM_OF.pattern().formatted(Pattern.quote(arg)))
                .matcher(dockerfile);
        if (!matcher.find()) {
            throw new IllegalStateException(origin + " records no upstream "
                    + "address for " + arg + ". It is the `--build-arg " + arg + "=https://…` in "
                    + "that file's own override example, and the seed needs it to fill an empty "
                    + "store");
        }
        return matcher.group(1);
    }

    private static String pin(String dockerfile, String origin, String arg, String artifactId) {
        return pinLine(dockerfile, origin, arg, artifactId).group(2);
    }

    private static long bytes(String dockerfile, String origin, String arg, String artifactId) {
        return Long.parseLong(pinLine(dockerfile, origin, arg, artifactId).group(1));
    }

    /**
     * The comment line that carries this artifact's size and hash. Matched by ARTIFACT ID rather
     * than by file name: the comment names the upstream tarball
     * ({@code x86_64-linux-musl-native.tgz}) and the store names the versioned one
     * ({@code x86_64-linux-musl-native-11.2.1.tgz}), and the artifact id is the half both spell.
     */
    private static Matcher pinLine(String dockerfile, String origin, String arg,
                                   String artifactId) {
        for (String line : dockerfile.split("\n")) {
            if (!line.startsWith("#") || !line.contains(artifactId)) {
                continue;
            }
            Matcher pin = PIN.matcher(line);
            if (pin.find()) {
                return pin;
            }
        }
        throw new IllegalStateException(origin + " records no `<size> B "
                + "sha256 <hash>` for " + artifactId + " (" + arg + "). The pin belongs to that "
                + "repository, and the seed refuses to upload bytes it cannot check");
    }
}

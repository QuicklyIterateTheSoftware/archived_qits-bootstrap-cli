package eu.wohlben.qits.cli.bootstrap.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The committed Dockerfiles FROM the platform's own pull-through image mirror
 * ({@code mirror.qits.${QITS_DOMAIN}/{quay,redhat,hub}/…}, formerly
 * {@code mirror.dev.localhost:8080/…}), which IS qits-mirror — one of
 * the services the seed phase hand-builds. A cold start cannot pull through the mirror it is
 * starting, so a seed build gets the same Dockerfile with the mirror prefixes rewritten back to the
 * direct upstreams, fed on stdin.
 * <p>
 * <b>THE MIRROR'S OWN SEED BUILD IS THE SHARPEST CASE OF THAT AND NEEDS NO SPECIAL ARM.</b> It goes
 * through this rewrite like every other seed build, so the one image that cannot pull through
 * itself does not: its base layers come straight from quay.io and the Red Hat registry. A build
 * that skipped the rewrite would be a service waiting on a port it is the process behind.
 * <p>
 * Nothing on disk changes: the context is untouched, and every steady-state build (a CI run on a
 * running platform) still goes through the mirror.
 * <p>
 * <b>The same reasoning reaches past the {@code FROM} lines, into the build itself.</b> A service
 * Dockerfile resolves the platform's own jars from {@code https://registry.qits.$QITS_DOMAIN} and
 * Maven Central through {@code https://mirror.qits.$QITS_DOMAIN}, derived inside its build
 * {@code RUN}; the musl builder {@code ADD}s its two tarballs from the same registry.
 * During a bootstrap that is the LIVE platform, or nothing at all. {@link #localMaven} and
 * {@link #localToolchain} point both at the {@code qits-maven-seed} volume instead, handed to the
 * build as the named context {@link #SEED_M2_CONTEXT}, and Maven Central at its upstream. Both
 * refuse loudly rather than build through a server: a Dockerfile they cannot match, or one that
 * still names {@code registry.qits.} or {@code mirror.qits.} in a {@code RUN} or {@code ADD}
 * afterwards, stops the phase with the file and the missing line named.
 */
public final class SeedDockerfile {

    /**
     * The mirror host as the committed Dockerfiles spell it. <b>A literal, and it is derived from
     * nothing this run knows</b> — not from the mirror port knob, not from the environment name,
     * and not from this run's domain either. The FROM lines are TEXT IN OTHER REPOSITORIES: they say
     * {@code mirror.qits.${QITS_DOMAIN}} on every branch of the fleet, the build-arg reference
     * UNEXPANDED, whatever tier this run bootstraps and whatever domain it serves. Expanding it to
     * {@code mirror.qits.<this run's domain>} would match nothing in the file and silently stop
     * rewriting — which is a seed build waiting on the mirror it is the process behind.
     * <p>
     * It has moved three times, and every move was a fleet-wide edit of those FROM lines. It was
     * localhost:8081 until the byte-plane split, when the caches left qits-artifacts for
     * qits-platform-mirror and took the {@code {quay,redhat,hub}} namespaces with them; then
     * localhost:8082, the mirror's own host port, until unify-ingress closed that port and put the
     * cache behind the edge under a name, {@code mirror.dev.localhost:8080}; then, with qits-1402,
     * the mirror is addressed by its public edge name, {@code mirror.qits.$QITS_DOMAIN}, spelled
     * with the build-arg — a global {@code ARG QITS_DOMAIN} above the first FROM — so the literal
     * here is the unexpanded text. A Dockerfile still naming a spelling older than
     * {@link #LEGACY_MIRROR_HOST} fails on a running platform — a 404 from the hosted registry, or
     * a connection refused on a port nothing holds — rather than as anything a seed build could
     * work around.
     * <p>
     * Change this ONLY together with the fleet: the two spellings have to be the same string or
     * the rewrite is a no-op.
     */
    public static final String MIRROR_HOST = "registry.qits.${QITS_DOMAIN}";

    public static final String TRANSITIONAL_MIRROR_HOST = "mirror.qits.${QITS_DOMAIN}";

    /**
     * <b>The spelling before qits-1402, still rewritten.</b> The fleet does not release in one
     * step: until every repository has released its renamed FROM lines, a cold start meets both
     * spellings — possibly in the same boot — and each has to come back to the direct upstreams.
     * Drop this once no released Dockerfile names it.
     */
    public static final String LEGACY_MIRROR_HOST = "mirror.dev.localhost:8080";

    private SeedDockerfile() {
    }

    /**
     * The spellings the fleet's committed Dockerfiles may carry: {@link #MIRROR_HOST},
     * {@link #TRANSITIONAL_MIRROR_HOST} and {@link #LEGACY_MIRROR_HOST}.
     */
    public static String rewrite(String dockerfile) {
        return seedOnly(upstreams(upstreams(upstreams(dockerfile, MIRROR_HOST), TRANSITIONAL_MIRROR_HOST),
                LEGACY_MIRROR_HOST));
    }

    public static String read(Path dockerfile) throws IOException {
        return rewrite(Files.readString(dockerfile, StandardCharsets.UTF_8));
    }

    /**
     * @param mirrorHost the one mirror host the committed Dockerfiles name, when a caller knows
     *                   better than {@link #MIRROR_HOST} and {@link #LEGACY_MIRROR_HOST}
     */
    public static String rewrite(String dockerfile, String mirrorHost) {
        return seedOnly(upstreams(dockerfile, mirrorHost));
    }

    private static String upstreams(String dockerfile, String mirrorHost) {
        return dockerfile
                .replace(mirrorHost + "/quay/", "quay.io/")
                .replace(mirrorHost + "/redhat/", "registry.access.redhat.com/")
                .replace(mirrorHost + "/hub/", "docker.io/");
    }

    private static String seedOnly(String dockerfile) {
        return dockerfile
                // Maven waits for native-image but otherwise kept a large ergonomic heap alive.
                // Bound the parent so the compiler can use its heap under the recovery cgroup.
                .replace("./mvnw", "MAVEN_OPTS=\"-Xmx384m\" ./mvnw")
                // The committed Dockerfiles cap native-image at 4 GB, which the smaller services
                // build under. The largest (qits-projects, qits-workspaces) need more — native-image
                // asks for >4.44 GB and is OOM-killed at 4 GB. A seed build runs one at a time and
                // sees the whole host (no build cgroup cap here), so raise the ceiling to 6 GB for
                // every seed image rather than editing each Dockerfile.
                .replace(
                    "-Dquarkus.native.native-image-xmx=4g",
                    "-Dquarkus.native.native-image-xmx=6g");
    }

    public static String read(Path dockerfile, String mirrorHost) throws IOException {
        return rewrite(Files.readString(dockerfile, StandardCharsets.UTF_8), mirrorHost);
    }

    // --- the local stores ---------------------------------------------------------------------

    /**
     * The named build context a seed build reads the {@code qits-maven-seed} volume through — the
     * file-layout Maven repository {@code maven-seed} and the seed publishes deploy into, and where
     * {@code seed-toolchain} puts the musl tarballs.
     */
    public static final String SEED_M2_CONTEXT = "qits-m2";

    /** Where a rewritten build {@code RUN} sees that context. */
    static final String SEED_M2_TARGET = "/qits-m2";

    /** The bind mount a rewritten build {@code RUN} carries. Read-only, BuildKit's default. */
    static final String SEED_M2_MOUNT =
            "--mount=type=bind,from=" + SEED_M2_CONTEXT + ",target=" + SEED_M2_TARGET;

    /**
     * What {@code QITS_MAVEN_REPOSITORY_URL} becomes. A {@code file://} url is an ordinary Maven
     * repository url, and every repository's {@code .qits-maven-settings.xml} mirrors the pom's
     * {@code qits-maven} id onto whatever the variable holds; the {@code <server>} credential beside
     * that mirror is simply never asked for.
     */
    static final String LOCAL_REPOSITORY_URL = "file://" + SEED_M2_TARGET;

    /**
     * What {@code QITS_MAVEN_CENTRAL_URL} becomes: Central itself. Third-party jars come from
     * upstream in a seed build, like the base layers do. Non-empty on purpose — the settings file's
     * central profile activates on a non-empty value and reroutes {@code qits-central} here.
     */
    static final String UPSTREAM_CENTRAL_URL = "https://repo.maven.apache.org/maven2";

    /**
     * The hosted Maven as the committed Dockerfiles derive it, with or without braces around the
     * build-arg — the export form, the inline-assignment form and the literal
     * {@code -Dqits.maven.repository.url=} all spell this.
     */
    private static final Pattern REGISTRY_URL = Pattern.compile(
            "https?://registry\\.qits\\.\\$\\{?QITS_DOMAIN\\}?/artifacts/maven/maven");

    /** The Maven Central cache, spelled either the unified registry path or legacy mirror path. */
    private static final Pattern CENTRAL_URL = Pattern.compile(
            "https?://(?:registry\\.qits\\.\\$\\{?QITS_DOMAIN\\}?/artifacts/maven/central|mirror\\.qits\\.\\$\\{?QITS_DOMAIN\\}?/mirror/maven/central)");

    /**
     * A platform host under the reserved domain {@code .example}, which never resolves:
     * qits-workspace-oci's Dockerfile tests its own scripts with such names.
     */
    private static final Pattern EXAMPLE_HOST =
            Pattern.compile("(?:registry|mirror)\\.qits\\.(?:[a-z0-9-]+\\.)*example\\b(?![.-])");

    /** What may not survive in a {@code RUN} or {@code ADD} of a seed build. */
    private static final List<String> PLATFORM_HOSTS = List.of("registry.qits.", "mirror.qits.");

    /**
     * <b>A seed service's build {@code RUN}, resolving from the local file repository.</b>
     * <p>
     * Every {@code RUN} that names the hosted Maven gets {@link #SEED_M2_MOUNT} and has that url
     * replaced by {@link #LOCAL_REPOSITORY_URL} and the Central cache's by
     * {@link #UPSTREAM_CENTRAL_URL}. The values are replaced where they stand, so the
     * {@code export} form, the inline {@code VAR=value ./mvnw} form
     * and a literal {@code -Dqits.maven.repository.url=} come out alike. The secret mounts stay:
     * a seed build passes no secret, and the {@code || true} each Dockerfile carries reads that as
     * an empty credential the file repository never asks for.
     *
     * <p>
     * <b>A Go stage beside the Maven build gets the Go rewrite too</b> (qits-2830): qits-network-access
     * builds its node and companion helpers in a {@code golang} stage of the same Dockerfile, whose
     * download {@code RUN} fetches through the two platform hosts. It pins no platform Go module, so
     * that {@code RUN} is replaced by downloads from proxy.golang.org alone. The {@code qits} CLI's Go
     * stage pins some (qits-4726): {@link #localGo} points them at the volume.
     *
     * @param modules the platform Go modules of the repository's {@code go.mod}; none without one
     * @param origin what to name in a refusal — the Dockerfile's path
     * @throws IllegalStateException when no {@code RUN} names the hosted Maven, or when one still
     *                               names a platform host after the rewrite
     */
    public static String localMaven(String dockerfile, String origin,
                                    List<GoSeed.Module> modules) {
        List<String> out = new ArrayList<>();
        int rewritten = 0;
        for (String instruction : instructions(dockerfile)) {
            if (isInstruction(instruction, "RUN") && REGISTRY_URL.matcher(instruction).find()) {
                String local = CENTRAL_URL.matcher(
                        REGISTRY_URL.matcher(instruction)
                                .replaceAll(Matcher.quoteReplacement(LOCAL_REPOSITORY_URL)))
                        .replaceAll(Matcher.quoteReplacement(UPSTREAM_CENTRAL_URL));
                int run = keywordAt(local) + "RUN".length();
                out.add(local.substring(0, run) + " " + SEED_M2_MOUNT + " \\\n   "
                        + local.substring(run));
                rewritten++;
            } else {
                out.add(instruction);
            }
        }
        if (rewritten == 0) {
            throw new IllegalStateException(origin + " has no RUN that derives "
                    + "QITS_MAVEN_REPOSITORY_URL as https://registry.qits.$QITS_DOMAIN"
                    + "/artifacts/maven/maven, so the seed build cannot point it at the local "
                    + "repository in the qits-maven-seed volume. The Dockerfile changed shape: "
                    + "teach SeedDockerfile.localMaven the new one rather than let the build "
                    + "resolve the platform's jars from the live registry");
        }
        String result = String.join("", out);
        if (instructions(result).stream().anyMatch(instruction ->
                isInstruction(instruction, "RUN") && instruction.contains("go mod download"))) {
            return localGo(result, origin, modules);
        }
        refuseServers(result, origin);
        return result;
    }

    /** {@link #localMaven(String, String, List)} for a repository that pins no platform Go module. */
    public static String localMaven(String dockerfile, String origin) {
        return localMaven(dockerfile, origin, List.of());
    }

    /**
     * Where a Go seed build fetches third-party modules: proxy.golang.org itself, the upstream
     * qits-mirror caches, as Maven Central is for a Maven seed build. {@code off} after it, as in
     * the committed Dockerfiles: nothing else is asked.
     */
    static final String UPSTREAM_GOPROXY = "https://proxy.golang.org,off";

    /** A Go command that builds, and so resolves modules. */
    private static final Pattern GO_BUILD = Pattern.compile("\\bgo\\s+(build|install|vet|test|generate|list|run)\\b");

    /**
     * <b>A Go seed image's build, with the platform's modules out of the qits-maven-seed volume</b>
     * (qits-3155). See {@link GoSeed} for why a module is replaced by its source rather than fetched.
     * <p>
     * The {@code RUN} that downloads the modules is replaced whole. What it does in the committed
     * file is turn the build's credential into a netrc and fetch through the two platform hosts; a
     * seed build has neither a credential nor the hosts. The replacement points every platform
     * module at its directory in the volume with {@code go mod edit -replace} and downloads the
     * rest from proxy.golang.org. Every later {@code RUN} that runs a Go build gets the volume and
     * the same edit again, because {@code COPY . .} puts the committed {@code go.mod} back.
     *
     * @param modules what {@link GoSeed#modules} found in the repository's {@code go.mod}
     * @param origin  what to name in a refusal — the Dockerfile's path
     * @throws IllegalStateException when no {@code RUN} runs {@code go mod download}, when a Go
     *                               build {@code RUN} is in exec form, or when a platform host is
     *                               still reached afterwards
     */
    public static String localGo(String dockerfile, String origin, List<GoSeed.Module> modules) {
        StringBuilder edit = new StringBuilder();
        for (GoSeed.Module module : modules) {
            edit.append(edit.isEmpty() ? "go mod edit" : "").append(" -replace=")
                    .append(module.path()).append('=').append(module.seen(SEED_M2_TARGET));
        }
        List<String> out = new ArrayList<>();
        int downloads = 0;
        for (String instruction : instructions(dockerfile)) {
            if (!isInstruction(instruction, "RUN")) {
                out.add(instruction);
                continue;
            }
            int at = keywordAt(instruction);
            int run = at + "RUN".length();
            if (instruction.contains("go mod download")) {
                List<String> dirs = downloadDirs(instruction);
                if (dirs.isEmpty()) {
                    out.add(instruction.substring(0, at) + "RUN " + SEED_M2_MOUNT + " \\\n"
                            + "    set -eu; \\\n"
                            + (edit.isEmpty() ? "" : "    " + edit + "; \\\n")
                            + "    GOPROXY=" + UPSTREAM_GOPROXY + " go mod download\n");
                } else {
                    // Several modules, each downloaded in its own directory — qits-network-access's
                    // helpers and its SBOM tool. The edit would have to run in each of them and in
                    // every build after, which nothing here knows how to place yet.
                    if (!edit.isEmpty()) {
                        throw new IllegalStateException(origin + " downloads Go modules in "
                                + String.join(", ", dirs) + " and pins platform Go modules, which "
                                + "the seed rewrite cannot point at the volume per directory. "
                                + "Teach SeedDockerfile.localGo about it");
                    }
                    out.add(instruction.substring(0, at) + "RUN set -eu; \\\n    "
                            + dirs.stream().map(dir -> "(cd " + dir + " && GOPROXY="
                                    + UPSTREAM_GOPROXY + " go mod download)")
                                    .collect(java.util.stream.Collectors.joining(" && "))
                            + "\n");
                }
                downloads++;
            } else if (GO_BUILD.matcher(instruction.substring(run)).find()) {
                if (instruction.substring(run).strip().startsWith("[")) {
                    throw new IllegalStateException(origin + " runs a Go build in exec form ("
                            + instruction.strip() + "), which the seed rewrite cannot prefix with "
                            + "its go mod edit. Teach SeedDockerfile.localGo about it");
                }
                out.add(edit.isEmpty() ? instruction
                        : instruction.substring(0, run) + " " + SEED_M2_MOUNT + " \\\n    " + edit
                                + " && \\\n   " + instruction.substring(run));
            } else {
                out.add(instruction);
            }
        }
        if (downloads == 0) {
            throw new IllegalStateException(origin + " has no RUN that runs `go mod download`, so "
                    + "the seed build cannot point the platform's Go modules at the qits-maven-seed "
                    + "volume. The Dockerfile changed shape: teach SeedDockerfile.localGo the new one "
                    + "rather than let the build fetch them from the live registry");
        }
        String result = String.join("", out);
        refuseServers(result, origin);
        return result;
    }

    /** {@code (cd <dir> && go mod download)}: a download made in a module's own directory. */
    private static final Pattern DOWNLOAD_IN_DIR =
            Pattern.compile("cd\\s+([^\\s&;()]+)\\s*&&\\s*go mod download");

    /** The directories a download {@code RUN} changes into first, in order; empty for none. */
    private static List<String> downloadDirs(String instruction) {
        List<String> dirs = new ArrayList<>();
        Matcher matcher = DOWNLOAD_IN_DIR.matcher(instruction);
        while (matcher.find()) {
            dirs.add(matcher.group(1));
        }
        return dirs;
    }

    /**
     * <b>The musl builder's two {@code ADD $<NAME>_URL <dest>}, as copies out of the local file
     * repository.</b>
     * <p>
     * The tarballs are where {@code seed-toolchain} deployed them, at their Maven path under the
     * {@link #SEED_M2_CONTEXT} context, so each {@code ADD} becomes
     * {@code COPY --from=qits-m2 /<store path> <dest>} and the {@code *_URL} build-args go unread.
     * Bytes that hashed to the Dockerfile's own pin when they were downloaded, then, and no server
     * in between.
     *
     * @param tarballs what {@link MuslToolchain#read} found in the same Dockerfile
     * @param origin   what to name in a refusal
     * @throws IllegalStateException when a tarball's {@code ADD} is not there, or when any
     *                               {@code ADD} of a {@code *_URL} or any platform host survives
     */
    public static String localToolchain(String dockerfile, String origin,
                                        List<MuslToolchain.Tarball> tarballs) {
        String result = dockerfile;
        for (MuslToolchain.Tarball tarball : tarballs) {
            Pattern add = Pattern.compile("(?m)^([ \\t]*)ADD[ \\t]+\\$\\{?"
                    + Pattern.quote(tarball.arg()) + "\\}?[ \\t]+(\\S+)[ \\t]*$");
            Matcher matcher = add.matcher(result);
            if (!matcher.find()) {
                throw new IllegalStateException(origin + " has no `ADD $" + tarball.arg()
                        + " <dest>` line, so the seed build cannot hand it " + tarball.storePath()
                        + " out of the qits-maven-seed volume. The Dockerfile changed shape: teach "
                        + "SeedDockerfile.localToolchain the new one rather than let the build "
                        + "fetch the tarball from a server");
            }
            result = matcher.replaceAll(Matcher.quoteReplacement(matcher.group(1)) + "COPY --from="
                    + SEED_M2_CONTEXT + " /" + Matcher.quoteReplacement(tarball.storePath()) + " "
                    + Matcher.quoteReplacement(matcher.group(2)));
        }
        for (String instruction : instructions(result)) {
            if (isInstruction(instruction, "ADD") && instruction.contains("_URL")) {
                throw new IllegalStateException(origin + " still ADDs a *_URL after the seed "
                        + "rewrite (" + instruction.strip() + "), which would fetch from whatever "
                        + "that build-arg names. Teach SeedDockerfile.localToolchain about it");
            }
        }
        refuseServers(result, origin);
        return result;
    }

    /**
     * The last word on both rewrites, and the whole check for a seed image that resolves no jars:
     * no {@code RUN} and no {@code ADD} of a seed build names a platform host. Comments,
     * {@code ARG} defaults and {@code FROM} lines are not fetched from by the build and are not
     * asked about — the {@code FROM} lines are {@link #rewrite}'s. A name under {@code .example}
     * passes.
     *
     * @return the Dockerfile, unchanged
     */
    public static String refuseServers(String dockerfile, String origin) {
        for (String instruction : instructions(dockerfile)) {
            if (!isInstruction(instruction, "RUN") && !isInstruction(instruction, "ADD")) {
                continue;
            }
            for (String line : instruction.split("\n")) {
                if (line.strip().startsWith("#")) {
                    continue;
                }
                String real = EXAMPLE_HOST.matcher(line).replaceAll("");
                for (String host : PLATFORM_HOSTS) {
                    if (real.contains(host)) {
                        throw new IllegalStateException(origin + " still reaches " + host
                                + "… in a build step after the seed rewrite: `" + line.strip()
                                + "`. A seed build resolves from the qits-maven-seed volume and "
                                + "from upstream only; teach SeedDockerfile about this line");
                    }
                }
            }
        }
        return dockerfile;
    }

    // --- a file of several stages, of which a seed build takes some ------------------------------

    private static final Pattern STAGE_NAME = Pattern.compile("(?is)^FROM\\s+.*\\sAS\\s+(\\S+)\\s*$");

    /** A stage or image another stage is built on or copies from: {@code FROM x}, {@code from=x}. */
    private static final Pattern STAGE_READ =
            Pattern.compile("(?i)(?:^FROM\\s+(?:--\\S+\\s+)*|\\bfrom=)([^\\s,]+)");

    /**
     * <b>The global {@code ARG}s and the named stages of a Dockerfile, and nothing else of it</b>, in
     * the order they are named, so the last one is what a build of the result exports. For a
     * repository whose one Dockerfile builds more than the seed needs: the other stages are never
     * looked at, neither by the build nor by {@link #refuseServers}.
     *
     * @param origin what to name in a refusal — the Dockerfile's repository and path
     * @throws IllegalStateException when a named stage is not there, or reads a stage that is not
     *                               named: BuildKit would take that name for an image of Docker Hub
     */
    public static String stages(String dockerfile, String origin, List<String> names) {
        StringBuilder global = new StringBuilder();
        java.util.Map<String, StringBuilder> all = new java.util.LinkedHashMap<>();
        StringBuilder current = global;
        for (String instruction : instructions(dockerfile)) {
            if (isInstruction(instruction, "FROM")) {
                current = new StringBuilder();
                Matcher name = STAGE_NAME.matcher(instruction.substring(keywordAt(instruction)));
                if (name.matches()) {
                    all.put(name.group(1).toLowerCase(java.util.Locale.ROOT), current);
                }
            }
            current.append(instruction);
        }
        StringBuilder cut = new StringBuilder(global);
        for (String name : names) {
            StringBuilder stage = all.get(name);
            if (stage == null) {
                throw new IllegalStateException(origin + " has no `FROM … AS " + name + "` stage. "
                        + "The seed builds from its stages " + String.join(", ", names)
                        + " and cannot guess at others: the Dockerfile changed shape");
            }
            for (String instruction : instructions(stage.toString())) {
                Matcher read = STAGE_READ.matcher(instruction.substring(
                        Math.max(0, keywordAt(instruction))));
                while (read.find()) {
                    String other = read.group(1).toLowerCase(java.util.Locale.ROOT);
                    if (all.containsKey(other) && !names.contains(other)) {
                        throw new IllegalStateException(origin + "'s stage " + name + " reads the "
                                + "stage " + other + ", which the seed does not take: it builds from "
                                + String.join(", ", names) + ". The Dockerfile changed shape: name "
                                + other + " where the seed names those");
                    }
                }
            }
            cut.append(stage);
        }
        return cut.toString();
    }

    /** Stops on a Dockerfile without this stage, which a seed build exports by name. */
    public static String requireStage(String dockerfile, String origin, String name) {
        for (String instruction : instructions(dockerfile)) {
            if (isInstruction(instruction, "FROM")) {
                Matcher stage = STAGE_NAME.matcher(instruction.substring(keywordAt(instruction)));
                if (stage.matches() && stage.group(1).equalsIgnoreCase(name)) {
                    return dockerfile;
                }
            }
        }
        throw new IllegalStateException(origin + " has no `FROM … AS " + name + "` stage, which the "
                + "seed build exports. The Dockerfile changed shape");
    }

    // --- platform-built bases, from this run's own builds (qits-889) ------------------------------

    private static final Pattern GLOBAL_ARG = Pattern.compile("(?m)^ARG[ \\t]+([A-Za-z0-9_]+)=(\\S*)[ \\t]*$");

    /**
     * The committed default of a build argument — {@code ARG <name>=<value>} — or null when the file
     * declares none. The FIRST declaration is the answer, because that is the global one a
     * {@code FROM} reads; a stage's own {@code ARG <name>} redeclaration carries no default.
     */
    public static String argDefault(String dockerfile, String name) {
        Matcher matcher = GLOBAL_ARG.matcher(dockerfile);
        while (matcher.find()) {
            if (matcher.group(1).equals(name)) {
                return matcher.group(2);
            }
        }
        return null;
    }

    /** The tag of an image reference — what follows its last {@code :} after the last {@code /}. */
    public static String tagOf(String reference) {
        if (reference == null) {
            return null;
        }
        int slash = reference.lastIndexOf('/');
        int colon = reference.lastIndexOf(':');
        return colon > slash ? reference.substring(colon + 1) : null;
    }

    /**
     * <b>A base image this platform builds, taken from THIS RUN's build and from no registry.</b>
     * <p>
     * The image Dockerfiles name their platform-built base as a build argument whose default is the
     * live registry — {@code ARG WORKSPACE_BASE=registry.qits.${QITS_DOMAIN}/qits/workspace-base:<pin>}
     * — and {@code FROM ${WORKSPACE_BASE}}. This rewrites every default of that argument to the
     * LOCAL reference the bootstrap built the base under, which the build then resolves through a
     * named context ({@link Docker} {@code LocalBase}): qits-buildkitd is its own daemon and cannot
     * see the host's image store, so the reference alone would be a pull from Docker Hub.
     * <p>
     * <b>It refuses rather than guesses</b>: a file that declares no default for the argument
     * changed shape, and building it would reach for whatever its FROM now names.
     */
    public static String localBase(String dockerfile, String origin, String arg, String localRef) {
        Pattern declared = Pattern.compile("(?m)^(ARG[ \\t]+" + Pattern.quote(arg) + ")=\\S*[ \\t]*$");
        Matcher matcher = declared.matcher(dockerfile);
        if (!matcher.find()) {
            throw new IllegalStateException(origin + " declares no `ARG " + arg + "=<image>`, so "
                    + "the seed build cannot hand it " + localRef + " from this run's own build. The "
                    + "Dockerfile changed shape: teach SeedDockerfile.localBase the new one rather "
                    + "than let the build pull its base from a registry");
        }
        return matcher.replaceAll(Matcher.quoteReplacement(matcher.group(1) + "=" + localRef));
    }

    /** The path of the store's {@code qits} binaries, which only a download of one names. */
    private static final String CLI_DOWNLOAD = "/artifacts/daemons/qits-platform-access-cli/";

    /**
     * <b>The {@code qits} binary of a qits-workspace-oci release before qits-4393, from the build
     * context.</b> Its {@code RUN} downloads the binary from the registry, at the version in the
     * pom. A seed build has no registry, so a copy of {@code qits} takes the place of that
     * {@code RUN}. Releases before qits-3748 copy {@code qits} themselves and stay as they are.
     */
    public static String localCli(String dockerfile, String origin, String version) {
        List<String> out = new ArrayList<>();
        boolean copied = false;
        for (String instruction : instructions(dockerfile)) {
            if (isInstruction(instruction, "RUN") && instruction.contains(CLI_DOWNLOAD)) {
                out.add(instruction.substring(0, keywordAt(instruction))
                        + "COPY --chmod=0755 qits /usr/local/bin/qits\n"
                        + "RUN qits --help >/dev/null && echo \"qits=" + version
                        + "\" > /etc/qits-cli-version\n");
                copied = true;
            } else {
                out.add(instruction);
                copied |= isInstruction(instruction, "COPY")
                        && instruction.contains("qits /usr/local/bin/qits");
            }
        }
        if (!copied) {
            throw new IllegalStateException(origin + " neither downloads nor copies the qits "
                    + "binary in a way this boot knows. The Dockerfile changed shape: teach "
                    + "SeedDockerfile.localCli the new one");
        }
        return String.join("", out);
    }

    /**
     * {@link #localBase} for a base argument declared WITHOUT a default ({@code ARG CI_SLOT_IMAGE}):
     * the declaration gets the local reference as its default. A file that declares the argument
     * with a default is handed to {@link #localBase}; one that does not declare it is refused.
     */
    public static String localBaseUnset(String dockerfile, String origin, String arg,
                                        String localRef) {
        Pattern bare = Pattern.compile("(?m)^(ARG[ \\t]+" + Pattern.quote(arg) + ")[ \\t]*$");
        Matcher matcher = bare.matcher(dockerfile);
        if (!matcher.find()) {
            return localBase(dockerfile, origin, arg, localRef);
        }
        return matcher.replaceAll(Matcher.quoteReplacement(matcher.group(1) + "=" + localRef));
    }

    private static final Pattern FROM_ARG = Pattern.compile("\\$\\{?([A-Za-z0-9_]+)\\}?");

    /**
     * <b>No stage of the file starts from a platform registry</b> — neither a {@code FROM} that
     * names {@code registry.qits.}/{@code mirror.qits.} after {@link #rewrite}, nor a build argument
     * a {@code FROM} reads whose default still does. {@link #refuseServers} looks at the build
     * steps; this is the same refusal for the bases, which a platform-built base needs and an
     * upstream one never did.
     */
    public static String refusePlatformBases(String dockerfile, String origin) {
        for (String instruction : instructions(dockerfile)) {
            if (!isInstruction(instruction, "FROM")) {
                continue;
            }
            // The instruction's own lines: the comment paragraph above it rides in the piece.
            String from = instruction.lines().map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .collect(java.util.stream.Collectors.joining(" "));
            List<String> named = new ArrayList<>(List.of(from));
            Matcher arg = FROM_ARG.matcher(from);
            while (arg.find()) {
                String value = argDefault(dockerfile, arg.group(1));
                if (value != null) {
                    named.add(value);
                }
            }
            for (String text : named) {
                for (String host : PLATFORM_HOSTS) {
                    if (text.contains(host)) {
                        throw new IllegalStateException(origin + " still starts a stage from "
                                + host + "… after the seed rewrite: `" + from + "` (" + text
                                + "). A seed build takes a platform-built base from this run's "
                                + "own build; teach SeedDockerfile.localBase about this argument");
                    }
                }
            }
        }
        return dockerfile;
    }

    /**
     * The file cut into instructions, each with its continuation lines and the comment and blank
     * lines before it, so joining the pieces gives the file back byte for byte. A line ending in a
     * backslash continues the instruction; a comment line inside one does not end it, which is how
     * the Dockerfile parser reads it too.
     */
    static List<String> instructions(String dockerfile) {
        List<String> pieces = new ArrayList<>();
        StringBuilder piece = new StringBuilder();
        boolean continued = false;
        for (String line : dockerfile.split("(?<=\n)", -1)) {
            if (line.isEmpty()) {
                continue;
            }
            piece.append(line);
            String body = line.stripTrailing();
            if (body.isEmpty() || body.strip().startsWith("#")) {
                continue;
            }
            continued = body.endsWith("\\");
            if (!continued) {
                pieces.add(piece.toString());
                piece.setLength(0);
            }
        }
        if (!piece.isEmpty()) {
            pieces.add(piece.toString());
        }
        return pieces;
    }

    /** Whether a piece of {@link #instructions} is this instruction, comments before it aside. */
    private static boolean isInstruction(String piece, String keyword) {
        int at = keywordAt(piece);
        if (at < 0 || !piece.regionMatches(true, at, keyword, 0, keyword.length())) {
            return false;
        }
        int after = at + keyword.length();
        return after == piece.length() || Character.isWhitespace(piece.charAt(after));
    }

    /**
     * Where the instruction keyword of a piece starts: the first character of its first line that
     * is neither blank nor a comment, or -1 for a piece that is only comments.
     */
    private static int keywordAt(String piece) {
        int offset = 0;
        for (String line : piece.split("(?<=\n)")) {
            String body = line.strip();
            if (!body.isEmpty() && !body.startsWith("#")) {
                return offset + line.indexOf(body.charAt(0));
            }
            offset += line.length();
        }
        return -1;
    }
}

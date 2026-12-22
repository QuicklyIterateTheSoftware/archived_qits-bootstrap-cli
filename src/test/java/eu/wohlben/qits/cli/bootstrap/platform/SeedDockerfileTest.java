package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A cold start cannot pull through the mirror it is starting, so a seed build gets the committed
 * Dockerfile with the mirror prefixes rewritten back to the direct upstreams.
 */
class SeedDockerfileTest {

    /**
     * <b>The spelling since qits-1402: the mirror's public edge name, with the build-arg left
     * unexpanded.</b> The rewrite matches the TEXT of the committed file, so it is
     * {@code ${QITS_DOMAIN}} it has to find, not whatever domain this run serves.
     */
    @Test
    void rewritesEveryMirrorPrefixBackToItsUpstream() {
        String dockerfile = """
                ARG QITS_DOMAIN=wohlben.eu
                FROM mirror.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
                FROM mirror.qits.${QITS_DOMAIN}/redhat/ubi9/ubi-minimal:9.6
                COPY --from=mirror.qits.${QITS_DOMAIN}/hub/library/node:24-alpine /usr/local /usr/local
                """;

        String rewritten = SeedDockerfile.rewrite(dockerfile);

        assertThat(rewritten).contains("FROM quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25");
        assertThat(rewritten).contains("FROM registry.access.redhat.com/ubi9/ubi-minimal:9.6");
        assertThat(rewritten).contains("COPY --from=docker.io/library/node:24-alpine");
        assertThat(rewritten).doesNotContain("mirror.qits.");
    }

    /** Unified registry pull-through prefixes rewrite back to upstream while hosted paths stay. */
    @Test
    void rewritesUnifiedRegistryPullThroughPrefixesToUpstream() {
        String dockerfile = """
                ARG QITS_DOMAIN=wohlben.eu
                FROM registry.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
                FROM registry.qits.${QITS_DOMAIN}/redhat/ubi9/ubi-minimal:9.6
                COPY --from=registry.qits.${QITS_DOMAIN}/hub/library/node:24-alpine /usr/local /usr/local
                FROM registry.qits.${QITS_DOMAIN}/qits/build-images/ci-base:latest
                """;

        String rewritten = SeedDockerfile.rewrite(dockerfile);

        assertThat(rewritten).contains("FROM quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25");
        assertThat(rewritten).contains("FROM registry.access.redhat.com/ubi9/ubi-minimal:9.6");
        assertThat(rewritten).contains("COPY --from=docker.io/library/node:24-alpine");
        assertThat(rewritten).contains("FROM registry.qits.${QITS_DOMAIN}/qits/build-images/ci-base:latest");
    }

    /**
     * <b>The spelling before qits-1402 is still rewritten</b>, because the fleet releases one
     * repository at a time and a cold start meets both — possibly in one file, as an ARG default
     * and a FROM line that were edited apart.
     */
    @Test
    void rewritesTheLegacySpellingToo() {
        String dockerfile = """
                ARG RUNTIME_BASE=mirror.dev.localhost:8080/redhat/ubi9/ubi-minimal:9.6
                FROM mirror.dev.localhost:8080/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
                FROM mirror.qits.${QITS_DOMAIN}/hub/library/node:24-alpine AS ui
                COPY --from=mirror.dev.localhost:8080/hub/library/node:24-alpine /usr/local /usr/local
                FROM ${RUNTIME_BASE}
                """;

        String rewritten = SeedDockerfile.rewrite(dockerfile);

        assertThat(rewritten).contains("ARG RUNTIME_BASE=registry.access.redhat.com/ubi9/ubi-minimal:9.6");
        assertThat(rewritten).contains("FROM quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25");
        assertThat(rewritten).contains("FROM docker.io/library/node:24-alpine AS ui");
        assertThat(rewritten).contains("COPY --from=docker.io/library/node:24-alpine");
        assertThat(rewritten).doesNotContain("mirror.dev.localhost").doesNotContain("mirror.qits.");
    }

    /** The two-argument form rewrites exactly the host it is given, and only that. */
    @Test
    void theExplicitHostFormRewritesOnlyThatHost() {
        String dockerfile = """
                FROM mirror.example:9000/quay/one
                FROM mirror.dev.localhost:8080/quay/two
                """;

        assertThat(SeedDockerfile.rewrite(dockerfile, "mirror.example:9000"))
                .contains("FROM quay.io/one")
                .contains("FROM mirror.dev.localhost:8080/quay/two");
    }

    /** The seed-only edits are made once even though two hosts are rewritten. */
    @Test
    void boundsMavenOnceWhateverTheSpelling() {
        String dockerfile = "FROM mirror.qits.${QITS_DOMAIN}/quay/x\nRUN ./mvnw package\n";

        assertThat(SeedDockerfile.rewrite(dockerfile))
                .containsOnlyOnce("MAVEN_OPTS=");
    }

    @Test
    void rewritesEveryOccurrenceNotJustTheFirst() {
        String dockerfile = """
                FROM mirror.qits.${QITS_DOMAIN}/quay/one
                FROM mirror.qits.${QITS_DOMAIN}/quay/two
                """;

        assertThat(SeedDockerfile.rewrite(dockerfile).lines().filter(l -> l.startsWith("FROM quay.io/"))
                .count()).isEqualTo(2);
    }

    @Test
    void leavesADockerfileWithNoMirrorRefsUntouched() {
        String dockerfile = "FROM docker.io/library/nginx:alpine\nEXPOSE 80\n";

        assertThat(SeedDockerfile.rewrite(dockerfile)).isEqualTo(dockerfile);
    }

    @Test
    void boundsMavenAndRaisesTheNativeHeap() {
        String dockerfile = "RUN ./mvnw package -Dquarkus.native.native-image-xmx=4g\n";

        assertThat(SeedDockerfile.rewrite(dockerfile))
                .contains("-Dquarkus.native.native-image-xmx=6g")
                .doesNotContain("native-image-xmx=4g")
                .contains("MAVEN_OPTS=\"-Xmx384m\" ./mvnw");
    }

    @Test
    void doesNotRewriteAnUnrelatedMirrorRef() {
        // Only the three upstream namespaces are the mirror's; any other path under the same host
        // is left alone.
        String dockerfile = "FROM mirror.qits.${QITS_DOMAIN}/qits/build-images/ci-base:latest\n"
                + "FROM mirror.dev.localhost:8080/qits/build-images/ci-base:latest\n";

        assertThat(SeedDockerfile.rewrite(dockerfile)).isEqualTo(dockerfile);
    }

    /**
     * <b>The hosted registry is not the mirror, and a rewrite that touched it would break the one
     * image reference a seed build must keep.</b> The platform's own images come from qits-artifacts
     * — at registry.qits.$QITS_DOMAIN since qits-1402, at registry.&lt;env&gt;.localhost through
     * the edge before it, and at localhost:8081 on the machines that still spell the old host port
     * — and no cache stands in front of them.
     */
    @Test
    void leavesTheHostedRegistryAlone() {
        assertThat(SeedDockerfile.rewrite("FROM localhost:8081/qits/build-images/ci-base:latest\n"))
                .isEqualTo("FROM localhost:8081/qits/build-images/ci-base:latest\n");
        assertThat(SeedDockerfile.rewrite(
                "FROM registry.dev.localhost:8080/qits/build-images/ci-base:latest\n"))
                .isEqualTo("FROM registry.dev.localhost:8080/qits/build-images/ci-base:latest\n");
        assertThat(SeedDockerfile.rewrite(
                "FROM registry.qits.${QITS_DOMAIN}/qits/build-images/ci-base:latest\n"))
                .isEqualTo("FROM registry.qits.${QITS_DOMAIN}/qits/build-images/ci-base:latest\n");
    }

    /**
     * The spellings older than the legacy one are not rewritten, and that is the cost of the
     * constants being LITERALS: a Dockerfile still naming the mirror's retired host port is left
     * as it is, and the seed build fails on a port nothing holds rather than pulling from the wrong
     * place. The fleet's FROM lines and these constants move together.
     */
    @Test
    void leavesARetiredMirrorSpellingAlone() {
        String dockerfile = "FROM localhost:8082/quay/quarkus/ubi9-quarkus-mandrel-builder-image\n";

        assertThat(SeedDockerfile.rewrite(dockerfile)).isEqualTo(dockerfile);
    }

    // --- the local stores: jars and toolchain out of the qits-maven-seed volume ---------------

    /**
     * The real Dockerfiles, copied from their repositories at the time of writing. A repository
     * that changes the shape of its build RUN makes {@link SeedDockerfile#localMaven} refuse at
     * boot; refresh the copy here together with the rewrite.
     */
    private static String fixture(String name) {
        try (InputStream in = SeedDockerfileTest.class.getResourceAsStream(
                "/seed-dockerfiles/" + name)) {
            assertThat(in).as(name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- the Go seed build (qits-3155) -----------------------------------------------------------

    private static final List<GoSeed.Module> GO_MODULES = GoSeed.modules("""
            module qits.wohlben.eu/qits-githost-goservice

            require (
            	github.com/jackc/pgx/v5 v5.13.0
            	qits.wohlben.eu/qits-eventstream-golib v0.20261204.201138
            	qits.wohlben.eu/qits-integrations-golib v0.20261205.92344
            )
            """);

    /**
     * The Go git host's real Dockerfile: its download RUN is replaced by one that points the
     * platform's modules at the volume and asks proxy.golang.org for the rest, and its build RUN
     * gets the volume and the same edit, because {@code COPY . .} puts the committed go.mod back.
     */
    @Test
    void theGoGitHostResolvesThePlatformsModulesFromTheVolume() {
        String origin = "qits-githost-goservice/docker/Dockerfile";
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(
                fixture("qits-githost-goservice.Dockerfile")), origin, GO_MODULES);
        String edit = "go mod edit"
                + " -replace=qits.wohlben.eu/qits-eventstream-golib="
                + "/qits-m2/go/qits-eventstream-golib@2026.1204.201138"
                + " -replace=qits.wohlben.eu/qits-integrations-golib="
                + "/qits-m2/go/qits-integrations-golib@2026.1205.92344";

        assertThat(buildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits."));
        assertThat(seed).contains("FROM docker.io/library/golang:")
                .contains("FROM registry.access.redhat.com/ubi9/ubi-minimal:");
        assertThat(count(seed, "--mount=type=bind,from=qits-m2,target=/qits-m2")).isEqualTo(2);
        assertThat(count(seed, edit)).isEqualTo(2);
        assertThat(seed).contains("GOPROXY=https://proxy.golang.org,off go mod download")
                .contains(edit + " && \\\n    GOPROXY=off go build")
                .doesNotContain("qits-netrc");
        // Everything else of the file is as committed.
        assertThat(seed).contains("COPY go.mod go.sum ./").contains("COPY . .")
                .contains("microdnf install");
    }

    /**
     * <b>The Go workspaces service's real Dockerfile and go.mod</b> (qits-3354): every platform
     * module it pins — three libraries and seven golden-masters modules — points at the volume, in
     * the download and in the build, and nothing a build runs names a platform host.
     */
    @Test
    void theGoWorkspacesServiceResolvesThePlatformsModulesFromTheVolume() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/test/resources/estate/qits-workspaces-goservice/files/"
                        + "go.mod.fixture")));
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(
                        fixture("qits-workspaces-goservice.Dockerfile")),
                "qits-workspaces-goservice/docker/Dockerfile", modules);

        assertThat(modules).extracting(GoSeed.Module::repository).containsExactlyInAnyOrder(
                "qits-certificates-golden-masters", "qits-ci-golden-masters",
                "qits-events-golden-masters", "qits-eventstream-golib",
                "qits-idp-golden-masters", "qits-integrations-golib",
                "qits-projects-golden-masters", "qits-system-golden-masters", "qits-system-golib",
                "qits-workspace-daemon-golden-masters");
        // The workspace pin names the registry and is no build input (qits-3931).
        assertThat(buildLines(seed)).filteredOn(line -> !line.startsWith("ARG WORKSPACE_IMAGE="))
                .noneMatch(line -> line.contains("registry.qits.")
                        || line.contains("mirror.qits."));
        assertThat(count(seed, "--mount=type=bind,from=qits-m2,target=/qits-m2")).isEqualTo(2);
        for (GoSeed.Module module : modules) {
            assertThat(count(seed, "-replace=" + module.path() + "=" + module.seen("/qits-m2")))
                    .as(module.path()).isEqualTo(2);
        }
        assertThat(seed).contains("GOPROXY=https://proxy.golang.org,off go mod download")
                .contains("GOPROXY=off go build").doesNotContain("qits-netrc");
    }

    /**
     * <b>The Go registry's real Dockerfile and go.mod</b> (qits-3560): every platform module it
     * pins points at the volume, in the download and in the build, and nothing a build runs names
     * a platform host. Its seed image cannot ask the registry it is about to become.
     */
    @Test
    void theGoRegistryResolvesThePlatformsModulesFromTheVolume() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/test/resources/estate/qits-artifacts-goservice/files/"
                        + "go.mod.fixture")));
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(
                        fixture("qits-artifacts-goservice.Dockerfile")),
                "qits-artifacts-goservice/docker/Dockerfile", modules);

        assertThat(modules).extracting(GoSeed.Module::repository).contains(
                "qits-eventstream-golib", "qits-integrations-golib",
                "qits-workspaces-golden-masters");
        assertThat(buildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits."));
        for (GoSeed.Module module : modules) {
            assertThat(count(seed, "-replace=" + module.path() + "=" + module.seen("/qits-m2")))
                    .as(module.path()).isEqualTo(2);
        }
        assertThat(seed).contains("GOPROXY=off go build").doesNotContain("qits-netrc");
    }

    /**
     * <b>The Go event bus's real Dockerfile and go.mod</b> (qits-3707): every platform module it
     * pins points at the volume, in the download and in the build, and nothing a build runs names
     * a platform host.
     */
    @Test
    void theGoEventsServiceResolvesThePlatformsModulesFromTheVolume() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/test/resources/estate/qits-events-goservice/files/"
                        + "go.mod.fixture")));
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(
                        fixture("qits-events-goservice.Dockerfile")),
                "qits-events-goservice/docker/Dockerfile", modules);

        assertThat(modules).extracting(GoSeed.Module::repository).containsExactlyInAnyOrder(
                "qits-certificates-golden-masters", "qits-idp-golden-masters",
                "qits-integrations-golib");
        assertThat(buildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits."));
        assertThat(count(seed, "--mount=type=bind,from=qits-m2,target=/qits-m2")).isEqualTo(2);
        for (GoSeed.Module module : modules) {
            assertThat(count(seed, "-replace=" + module.path() + "=" + module.seen("/qits-m2")))
                    .as(module.path()).isEqualTo(2);
        }
        assertThat(seed).contains("GOPROXY=https://proxy.golang.org,off go mod download")
                .contains("GOPROXY=off go build").doesNotContain("qits-netrc");
    }

    /**
     * <b>The Go network-access service's real Dockerfile and go.mod</b> (qits-4248): every platform
     * module it pins points at the volume, in the download and in the build, and nothing a build
     * runs names a platform host.
     */
    @Test
    void theGoNetworkAccessServiceResolvesThePlatformsModulesFromTheVolume() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/test/resources/estate/qits-network-access-goservice/files/"
                        + "go.mod.fixture")));
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(
                        fixture("qits-network-access-goservice.Dockerfile")),
                "qits-network-access-goservice/docker/Dockerfile", modules);

        assertThat(modules).extracting(GoSeed.Module::repository).containsExactlyInAnyOrder(
                "qits-certificates-golden-masters", "qits-events-golden-masters",
                "qits-eventstream-golib", "qits-idp-golden-masters",
                "qits-integrations-golib", "qits-system-golden-masters");
        assertThat(buildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits."));
        assertThat(count(seed, "--mount=type=bind,from=qits-m2,target=/qits-m2")).isEqualTo(2);
        for (GoSeed.Module module : modules) {
            assertThat(count(seed, "-replace=" + module.path() + "=" + module.seen("/qits-m2")))
                    .as(module.path()).isEqualTo(2);
        }
        assertThat(seed).contains("GOPROXY=https://proxy.golang.org,off go mod download")
                .contains("GOPROXY=off go build").doesNotContain("qits-netrc");
    }

    /**
     * <b>The Go deployments service's real Dockerfile and go.mod</b> (qits-4281): every platform
     * module it pins points at the volume, in the download and in the build, and nothing a build
     * runs names a platform host.
     */
    @Test
    void theGoDeploymentsServiceResolvesThePlatformsModulesFromTheVolume() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/test/resources/estate/qits-deployments-goservice/files/"
                        + "go.mod.fixture")));
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(
                        fixture("qits-deployments-goservice.Dockerfile")),
                "qits-deployments-goservice/docker/Dockerfile", modules);

        assertThat(modules).extracting(GoSeed.Module::repository).containsExactlyInAnyOrder(
                "qits-certificates-golden-masters", "qits-events-golden-masters",
                "qits-eventstream-golib", "qits-idp-golden-masters",
                "qits-integrations-golib");
        assertThat(buildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits."));
        assertThat(count(seed, "--mount=type=bind,from=qits-m2,target=/qits-m2")).isEqualTo(2);
        for (GoSeed.Module module : modules) {
            assertThat(count(seed, "-replace=" + module.path() + "=" + module.seen("/qits-m2")))
                    .as(module.path()).isEqualTo(2);
        }
        assertThat(seed).contains("GOPROXY=https://proxy.golang.org,off go mod download")
                .contains("GOPROXY=off go build").doesNotContain("qits-netrc");
    }

    /**
     * <b>The Go projects service's real Dockerfile and go.mod</b> (qits-3398): every platform
     * module it pins points at the volume, in the download and in the build, and nothing a build
     * runs names a platform host. Its one registry reference is the agent image pin, a global
     * build argument no build step reads.
     */
    @Test
    void theGoProjectsServiceResolvesThePlatformsModulesFromTheVolume() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/test/resources/estate/qits-projects-goservice/files/"
                        + "go.mod.fixture")));
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(
                        fixture("qits-projects-goservice.Dockerfile")),
                "qits-projects-goservice/docker/Dockerfile", modules);

        assertThat(modules).extracting(GoSeed.Module::repository).contains(
                "qits-eventstream-golib", "qits-idp-golden-masters", "qits-integrations-golib");
        assertThat(buildLines(seed)).filteredOn(line -> !line.startsWith("ARG PROJECT_AGENT_IMAGE="))
                .noneMatch(line -> line.contains("registry.qits.") || line.contains("mirror.qits."));
        assertThat(SeedDockerfile.refusePlatformBases(seed, "qits-projects-goservice"))
                .isEqualTo(seed);
        assertThat(count(seed, "--mount=type=bind,from=qits-m2,target=/qits-m2")).isEqualTo(2);
        for (GoSeed.Module module : modules) {
            assertThat(count(seed, "-replace=" + module.path() + "=" + module.seen("/qits-m2")))
                    .as(module.path()).isEqualTo(2);
        }
        assertThat(seed).contains("GOPROXY=https://proxy.golang.org,off go mod download")
                .contains("GOPROXY=off go build").doesNotContain("qits-netrc");
    }

    /**
     * <b>The Go certificates service's real Dockerfile and go.mod</b> (qits-3708): every platform
     * module it pins points at the volume, in the download and in the build, and nothing a build
     * runs names a platform host.
     */
    @Test
    void theGoCertificatesServiceResolvesThePlatformsModulesFromTheVolume() throws IOException {
        List<GoSeed.Module> modules = GoSeed.modules(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/test/resources/estate/qits-certificates-goservice/files/"
                        + "go.mod.fixture")));
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(
                        fixture("qits-certificates-goservice.Dockerfile")),
                "qits-certificates-goservice/docker/Dockerfile", modules);

        assertThat(modules).extracting(GoSeed.Module::repository).containsExactlyInAnyOrder(
                "qits-events-golden-masters", "qits-eventstream-golib", "qits-idp-golden-masters",
                "qits-integrations-golib");
        assertThat(buildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits."));
        assertThat(count(seed, "--mount=type=bind,from=qits-m2,target=/qits-m2")).isEqualTo(2);
        for (GoSeed.Module module : modules) {
            assertThat(count(seed, "-replace=" + module.path() + "=" + module.seen("/qits-m2")))
                    .as(module.path()).isEqualTo(2);
        }
        assertThat(seed).contains("GOPROXY=https://proxy.golang.org,off go mod download")
                .contains("GOPROXY=off go build").doesNotContain("qits-netrc");
    }

    /**
     * <b>qits-gateway's Dockerfile (qits-3284): a Go build that pins no platform module.</b> Its
     * download RUN asks proxy.golang.org alone, with no edit and no volume, and nothing a build
     * executes names a platform host.
     */
    @Test
    void theGatewayResolvesEveryModuleUpstream() {
        String dockerfile = fixture("qits-gateway-service.Dockerfile");
        List<GoSeed.Module> modules = GoSeed.modules("module qits.wohlben.eu/qits-gateway-service\n");
        String seed = SeedDockerfile.localGo(SeedDockerfile.rewrite(dockerfile),
                "qits-gateway-service/docker/Dockerfile", modules);

        assertThat(modules).isEmpty();
        assertThat(buildLines(seed)).noneMatch(line -> line.contains("registry.qits.")
                || line.contains("mirror.qits."));
        assertThat(seed).contains("GOPROXY=https://proxy.golang.org,off go mod download")
                .doesNotContain("go mod edit").doesNotContain("qits-netrc")
                .contains("GOPROXY=off go build");
        assertThat(seed).contains("FROM docker.io/library/golang:")
                .contains("FROM registry.access.redhat.com/ubi9/ubi-minimal:");
    }

    /** A Go Dockerfile that downloads nothing is a shape the rewrite does not know. */
    @Test
    void aGoDockerfileWithoutADownloadIsRefused() {
        assertThatThrownBy(() -> SeedDockerfile.localGo("""
                FROM golang:1 AS build
                RUN go build -o /out/x .
                """, "x/docker/Dockerfile", GO_MODULES))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("go mod download");
    }

    /** Every line a build would execute or fetch from, comments left out. */
    private static List<String> buildLines(String dockerfile) {
        return dockerfile.lines().filter(line -> !line.strip().startsWith("#")).toList();
    }

    private static long count(String text, String needle) {
        return text.lines().filter(line -> line.contains(needle)).count();
    }

    /**
     * <b>The {@code export} form</b>, in qits-network-access-service's Maven RUN. Both derived urls
     * are replaced where they stand, the build RUN gets the bind mount as its first flag, and the
     * wrapper's own RUN is left alone. (This was qits-ci-service's fixture until qits-ci left the
     * seed, qits-4058.)
     */
    @Test
    void theExportFormResolvesFromTheLocalRepositoryAndCentral() {
        String rewritten = SeedDockerfile.localMaven(
                SeedDockerfile.rewrite(fixture("qits-network-access-service.Dockerfile")),
                "qits-network-access-service/docker/Dockerfile");

        assertThat(rewritten)
                .contains("RUN --mount=type=bind,from=qits-m2,target=/qits-m2 \\\n"
                        + "    --mount=type=secret,id=qits-client-id \\\n")
                .contains("export QITS_MAVEN_REPOSITORY_URL=\"file:///qits-m2\"; \\")
                .contains("export QITS_MAVEN_CENTRAL_URL=\"https://repo.maven.apache.org/maven2\"; \\")
                .contains("-Dqits.maven.repository.url=\"$QITS_MAVEN_REPOSITORY_URL\"")
                // The wrapper's own RUN resolves nothing of the platform and is left alone.
                .contains("RUN MAVEN_OPTS=\"-Xmx384m\" ./mvnw --version\n");
        assertThat(count(rewritten, SeedDockerfile.SEED_M2_MOUNT)).isEqualTo(1);
    }

    /**
     * <b>qits-containers-service: the inline {@code VAR=value ./mvnw} form</b>, with the registry
     * also spelled out literally on {@code -Dqits.maven.repository.url} — the shape qits-edge has
     * too. Both spellings come back local.
     */
    @Test
    void theContainersServiceInlineFormIsRewrittenToo() {
        String rewritten = SeedDockerfile.localMaven(
                SeedDockerfile.rewrite(fixture("qits-containers-service.Dockerfile")),
                "qits-containers-service/docker/Dockerfile");

        assertThat(rewritten)
                .contains("RUN --mount=type=bind,from=qits-m2,target=/qits-m2 \\\n"
                        + "    --mount=type=secret,id=qits-client-id \\\n")
                .contains("    QITS_MAVEN_REPOSITORY_URL=\"file:///qits-m2\" \\\n")
                .contains("    QITS_MAVEN_CENTRAL_URL=\"https://repo.maven.apache.org/maven2\" \\\n")
                .contains("-Dqits.maven.repository.url=\"file:///qits-m2\" \\\n");
        assertThat(count(rewritten, SeedDockerfile.SEED_M2_MOUNT)).isEqualTo(1);
        assertThat(buildLines(rewritten))
                .noneMatch(line -> line.contains("registry.qits.") || line.contains("mirror.qits."));
    }

    /** Unified registry Maven Central URLs are also rewritten back to upstream during seed. */
    @Test
    void localMavenRewritesUnifiedCentralUrlToo() {
        String dockerfile = """
                RUN QITS_MAVEN_REPOSITORY_URL="https://registry.qits.${QITS_DOMAIN}/artifacts/maven/maven" \\
                    QITS_MAVEN_CENTRAL_URL="https://registry.qits.${QITS_DOMAIN}/artifacts/maven/central" \\
                    ./mvnw package
                """;

        String rewritten = SeedDockerfile.localMaven(SeedDockerfile.rewrite(dockerfile), "x/docker/Dockerfile");

        assertThat(rewritten)
                .contains("QITS_MAVEN_REPOSITORY_URL=\"file:///qits-m2\"")
                .contains("QITS_MAVEN_CENTRAL_URL=\"https://repo.maven.apache.org/maven2\"");
        assertThat(buildLines(rewritten))
                .noneMatch(line -> line.contains("registry.qits.") || line.contains("mirror.qits."));
    }

    /**
     * <b>qits-network-access-service: a Maven build AND a Go stage</b> (qits-2830). The Maven RUN is
     * rewritten as every service's is; the Go stage's download, which fetched through both platform
     * hosts with a netrc, becomes one download per module directory from proxy.golang.org. It pins
     * no platform Go module, so no build RUN needs the volume.
     */
    @Test
    void theNetworkAccessServicesGoStageDownloadsFromUpstream() {
        String rewritten = SeedDockerfile.localMaven(
                SeedDockerfile.rewrite(fixture("qits-network-access-service.Dockerfile")),
                "qits-network-access-service/docker/Dockerfile");

        assertThat(rewritten)
                .contains("export QITS_MAVEN_REPOSITORY_URL=\"file:///qits-m2\"; \\")
                .contains("RUN set -eu; \\\n    (cd access-client && GOPROXY=https://proxy.golang.org,off"
                        + " go mod download) && (cd tools/sbom && GOPROXY=https://proxy.golang.org,off"
                        + " go mod download)\n")
                .contains("FROM docker.io/library/golang:")
                .contains("GOPROXY=off go build -trimpath")
                .doesNotContain("qits-netrc");
        assertThat(count(rewritten, SeedDockerfile.SEED_M2_MOUNT)).isEqualTo(1);
        assertThat(buildLines(rewritten))
                .noneMatch(line -> line.contains("registry.qits.") || line.contains("mirror.qits."));
    }

    /** Per-directory downloads with platform Go modules are a shape the rewrite cannot place yet. */
    @Test
    void perDirectoryDownloadsWithPlatformModulesAreRefused() {
        assertThatThrownBy(() -> SeedDockerfile.localGo("""
                FROM golang:1 AS build
                RUN (cd a && go mod download)
                """, "x/docker/Dockerfile", GO_MODULES))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("per directory");
    }

    /** Cutting a file into instructions loses nothing: the pieces are the file again. */
    @Test
    void theInstructionsAreTheWholeFile() {
        for (String name : List.of("qits-network-access-service.Dockerfile",
                "qits-containers-service.Dockerfile",
                "qits-system-runner-daemon.Dockerfile")) {
            String dockerfile = fixture(name);
            assertThat(String.join("", SeedDockerfile.instructions(dockerfile)))
                    .as(name).isEqualTo(dockerfile);
        }
    }

    /**
     * <b>A Dockerfile that stopped deriving the registry url is a REFUSAL, not a quiet build.</b>
     * Whatever it does instead, the rewrite cannot know it resolves from the volume, and a build
     * that ran anyway could be resolving from the live platform.
     */
    @Test
    void aServiceDockerfileWithNoRegistryUrlStopsTheBuild() {
        String dockerfile = """
                FROM quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
                RUN ./mvnw -B -ntp -s .qits-maven-settings.xml package -Dnative \\
                      -Dqits.maven.repository.url="$SOMEWHERE_ELSE"
                """;

        assertThatThrownBy(() -> SeedDockerfile.localMaven(dockerfile, "qits-x/docker/Dockerfile"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-x/docker/Dockerfile")
                .hasMessageContaining("https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven");
    }

    /**
     * <b>And so is a platform host the rewrite did not account for</b>, in any build step — here
     * a second RUN that fetches from the npm registry, and an ADD from the mirror.
     */
    @Test
    void aPlatformHostLeftInABuildStepStopsTheBuild() {
        String withNpm = """
                RUN export QITS_MAVEN_REPOSITORY_URL="https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven"; \\
                    ./mvnw package
                RUN curl -fsS https://registry.qits.$QITS_DOMAIN/artifacts/npm/npm/x.tgz
                """;
        assertThatThrownBy(() -> SeedDockerfile.localMaven(withNpm, "qits-x/docker/Dockerfile"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("qits-x/docker/Dockerfile")
                .hasMessageContaining("registry.qits.")
                .hasMessageContaining("artifacts/npm/npm");

        String withAdd = """
                RUN QITS_MAVEN_REPOSITORY_URL="https://registry.qits.${QITS_DOMAIN}/artifacts/maven/maven" ./mvnw package
                ADD https://mirror.qits.${QITS_DOMAIN}/mirror/x.tgz /x.tgz
                """;
        assertThatThrownBy(() -> SeedDockerfile.localMaven(withAdd, "qits-y/docker/Dockerfile"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mirror.qits.");
    }

    /**
     * Only what a build executes or fetches is asked about: a comment, an ARG default and a FROM
     * line (the mirror rewrite's business) may name the hosts.
     */
    @Test
    void commentsArgsAndFromLinesAreNotBuildSteps() {
        String dockerfile = """
                # resolves https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven
                ARG MUSL_URL=https://registry.qits.${QITS_DOMAIN}/artifacts/maven/maven/x.tgz
                FROM mirror.qits.${QITS_DOMAIN}/hub/library/postgres:18.4
                RUN echo ok \\
                    # a comment inside a RUN about mirror.qits.$QITS_DOMAIN
                    && true
                """;

        assertThat(SeedDockerfile.refuseServers(dockerfile, "qits-database-oci/Dockerfile"))
                .isEqualTo(dockerfile);
    }

    private static final String RUNNER = "qits-system-runner-daemon/docker/Dockerfile";

    /** The toolchain stages of the runner's Dockerfile, as the musl builder phase cuts them. */
    private static String toolchainStages() {
        return SeedDockerfile.stages(fixture("qits-system-runner-daemon.Dockerfile"), RUNNER,
                List.of("tarballs", "toolchain"));
    }

    /**
     * <b>The named stages and the global ARGs, and nothing of the others</b> (qits-3883): the
     * runner's compile stage resolves from the platform's registry, which no seed build may name.
     */
    @Test
    void theNamedStagesAreCutOutOfTheFile() {
        String cut = toolchainStages();

        assertThat(buildLines(cut).stream().filter(line -> line.startsWith("FROM ")).toList())
                .containsExactly("FROM scratch AS tarballs", "FROM ${TOOLCHAIN_BASE} AS toolchain");
        assertThat(cut).contains("\nARG TOOLCHAIN_BASE=").contains("\nARG MUSL_URL=")
                .contains("make install").endsWith("USER 1001\n");
        assertThat(buildLines(cut)).noneMatch(line -> line.contains("mvnw"));
        // The order is the caller's: the last stage is what a build exports.
        assertThat(SeedDockerfile.stages("FROM a AS one\nFROM b AS two\n", "f",
                List.of("two", "one"))).isEqualTo("FROM b AS two\nFROM a AS one\n");
    }

    /** A stage that is gone, or that reads one nobody named, is a refusal that names the file. */
    @Test
    void aFileWithoutTheNamedStagesStopsTheBuild() {
        assertThatThrownBy(() -> SeedDockerfile.stages("FROM a AS tarballs\nFROM b\n", RUNNER,
                List.of("tarballs", "toolchain")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RUNNER + " has no `FROM … AS toolchain` stage");
        for (String read : List.of("FROM extra AS toolchain\n",
                "FROM b AS toolchain\nCOPY --from=extra /x /x\n",
                "FROM b AS toolchain\nRUN --mount=type=bind,from=extra,target=/x true\n")) {
            assertThatThrownBy(() -> SeedDockerfile.stages("FROM a AS extra\n" + read, RUNNER,
                    List.of("toolchain")))
                    .as(read).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(RUNNER + "'s stage toolchain reads the stage extra");
        }
    }

    /** A stage a build exports by name has to be there. */
    @Test
    void aMissingExportStageStopsTheBuild() {
        assertThat(SeedDockerfile.requireStage("FROM a as Binary\n", "f", "binary"))
                .isEqualTo("FROM a as Binary\n");
        assertThatThrownBy(() -> SeedDockerfile.requireStage("FROM a AS b\n", "x/Dockerfile", "c"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("x/Dockerfile has no `FROM … AS c` stage");
    }

    /**
     * <b>The musl builder: each {@code ADD $<NAME>_URL} becomes a copy out of the volume</b>, at
     * the Maven path {@code seed-toolchain} deployed the tarball under. The ARG defaults stay and
     * go unread.
     */
    @Test
    void theMuslBuilderCopiesItsTarballsOutOfTheLocalRepository() {
        String committed = toolchainStages();
        List<MuslToolchain.Tarball> tarballs = MuslToolchain.read(committed, RUNNER);

        String rewritten = SeedDockerfile.localToolchain(SeedDockerfile.rewrite(committed),
                RUNNER, tarballs);

        assertThat(rewritten)
                .contains("\nCOPY --from=qits-m2 /eu/wohlben/qits/toolchain/x86_64-linux-musl-native/"
                        + "11.2.1/x86_64-linux-musl-native-11.2.1.tgz /musl.tgz\n")
                .contains("\nCOPY --from=qits-m2 /eu/wohlben/qits/toolchain/zlib/1.3.1/"
                        + "zlib-1.3.1.tar.gz /zlib.tar.gz\n");
        assertThat(buildLines(rewritten)).noneMatch(line -> line.startsWith("ADD "));
        // The base is quay.io's, through the ARG the FROM reads.
        assertThat(rewritten).contains("\nARG TOOLCHAIN_BASE=quay.io/quarkus/");
        assertThat(SeedDockerfile.refusePlatformBases(rewritten, RUNNER)).isEqualTo(rewritten);
    }

    /** A tarball whose ADD is gone, or an ADD of a URL the rewrite does not know, is a refusal. */
    @Test
    void aMuslBuilderTheRewriteCannotMatchStopsTheBuild() {
        String committed = toolchainStages();
        List<MuslToolchain.Tarball> tarballs = MuslToolchain.read(committed, RUNNER);

        String noZlibAdd = committed.replace("ADD $ZLIB_URL /zlib.tar.gz\n", "");
        assertThatThrownBy(() -> SeedDockerfile.localToolchain(noZlibAdd,
                RUNNER, tarballs))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RUNNER)
                .hasMessageContaining("ADD $ZLIB_URL");

        String extraAdd = committed.replace("ADD $ZLIB_URL /zlib.tar.gz\n",
                "ADD $ZLIB_URL /zlib.tar.gz\nADD ${LIBFFI_URL} /libffi.tar.gz\n");
        assertThatThrownBy(() -> SeedDockerfile.localToolchain(extraAdd,
                RUNNER, tarballs))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("LIBFFI_URL");
    }

    // --- platform-built bases (qits-889) -------------------------------------------------------

    private static final String WORKSPACE = """
            ARG QITS_DOMAIN=wohlben.eu
            ARG WORKSPACE_BASE=registry.qits.${QITS_DOMAIN}/qits/workspace-base:2026.1030.75245
            FROM mirror.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
            RUN ./mvnw package
            FROM ${WORKSPACE_BASE}
            COPY --from=build /src/a /usr/local/bin/a
            """;

    /** The committed default of a base argument, and the tag the boot builds that base at. */
    @Test
    void theBaseAFileNamesIsReadFromItsArgument() {
        assertThat(SeedDockerfile.argDefault(WORKSPACE, "WORKSPACE_BASE"))
                .isEqualTo("registry.qits.${QITS_DOMAIN}/qits/workspace-base:2026.1030.75245");
        assertThat(SeedDockerfile.argDefault(WORKSPACE, "NOPE")).isNull();
        assertThat(SeedDockerfile.tagOf("registry.qits.${QITS_DOMAIN}/qits/workspace-base:1.2"))
                .isEqualTo("1.2");
        assertThat(SeedDockerfile.tagOf("localhost:5000/qits/x")).isNull();
        assertThat(SeedDockerfile.tagOf(null)).isNull();
    }

    /**
     * <b>A platform-built base is pointed at this run's build</b>: the argument's default becomes
     * the local reference, the FROM reads it, and no stage starts from a platform registry any more.
     * Before the rewrite the same file is refused, naming the stage.
     */
    @Test
    void aPlatformBuiltBaseIsTakenFromThisRunsBuild() {
        String local = SeedDockerfile.localBase(SeedDockerfile.rewrite(WORKSPACE), "wd",
                "WORKSPACE_BASE", "qits/workspace-base:2026.1030.75245");

        assertThat(local).contains("ARG WORKSPACE_BASE=qits/workspace-base:2026.1030.75245\n")
                .doesNotContain("registry.qits.")
                .contains("FROM quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build");
        assertThat(SeedDockerfile.refusePlatformBases(local, "wd")).isEqualTo(local);
        assertThatThrownBy(() -> SeedDockerfile.refusePlatformBases(
                SeedDockerfile.rewrite(WORKSPACE), "wd"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("wd still starts a stage from registry.qits.")
                .hasMessageContaining("FROM ${WORKSPACE_BASE}");
    }

    /**
     * <b>A base argument with no default gets this run's build as its default</b> (qits-4061:
     * release-tools.Dockerfile's {@code ARG CI_SLOT_IMAGE}); one with a default is rewritten like
     * {@link SeedDockerfile#localBase}, and one that is not declared is refused.
     */
    @Test
    void aBaseArgumentWithNoDefaultIsGivenThisRunsBuild() {
        assertThat(SeedDockerfile.localBaseUnset("ARG CI_SLOT_IMAGE\nFROM ${CI_SLOT_IMAGE}\n", "rt",
                "CI_SLOT_IMAGE", "qits/build-images/ci-slot:latest"))
                .isEqualTo("ARG CI_SLOT_IMAGE=qits/build-images/ci-slot:latest\n"
                        + "FROM ${CI_SLOT_IMAGE}\n");
        assertThat(SeedDockerfile.localBaseUnset("ARG B=registry.qits.x/b:1\nFROM ${B}\n", "rt",
                "B", "qits/b:latest")).isEqualTo("ARG B=qits/b:latest\nFROM ${B}\n");
        assertThatThrownBy(() -> SeedDockerfile.localBaseUnset("FROM x\n", "rt", "B", "qits/b:1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rt declares no `ARG B=<image>`");
    }

    /** A file with no default for the argument changed shape, and the rewrite says so. */
    @Test
    void aBaseArgumentThatIsGoneIsRefused() {
        assertThatThrownBy(() -> SeedDockerfile.localBase("FROM ${X}\n", "editor", "WORKSPACE_IMAGE",
                "qits/workspace:1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("editor declares no `ARG WORKSPACE_IMAGE=<image>`");
    }

    /** A stage FROM a mirror the rewrite does not know is refused the same way. */
    @Test
    void aStageFromAnUnknownMirrorIsRefused() {
        assertThatThrownBy(() -> SeedDockerfile.refusePlatformBases(
                "FROM mirror.qits.${QITS_DOMAIN}/elsewhere/x:1\n", "f"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mirror.qits.");
    }

    /** A name under the reserved domain example is no server; every other one is refused. */
    @Test
    void onlyAnExampleHostMayStayInABuildStep() {
        String example = "RUN test x = https://registry.qits.t.example/artifacts\n";
        assertThat(SeedDockerfile.refuseServers(example, "f")).isEqualTo(example);
        for (String host : java.util.List.of("registry.qits.${QITS_DOMAIN}", "mirror.qits.wohlben.eu",
                "registry.qits.example.com", "registry.qits.t.example registry.qits.wohlben.eu")) {
            assertThatThrownBy(() -> SeedDockerfile.refuseServers("RUN curl " + host + "\n", "f"))
                    .as(host).isInstanceOf(IllegalStateException.class);
        }
    }
}

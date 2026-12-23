package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The platform's Go modules a Go seed image resolves (qits-3155). */
class GoSeedTest {

    /**
     * Every platform module the go.mod requires, direct or indirect, found by its shape and never
     * by this run's domain; third-party modules are none of the seed's business.
     */
    @Test
    void thePlatformModulesAreFoundByTheirShape() {
        var modules = GoSeed.modules("""
                module qits.example.org/qits-githost-goservice

                go 1.27.0

                require qits.example.org/qits-eventstream-golib v0.20261204.201138

                require (
                \tgithub.com/jackc/pgx/v5 v5.13.0
                \tqits.example.org/qits-integrations-golib/contracts v0.20260905.81632 // indirect
                \tqits.example.org/qits-eventstream-golib v0.20261204.201138
                )
                """);

        assertThat(modules).containsExactly(
                new GoSeed.Module("qits.example.org/qits-eventstream-golib", "v0.20261204.201138",
                        "qits-eventstream-golib", ""),
                new GoSeed.Module("qits.example.org/qits-integrations-golib/contracts",
                        "v0.20260905.81632", "qits-integrations-golib", "/contracts"));
        assertThat(modules.get(1).release()).isEqualTo("2026.905.81632");
        assertThat(modules.get(1).tree()).isEqualTo("go/qits-integrations-golib@2026.905.81632");
        assertThat(modules.get(1).seen("/qits-m2"))
                .isEqualTo("/qits-m2/go/qits-integrations-golib@2026.905.81632/contracts");
    }

    /** A module the go.mod replaces with a directory of its own is not downloaded (qits-4819). */
    @Test
    void aLocallyReplacedModuleIsNoPin() {
        assertThat(GoSeed.modules("""
                module qits.example.org/qits-gateway-service/contracts

                require (
                \tqits.example.org/qits-gateway-service v0.0.0
                \tqits.example.org/qits-integrations-golib v0.20260905.81632
                )

                replace qits.example.org/qits-gateway-service => ../
                """)).extracting(GoSeed.Module::repository)
                .containsExactly("qits-integrations-golib");
    }

    /**
     * <b>What a build downloads is more than its go.mod requires</b> (qits-4819): go.sum also names
     * the older versions whose go.mod alone the module graph reads.
     */
    @Test
    void thePinsAreWhatGoModAndGoSumName() {
        var pins = GoSeed.pins("""
                module qits.example.org/qits-dns-service

                require qits.example.org/qits-system-golib v0.20261223.24612
                """, """
                github.com/jackc/pgx/v5 v5.13.0 h1:third=
                qits.example.org/qits-system-golib v0.20261222.232125/go.mod h1:oldmod=
                qits.example.org/qits-system-golib v0.20261223.24612 h1:zip=
                qits.example.org/qits-system-golib v0.20261223.24612/go.mod h1:mod=
                """);

        assertThat(pins).hasSize(2)
                .containsValue(new GoSeed.Sums("h1:zip=", "h1:mod="))
                .containsValue(new GoSeed.Sums(null, "h1:oldmod="));
        assertThat(pins.keySet()).extracting(GoSeed.Module::release)
                .containsExactlyInAnyOrder("2026.1223.24612", "2026.1222.232125");
    }

    /** The owner ruling's mapping, backwards: month and day padded, the time not. */
    @Test
    void aGoVersionNamesItsCalverRelease() {
        assertThat(GoSeed.calver("v0.20261204.81632")).isEqualTo("2026.1204.81632");
        assertThat(GoSeed.calver("v0.20260905.1")).isEqualTo("2026.905.1");
        assertThatThrownBy(() -> GoSeed.calver("v1.2.3"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("v0.YYYYMMDD");
    }
    /**
     * <b>A golden-masters module is packed from its provider</b> (qits-3256): qits-dns and the Go
     * git host pin {@code qits-events-golden-masters} and {@code qits-idp-golden-masters}, which no
     * repository is called. The provider is the model name the coordinate names, as for the maven
     * coordinate; a library module has none.
     */
    @Test
    void aGoldenMastersModulesSourceIsItsProvider() {
        var modules = GoSeed.modules("""
                module qits.wohlben.eu/qits-dns-service

                require (
                	qits.wohlben.eu/qits-events-golden-masters v0.20261205.183202
                	qits.wohlben.eu/qits-eventstream-golib v0.20261207.115706
                )
                """);

        assertThat(modules).extracting(GoSeed::goldenMastersProvider).containsExactly("events", null);
        assertThat(modules.getFirst().tree())
                .isEqualTo("go/qits-events-golden-masters@2026.1205.183202");
    }

    /**
     * <b>The copy script</b>: a library is its release tree; a golden-masters module is what
     * qits-release publishes — {@code go.mod}, the {@code goldenmasters} package that
     * embeds the tree, and the provider's {@code golden-masters/}, which must be there.
     */
    @Test
    void aGoldenMastersModuleIsBuiltTheWayThePackagerPublishesIt() {
        var modules = GoSeed.modules("""
                require qits.wohlben.eu/qits-idp-golden-masters v0.20261205.183906
                require qits.wohlben.eu/qits-integrations-golib v0.20261207.115625
                """);

        String golden = GoSeed.installScript(modules.get(0), "/staged");
        String tree = "/repo/go/qits-idp-golden-masters@2026.1205.183906";
        assertThat(golden).contains("rm -rf " + tree + "\n")
                .contains("test -d /staged/golden-masters || { echo "
                        + "'qits.wohlben.eu/qits-idp-golden-masters v0.20261205.183906: the release"
                        + " of its provider has no golden-masters/' >&2; exit 1; }\n")
                .contains("cp -a /staged/golden-masters " + tree + "/golden-masters\n")
                .contains("cat > " + tree + "/go.mod <<'QITS_GO_EOF'\n"
                        + "module qits.wohlben.eu/qits-idp-golden-masters\n\ngo 1.18\nQITS_GO_EOF\n")
                .contains("cat > " + tree + "/goldenmasters.go <<'QITS_GO_EOF'\n")
                .contains("package goldenmasters\n")
                .contains("//go:embed all:golden-masters\nvar FS embed.FS\nQITS_GO_EOF\n");

        assertThat(GoSeed.installScript(modules.get(1), "/staged")).isEqualTo(
                "rm -rf /repo/go/qits-integrations-golib@2026.1207.115625\n"
                        + "cp -a /staged /repo/go/qits-integrations-golib@2026.1207.115625\n");
    }
    /**
     * <b>The script runs</b>, two golden-masters modules in a row: a quote in one module's lines
     * must not swallow the next module (it did once, through an apostrophe in the refusal).
     */
    @Test
    void theCopyScriptInstallsEveryModule(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var modules = GoSeed.modules("""
                require qits.wohlben.eu/qits-events-golden-masters v0.20261205.183202
                require qits.wohlben.eu/qits-idp-golden-masters v0.20261205.183906
                """);
        StringBuilder script = new StringBuilder("set -eu\n");
        for (var module : modules) {
            java.nio.file.Path staged = dir.resolve("staged-" + module.repository());
            java.nio.file.Files.createDirectories(staged.resolve("golden-masters"));
            java.nio.file.Files.writeString(staged.resolve("golden-masters/a.json"), "{}");
            script.append(GoSeed.installScript(module, staged.toString()));
        }
        Process sh = new ProcessBuilder("sh", "-c",
                script.toString().replace("/repo/", dir.resolve("repo") + "/"))
                .redirectErrorStream(true).start();
        String output = new String(sh.getInputStream().readAllBytes());

        assertThat(sh.waitFor()).as(output).isZero();
        for (var module : modules) {
            java.nio.file.Path tree = dir.resolve("repo").resolve(module.tree());
            assertThat(tree.resolve("go.mod")).content()
                    .isEqualTo("module " + module.path() + "\n\ngo 1.18\n");
            assertThat(tree.resolve("goldenmasters.go")).exists();
            assertThat(tree.resolve("golden-masters/a.json")).exists();
        }
    }

    /** A provider release without {@code golden-masters/} stops the copy, naming the module. */
    @Test
    void aProviderWithoutGoldenMastersStopsTheCopy(@org.junit.jupiter.api.io.TempDir
            java.nio.file.Path dir) throws Exception {
        var module = GoSeed.modules(
                "require qits.wohlben.eu/qits-idp-golden-masters v0.20261205.183906\n").getFirst();
        Process sh = new ProcessBuilder("sh", "-c", "set -eu\n" + GoSeed.installScript(module,
                dir.resolve("empty").toString()).replace("/repo/", dir.resolve("repo") + "/"))
                .redirectErrorStream(true).start();
        String output = new String(sh.getInputStream().readAllBytes());

        assertThat(sh.waitFor()).isEqualTo(1);
        assertThat(output).contains("qits.wohlben.eu/qits-idp-golden-masters v0.20261205.183906: "
                + "the release of its provider has no golden-masters/");
    }
}

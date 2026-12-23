package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.config.TestConfig;
import eu.wohlben.qits.cli.bootstrap.engine.Phase;
import eu.wohlben.qits.cli.bootstrap.engine.PhaseSkipped;
import eu.wohlben.qits.cli.bootstrap.ingress.BootstrapIngressLifecycle;
import eu.wohlben.qits.cli.bootstrap.platform.BootstrapState;
import eu.wohlben.qits.cli.bootstrap.platform.EstateFixture;
import eu.wohlben.qits.cli.bootstrap.platform.GithostDeclaration;
import eu.wohlben.qits.cli.bootstrap.platform.PlatformModel;
import eu.wohlben.qits.cli.bootstrap.proc.RunLog;
import eu.wohlben.qits.cli.bootstrap.proc.ScriptedRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * <b>A new run over a platform whose registry the deployer runs already</b> (qits-4839), at the
 * points a run stops at. The plan's own phases are run in the plan's order, over a docker that lists
 * the services that stand there then. The seed registry's 443 and the records in the zone are gone,
 * so {@link CannedHttp} answers neither and a phase that asks for one fails the test.
 */
class RerunTest {

    private static final String ENV = "prod";
    private static final String TARGET = "7c1d2f0e-0000-4000-8000-000000000001";
    private static final String DEPLOYER =
            "qits_" + PlatformModel.wireAlias(PlatformModel.DEPLOYMENTS, ENV);
    private static final String SEED_VERSION = "2026.812.153438";

    /** The phases that start a seed service, take a host port or ask for the registry. */
    private static final List<String> TOUCHING = List.of("bootstrap-ingress-prepare",
            "bootstrap-ingress", "seed-idp", "compose-file", "registry-tls-handoff", "seed-stack",
            "dns-records", "registry-ready");

    @TempDir
    Path temp;

    /** What one rerun did: its docker commands, its http calls and each stack file it deployed. */
    private record Rerun(Boot boot, ScriptedRunner runner, CannedHttp http, List<String> stacks) {
    }

    private Rerun rerun(List<String> services, boolean deployerReleased, boolean joined,
                        List<String> deployments, List<String> phases) throws Exception {
        List<String> stacks = new ArrayList<>();
        boolean[] up = {joined};
        ScriptedRunner runner = new ScriptedRunner(command -> {
            String line = String.join(" ", command);
            if (line.startsWith("docker service ls")) {
                return line.contains("label=qits.platform.deployments.deployment")
                        ? ScriptedRunner.ok(deployerReleased ? new String[] {DEPLOYER}
                                : new String[0])
                        : ScriptedRunner.ok(services.toArray(new String[0]));
            }
            if (line.startsWith("docker stack deploy")) {
                command.stream().filter(argument -> argument.endsWith(".yml")).forEach(file -> {
                    try {
                        stacks.add(Files.readString(Path.of(file)));
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
            }
            if (line.contains("bootstrap-target 2>/dev/null")) {
                return up[0] ? ScriptedRunner.ok() : ScriptedRunner.failed();
            }
            if (line.contains(" join --url ")) {
                up[0] = true;
            }
            if (line.contains("nc -z -w 3 100.96.0.1 53") && !up[0]) {
                return ScriptedRunner.failed("qits-node-tunnel is not active");
            }
            if (line.contains("curlimages/curl")) {
                return ScriptedRunner.ok(up[0] ? "401" : "000");
            }
            if (line.startsWith("docker info")) {
                return ScriptedRunner.ok("host");
            }
            if (line.startsWith("git -C") && line.contains(" tag --list")) {
                return ScriptedRunner.ok(SEED_VERSION);
            }
            return ScriptedRunner.ok();
        });
        CannedHttp http = new CannedHttp();
        Boot boot = new Boot(TestConfig.from(Map.of("QITS_DOMAIN", "qits-dev.eu",
                "QITS_PUBLIC_IP", "203.0.113.7", "QITS_ENV_NAME", ENV,
                "QITS_ACME_MODE", "production",
                "QITS_DNS_HETZNER_TOKEN", "never-sent", "QITS_SRC", temp.resolve("src").toString(),
                "QITS_POLL_INTERVAL", "PT0.001S", "QITS_EDGE_READY_TIMEOUT", "PT0.2S",
                "QITS_HEALTH_TIMEOUT", "PT0.2S", "QITS_DEPLOY_TIMEOUT", "PT0.2S")),
                new RunLog(temp.resolve("run.log")), runner, http);
        boot.deriveEstateFrom(EstateFixture.checkouts());
        boot.nameSources(new eu.wohlben.qits.cli.bootstrap.platform.SourceNames("qits.qits-dev.eu"));
        boot.state.wrapperDir = temp;
        boot.state.composeFile = temp.resolve("docker-compose.qits.yml");
        boot.state.srcDir = temp.resolve("src");
        boot.state.bootstrapClientId = "prod-qits-bootstrap";
        boot.state.bootstrapSecret = "boot";
        boot.state.environmentId = "env-1";
        boot.state.projectId = "p-qits";
        Path githost = boot.state.repoDir(PlatformModel.GITHOST).resolve(GithostDeclaration.PATH);
        Files.createDirectories(githost.getParent());
        Files.writeString(githost, """
                volumes: private:data:/data
                resources: postgresql:db, postgresql:eventstream:qits_githost_goservice_eventstream, idp:client
                """);
        Files.writeString(temp.resolve(BootstrapState.FILE_NAME),
                BootstrapState.LOCALHOST_TARGET_ID_KEY + "=" + TARGET + "\n");
        http.answer("GET " + boot.config.idpDialUrl() + "/q/health/ready", 200, "{}");
        http.answer("FORM " + boot.config.idpDialUrl() + "/token", 200,
                "{\"access_token\":\"bearer\",\"expires_in\":3600}");
        http.answer("GET http://prod-qits-deployments-goservice:8080/deployments/api/deployments"
                + "?environmentId=env-1", 200,
                "{\"deployments\":[" + String.join(",", deployments) + "]}");

        List<String> ran = new ArrayList<>();
        for (Phase phase : BootstrapPlan.build(boot)) {
            if (!phases.contains(phase.id())) {
                continue;
            }
            ran.add(phase.id());
            try {
                phase.action().run(new Recorder());
            } catch (PhaseSkipped stoodAside) {
                // A phase that has nothing to do is what a rerun is made of.
            }
        }
        assertThat(ran).containsExactlyInAnyOrderElementsOf(phases);
        return new Rerun(boot, runner, http, stacks);
    }

    private static List<String> deployed(List<String> names) {
        List<String> services = new ArrayList<>(names.stream()
                .map(name -> PlatformModel.wireAlias(name, ENV)).toList());
        services.add(DEPLOYER);
        services.add("qits_" + PlatformModel.wireAlias(PlatformModel.PRIVATE_POSTGRES, ENV));
        return services;
    }

    /** Nothing gone is waited for, nothing deployed is started again, and pushes may go. */
    private static void standsAside(Rerun rerun, List<String> services) {
        assertThat(rerun.http().calls).noneMatch(call -> call.contains("://registry.qits.")
                || call.contains("hetzner"));
        assertThat(rerun.boot().registryCertificateProven()).isTrue();
        assertThat(rerun.runner().lines()).anyMatch(line -> line.contains("curlimages/curl")
                && line.contains("--dns 100.96.0.1"));
        assertThat(rerun.stacks()).allSatisfy(stack -> assertThat(Arrays.asList(stack.split("\n")))
                .doesNotContainAnyElementsOf(services.stream()
                        .filter(service -> !service.startsWith("qits_"))
                        .map(service -> "  " + service + ":").toList()));
        assertThat(rerun.runner().argv).noneMatch(command ->
                command.contains(BootstrapIngressLifecycle.CONTAINER) && command.contains("run"));
    }

    /** A: the registry just deployed, and a host whose tunnel is down, as after a failed reboot. */
    @Test
    void afterTheRegistrysSeedDeployTheTunnelProvesIt() throws Exception {
        List<String> services = deployed(PlatformModel.SEED_DEPLOYED.stream()
                .filter(name -> !List.of("maintenance", "release").contains(name)).toList());

        Rerun rerun = rerun(services, false, false, List.of(), TOUCHING);

        standsAside(rerun, services);
        assertThat(rerun.runner().lines()).anyMatch(line -> line.contains(" join --url ")
                && line.contains("--target " + TARGET));
        // The deployer is still the seed's, so the stack keeps it.
        assertThat(rerun.stacks()).singleElement().asString()
                .contains("\n  " + DEPLOYER.substring("qits_".length()) + ":\n");
    }

    /** B: the stop QITS_ANDROID_SIGNING_KEY=new makes on purpose. */
    @Test
    void afterTheStopForTheSigningKeyNoSeedServiceIsStarted() throws Exception {
        List<String> services = deployed(PlatformModel.SEED_DEPLOYED);

        Rerun rerun = rerun(services, false, true, List.of(), TOUCHING);

        standsAside(rerun, services);
        assertThat(rerun.runner().lines()).noneMatch(line -> line.contains(" join --url "));
    }

    /**
     * C: in the train. Every seed was replaced by a release, and an earlier rerun's attempt to put
     * the seed back failed, so the live release is not the newest row. No seed version goes over it.
     */
    @Test
    void inTheTrainNoSeedVersionGoesOverARelease() throws Exception {
        List<String> services = deployed(PlatformModel.SEED_DEPLOYED);
        services.add("prod-qits-egress-goservice");
        List<String> rows = new ArrayList<>();
        for (String name : PlatformModel.SEED_DEPLOYED) {
            rows.add(row(name, SEED_VERSION, "FAILED"));
            rows.add(row(name, "2099.101.1", "ACTIVE"));
        }
        List<String> phases = new ArrayList<>(TOUCHING);
        PlatformModel.SEED_DEPLOYED.forEach(name -> phases.add("seed-deploy-" + name));

        Rerun rerun = rerun(services, false, true, rows, phases);

        standsAside(rerun, services);
        assertThat(rerun.http().calls).noneMatch(call -> call.endsWith("/events/software-released"));
    }

    /** D: after the train the deployer's own release runs under the seed's service name. */
    @Test
    void afterTheTrainTheReleasedDeployerIsLeftAlone() throws Exception {
        List<String> services = deployed(PlatformModel.SEED_DEPLOYED);

        Rerun rerun = rerun(services, true, true, List.of(), TOUCHING);

        standsAside(rerun, services);
        assertThat(rerun.stacks()).singleElement().asString()
                .doesNotContain("\n  " + DEPLOYER.substring("qits_".length()) + ":\n");
    }

    private static String row(String name, String version, String status) {
        String application = PlatformModel.application(name);
        return "{\"id\":\"" + name + version + "\",\"applicationName\":\"" + application
                + "\",\"version\":\"" + version + "\",\"status\":\"" + status
                + "\",\"containerName\":\"" + PlatformModel.wireAlias(name, ENV)
                + "\",\"detail\":\"\"}";
    }
}

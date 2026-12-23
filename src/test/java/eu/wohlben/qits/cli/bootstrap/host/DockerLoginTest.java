package eu.wohlben.qits.cli.bootstrap.host;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The host's {@code docker login} on its way to the payload's docker (qits-4849). */
class DockerLoginTest {

    @TempDir
    Path temp;

    /** Where docker keeps it, DOCKER_CONFIG before the home, and nothing when there is no login. */
    @Test
    void theHostsFileIsTheOneDockerReads() throws Exception {
        Map<String, String> home = Map.of("HOME", temp.toString());
        assertThat(DockerLogin.file(home)).isEmpty();
        assertThat(DockerLogin.file(Map.of())).isEmpty();

        Path file = Files.createDirectories(temp.resolve(".docker")).resolve("config.json");
        Files.writeString(file, "{}");
        assertThat(DockerLogin.file(home)).contains(file);

        assertThat(DockerLogin.file(Map.of("HOME", temp.toString(), "DOCKER_CONFIG",
                temp.resolve("other").toString()))).isEmpty();
    }

    /** The logins alone: a credential helper of the host is not in the image. */
    @Test
    void thePayloadTakesTheLoginsAndNoHelper() throws Exception {
        Path own = temp.resolve("home/.docker/config.json");
        DockerLogin.adopt(temp.resolve("absent"), own);
        assertThat(own).doesNotExist();

        Path mounted = temp.resolve("mounted.json");
        Files.writeString(mounted, "{\"credsStore\":\"desktop\"}");
        DockerLogin.adopt(mounted, own);
        assertThat(own).doesNotExist();

        Files.writeString(mounted, "{\"auths\":{\"https://index.docker.io/v1/\":{\"auth\":\"eA==\"}},"
                + "\"credsStore\":\"desktop\"}");
        DockerLogin.adopt(mounted, own);
        assertThat(own).hasContent("{\"auths\":{\"https://index.docker.io/v1/\":{\"auth\":\"eA==\"}}}");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(own)))
                .isEqualTo("rw-------");
    }
}

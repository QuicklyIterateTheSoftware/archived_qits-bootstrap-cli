package eu.wohlben.qits.cli.bootstrap.host;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.cli.bootstrap.api.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Optional;

/**
 * <b>The host's {@code docker login}, for the payload's own docker</b> (qits-4849). Docker Hub limits
 * anonymous pulls, and a login raises the limit. But a pull is authorised by the docker CLIENT, and
 * the client of the seed builds is the one inside the payload container, whose home is empty. So the
 * launcher mounts the host's file read-only and the payload takes the logins out of it.
 * <p>
 * Only its {@code auths}: a {@code credsStore} names a helper program the image does not hold, and
 * docker fails every pull over a helper it cannot start. The file is copied rather than mounted in
 * place, because docker keeps state of its own beside it.
 */
public final class DockerLogin {

    /** Where the payload finds the host's file. */
    static final String MOUNTED = "/run/qits/docker-config.json";

    private DockerLogin() {
    }

    /** The host's file: where docker itself looks for it, when it is there. */
    static Optional<Path> file(Map<String, String> environment) {
        String directory = environment.get("DOCKER_CONFIG");
        String home = environment.get("HOME");
        Path file;
        if (directory != null && !directory.isBlank()) {
            file = Path.of(directory, "config.json");
        } else if (home != null && !home.isBlank()) {
            file = Path.of(home, ".docker", "config.json");
        } else {
            return Optional.empty();
        }
        return Files.isRegularFile(file) ? Optional.of(file.toAbsolutePath()) : Optional.empty();
    }

    /** In the payload: the mounted logins become this container's own, when there are any. */
    public static void adopt(String home) throws IOException {
        if (home != null && !home.isBlank()) {
            adopt(Path.of(MOUNTED), Path.of(home, ".docker", "config.json"));
        }
    }

    static void adopt(Path mounted, Path own) throws IOException {
        if (!Files.isReadable(mounted) || Files.exists(own)) {
            return;
        }
        JsonNode auths = Json.parse(Files.readString(mounted)).path("auths");
        if (auths.isEmpty()) {
            return;
        }
        Files.createDirectories(own.getParent());
        Files.createFile(own, PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rw-------")));
        Files.writeString(own, "{\"auths\":" + auths + "}");
    }
}

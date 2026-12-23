package eu.wohlben.qits.cli.bootstrap.platform;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * <b>One platform Go module version as qits-release publishes it</b> (qits-4819): the files of
 * {@code internal/publish} in qits-release-service, {@code stageGo} for a library and
 * {@code stageContract} for golden masters. A consumer's {@code go.sum} holds the sum of the files,
 * not of the zip's own bytes, so a zip packed here from the release's source passes for the one the
 * release published, and {@link #sums} says whether it does.
 *
 * @param goMod the {@code .mod} the store serves
 * @param files every file of the module, by its path in it
 */
public record GoModuleZip(GoSeed.Module module, byte[] goMod, TreeMap<String, byte[]> files) {

    /**
     * The module out of a {@code git archive --format=zip} of its directory.
     *
     * @throws IllegalStateException when the archive does not hold the module
     */
    public static GoModuleZip pack(GoSeed.Module module, Path archive) throws IOException {
        boolean goldenMasters = GoSeed.goldenMastersProvider(module) != null;
        String root = goldenMasters || module.dir().isEmpty() ? ""
                : module.dir().substring(1) + "/";
        TreeMap<String, byte[]> files = new TreeMap<>();
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (!entry.isDirectory() && entry.getName().startsWith(root)) {
                    files.put(entry.getName().substring(root.length()),
                            zip.getInputStream(entry).readAllBytes());
                }
            }
        }
        if (goldenMasters) {
            files.put("go.mod", GoSeed.goldenMastersGoMod(module.path())
                    .getBytes(StandardCharsets.UTF_8));
            files.put("goldenmasters.go", GoSeed.goldenMastersSource(module)
                    .getBytes(StandardCharsets.UTF_8));
        } else {
            // A directory with its own go.mod is another module, and a vendored package is no part
            // of this one.
            Set<String> nested = new TreeSet<>();
            files.keySet().stream().filter(name -> name.endsWith("/go.mod")).forEach(name ->
                    nested.add(name.substring(0, name.length() - "go.mod".length())));
            files.keySet().removeIf(name -> nested.stream().anyMatch(name::startsWith)
                    || name.matches("(?:.*/)?vendor/.*/.*"));
        }
        byte[] goMod = files.get("go.mod");
        if (goMod == null) {
            throw new IllegalStateException("its release has no " + root + "go.mod");
        }
        return new GoModuleZip(module, goMod, files);
    }

    /** What {@code go.sum} holds for this version. */
    public GoSeed.Sums sums() {
        Map<String, byte[]> named = new TreeMap<>();
        files.forEach((name, bytes) -> named.put(prefix() + name, bytes));
        return new GoSeed.Sums(sum(named), sum(Map.of("go.mod", goMod)));
    }

    /** The zip. The same files are the same bytes, so a rerun sends what the store already holds. */
    public byte[] zip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                ZipEntry entry = new ZipEntry(prefix() + file.getKey());
                entry.setTimeLocal(LocalDateTime.of(1980, 1, 1, 0, 0));
                zip.putNextEntry(entry);
                zip.write(file.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** Where the store serves the version, less the {@code mod} or {@code zip} at the end. */
    public String storePath() {
        return module.path() + "/@v/" + module.version() + ".";
    }

    private String prefix() {
        return module.path() + "@" + module.version() + "/";
    }

    /** Go's {@code h1:} sum ({@code golang.org/x/mod/sumdb/dirhash.Hash1}). */
    private static String sum(Map<String, byte[]> files) {
        StringBuilder lines = new StringBuilder();
        new TreeMap<>(files).forEach((name, bytes) -> lines
                .append(HexFormat.of().formatHex(sha256(bytes)))
                .append("  ").append(name).append('\n'));
        return "h1:" + Base64.getEncoder().encodeToString(
                sha256(lines.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

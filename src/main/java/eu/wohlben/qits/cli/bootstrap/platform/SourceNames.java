package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.platform.DeploymentSettings.Setting;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * <b>What the sources call the platform they were written on</b> (qits-4823). Their files spell its
 * domain, and a platform on another domain builds the same files, so each service that looks for
 * such a name has to be told it. The values are read from the sources, never written here.
 * <p>
 * <b>This is the one list of who is told what</b>: {@link #settings} becomes rows of the deployer's
 * settings store, and {@link #stackLines} the same rows for a service of the seed stack. A further
 * name of this kind is one more component and its rows.
 *
 * @param goModulePrefix what the platform's own Go modules start with, {@code qits.<domain>}
 */
public record SourceNames(String goModulePrefix) {

    /**
     * The prefix in qits-artifacts, qits-release and qits-system, which have to agree on it, and in
     * qits-workspaces and qits-projects, which hand it to their containers (qits-4830).
     */
    public static final String GO_MODULE_PREFIX_KEY = "QITS_GO_MODULE_PREFIX";

    /** qits-maintenance's list of the prefixes that are the platform's own. */
    public static final String MAINTENANCE_GO_PREFIXES_KEY = "QITS_MAINTENANCE_INTERNAL_GO_PREFIXES";

    /** The rule of those services: any other value stops their start. */
    private static final Pattern GO_MODULE_PREFIX =
            Pattern.compile("qits(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?){2,}");

    public SourceNames {
        if (!GO_MODULE_PREFIX.matcher(goModulePrefix).matches()) {
            throw new IllegalStateException("the platform's Go modules start with '" + goModulePrefix
                    + "', and its services take only qits.<domain>, in lowercase");
        }
    }

    /**
     * @param goModulePrefixes each prefix the platform's own modules carry, with the {@code go.mod}
     *                         files that name it
     * @throws IllegalStateException unless there is exactly one: a store holds modules of one
     */
    public static SourceNames of(Map<String, Set<String>> goModulePrefixes) {
        if (goModulePrefixes.isEmpty()) {
            throw new IllegalStateException("no go.mod on the main of the platform's repositories "
                    + "names a module qits.<domain>/<repository>, so the prefix of the platform's "
                    + "Go modules is unknown");
        }
        if (goModulePrefixes.size() > 1) {
            // The fewest files first: those are most likely the wrong ones.
            throw new IllegalStateException("the go.mod files, each with its go.sum, disagree on "
                    + "the prefix of the platform's Go modules, and its store takes one: "
                    + goModulePrefixes.entrySet().stream()
                            .sorted(Comparator.comparingInt(entry -> entry.getValue().size()))
                            .map(entry -> entry.getKey() + " in "
                                    + String.join(", ", entry.getValue()))
                            .collect(Collectors.joining("; ")));
        }
        return new SourceNames(goModulePrefixes.keySet().iterator().next());
    }

    /**
     * The settings of a platform on {@code domain}. <b>None where the sources name that domain</b>:
     * there every service derives the same value itself, and only what applies is stated.
     */
    public List<Setting> settings(String domain) {
        if (goModulePrefix.equals("qits." + domain)) {
            return List.of();
        }
        return List.of(
                goModulePrefix(PlatformModel.ARTIFACTS, GO_MODULE_PREFIX_KEY),
                goModulePrefix(PlatformModel.RELEASE, GO_MODULE_PREFIX_KEY),
                goModulePrefix("system", GO_MODULE_PREFIX_KEY),
                goModulePrefix(PlatformModel.WORKSPACES, GO_MODULE_PREFIX_KEY),
                goModulePrefix(PlatformModel.PROJECTS, GO_MODULE_PREFIX_KEY),
                goModulePrefix(PlatformModel.MAINTENANCE, MAINTENANCE_GO_PREFIXES_KEY));
    }

    private Setting goModulePrefix(String name, String key) {
        return new Setting(PlatformModel.application(name), key, goModulePrefix, false);
    }

    /** The settings of one service, as lines of its {@code environment:} in the seed stack. */
    public String stackLines(String name, String domain) {
        return settings(domain).stream()
                .filter(setting -> setting.application().equals(PlatformModel.application(name)))
                .map(setting -> "\n      # The sources name another domain than this platform's.\n"
                        + "      " + setting.key() + ": " + setting.value())
                .collect(Collectors.joining());
    }
}

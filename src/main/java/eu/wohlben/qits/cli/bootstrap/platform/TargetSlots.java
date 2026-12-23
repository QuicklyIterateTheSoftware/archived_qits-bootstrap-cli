package eu.wohlben.qits.cli.bootstrap.platform;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * <b>How many slots this host's own target may run at once, computed from the memory of the
 * host it shares with the platform.</b> The total ({@link #targetSlotsFor}) is the agent share
 * ({@link #agentSlotsFor}), what is left for workspaces, desks and agents, never under the target's
 * reservations. It is the {@code QITS_SYSTEM_RUNNER_SLOTS} the {@code target-runner} phase starts the
 * qits-system-runner with. The class was {@code CiConcurrency} until the target replaced the
 * workspaces runner (qits-1535), whose own formula ({@code WorkspaceSlots}) moved in here as the
 * agent share. It also held a CI share, the target's {@code min_ci}, until the ci slot type was
 * removed with the retired qits-ci (qits-4010).
 * <p>
 * <b>It is computed rather than written down because a literal killed a machine.</b> On 2026-08-22
 * two concurrent GraalVM-native builds on a 16 GB host with no swap livelocked it and it needed a
 * hard reset, and a re-bootstrap wrote a literal back over the {@code 1} an operator had set by
 * hand. A number that has to be right on this host cannot live in a template.
 * <p>
 * The formula keeps memory for the platform itself and then shares out what is left per slot:
 * <pre>
 *     agentSlots = max(1, floor((totalMemoryGiB - 10) / 4))
 * </pre>
 * — 1 on a 16 GB host (wohlben.eu), 5 on 32 GB. The target's total is that, never under the
 * target's reservations, so the smallest host still holds one workspace and one desk.
 */
public final class TargetSlots {

    private static final long GIB = 1024L * 1024L * 1024L;

    /** Kept for the platform's own containers. */
    private static final long RESERVED = 10 * GIB;

    /** What one agent slot — a workspace, a desk or an agent — is given. */
    private static final long PER_AGENT = 4 * GIB;

    private static final long MIB = 1024L * 1024L;

    /**
     * Kept free of release work, in MiB: the platform's own containers, which held about 5 GiB on
     * its 16 GB host on 2026-12-23.
     */
    private static final long PLATFORM_MIB = 5 * 1024;

    /**
     * The least release memory the train gets through on, in MB: its largest command, the daemon
     * archetype's {@code publish daemon} at 10000 (qits-release's {@code internal/archetypes}), and
     * the memory an idle release container keeps beside it. A command that is larger than the
     * target's whole release memory waits for ever.
     */
    public static final int MIN_RELEASE_MEMORY_MB = 10240;

    private TargetSlots() {
    }

    /**
     * The agent share: what is left for workspaces, desks and agents once the platform has its
     * reserve. The formula, and nothing else — no host is read here, which is what makes it testable.
     *
     * @param totalBytes the host's total physical memory, or 0 when it could not be read
     */
    public static int agentSlotsFor(long totalBytes) {
        long forAgents = totalBytes - RESERVED;
        if (forAgents < PER_AGENT) {
            return 1;
        }
        return (int) (forAgents / PER_AGENT);
    }

    /**
     * The target's total: the agent share, never less than the reservations the target is declared
     * with — a total under the sum of its reservations is one qits-system ignores the reservations
     * of and fails the {@code slots} health check over.
     *
     * @param reservations the target's workspace and desk reservations, summed
     */
    public static int targetSlotsFor(long totalBytes, int reservations) {
        return Math.max(Math.max(1, reservations), agentSlotsFor(totalBytes));
    }

    /**
     * The memory this host's target offers to releases, in MB: half of the host's, for the platform,
     * the desks and the workspaces share the rest, and never less than the train needs. That is
     * {@value #MIN_RELEASE_MEMORY_MB} up to 20 GiB, and what an unreadable host offers too.
     * {@link #releaseRefusal} has refused every host that is known to be too small.
     *
     * @param totalBytes the host's total physical memory, or 0 when it could not be read
     */
    public static int releaseMemoryFor(long totalBytes) {
        return (int) Math.max(MIN_RELEASE_MEMORY_MB, totalBytes / MIB / 2);
    }

    /** Why this host cannot hold the platform and the train's largest release step, or null. */
    public static String releaseRefusal(long totalBytes) {
        long needed = (PLATFORM_MIB + MIN_RELEASE_MEMORY_MB) * MIB;
        if (totalBytes <= 0 || totalBytes >= needed) {
            return null;
        }
        return "this machine is too small for a bootstrap: " + describe(totalBytes) + ", and it "
                + "needs " + needed / GIB + " GiB. Its first releases run on this machine, and "
                + "one step of them asks for up to " + MIN_RELEASE_MEMORY_MB + " MB beside the "
                + "platform's own " + PLATFORM_MIB + " MB, so that release would wait for ever. "
                + "Use a machine with 16 GB or more";
    }

    /**
     * <b>The HOST's total memory, even when this runs in the payload container.</b>
     * {@code /proc/meminfo} is not namespaced, so a container reads the machine's own figure —
     * which is the one that matters, because the target's slots run on this host.
     * A container memory limit would show in cgroup files and deliberately is not consulted.
     * <p>
     * {@code MemTotal} is in kB. The management bean is the fallback for a host with no procfs;
     * both failing answers 0, and {@link #agentSlotsFor} reads that as the smallest host.
     */
    public static long hostMemoryBytes() {
        try {
            List<String> lines = Files.readAllLines(Path.of("/proc/meminfo"));
            for (String line : lines) {
                if (line.startsWith("MemTotal:")) {
                    String[] parts = line.trim().split("\\s+");
                    return Long.parseLong(parts[1]) * 1024L;
                }
            }
        } catch (Exception ignored) {
            // No procfs, or a shape it has never had. The bean below is the answer.
        }
        try {
            return ((com.sun.management.OperatingSystemMXBean)
                    ManagementFactory.getOperatingSystemMXBean()).getTotalMemorySize();
        } catch (Exception | LinkageError ignored) {
            return 0;
        }
    }

    /** "15.2 GiB" — what the boot prints beside the number it computed. */
    public static String describe(long totalBytes) {
        if (totalBytes <= 0) {
            return "host memory unreadable";
        }
        return "host " + String.format(Locale.ROOT, "%.1f", (double) totalBytes / GIB) + " GiB";
    }
}

package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.api.HetznerZone;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * <b>The private names a cold boot writes into the public zone itself</b> (qits-3261).
 * <p>
 * <b>Why.</b> qits-dns is a resolver, so the deployer never hands it {@code --dns}: it looks up
 * every name through the host's public resolvers, its own idp ({@code idp.qits.<domain>}) and
 * qits-events ({@code events.qits.<domain>}) included. It reads the event log only with an idp
 * bearer, from qits-events, and it writes the zone only after it has read the log to the head
 * once. The services seed-deployed before it have no {@code --dns} either. So on a fresh zone,
 * nothing could resolve those names, and nothing would ever write them.
 * <p>
 * <b>The rule.</b> Every {@code exposure: private} application in
 * {@link PlatformModel#SEED_DEPLOYED} before qits-dns, and the three deployed after it that those
 * services call ({@link #ASKED_EARLY}, qits-4838). They have no {@code --dns} until the train
 * deploys them again, and qits-dns writes nothing before the train deploys qits-egress, which its
 * calls to Hetzner go through. Every service created after qits-dns resolves through it.
 * <p>
 * <b>The shape is qits-dns's own</b> ({@code zone.MakePlan} and {@code pass.write} in
 * qits-dns-service): {@code <host>.qits} A with the service's VIP on {@code qits-private},
 * {@code qits-exposure=private}, TTL 60. qits-dns's full pass then finds the record it wants and
 * changes nothing. Its seed pass never switches a type, so it leaves the A alone too.
 * <p>
 * <b>An existing record</b> is treated the way qits-dns treats it: an owned A with another value,
 * label or TTL is corrected in place; an owned CNAME at the name (an old public name) is deleted
 * and the A created back to back; an unlabelled record is someone else's, and Hetzner refuses the
 * create with 409, which is reported and left alone.
 */
public final class SeedRecords {

    /** The application that answers private names once it is up. */
    public static final String RESOLVER = "dns";

    /**
     * The registry's host, never written here (qits-3560): {@code dns-records} writes
     * {@code registry.qits} as a CNAME to the node for the seed registry on this host's 443, and
     * qits-dns takes the name over once the deployed registry runs. Excluded by its host, so no
     * reorder of {@link PlatformModel#SEED_DEPLOYED} can make a seed deploy write over it.
     */
    public static final String REGISTRY_HOST = "registry";

    /**
     * What qits-projects and qits-workspaces call by name of the services deployed after qits-dns.
     */
    static final List<String> ASKED_EARLY =
            List.of(PlatformModel.GITHOST, "system", PlatformModel.RELEASE);

    private SeedRecords() {
    }

    /**
     * The model names whose record a seed deploy writes: every {@link PlatformModel#privateExposure
     * private} entry of {@link PlatformModel#SEED_DEPLOYED} before {@link #RESOLVER}, and
     * {@link #ASKED_EARLY}.
     */
    public static List<String> names() {
        return names(PlatformModel.SEED_DEPLOYED);
    }

    /** {@link #names()} for a given seed order, less the registry ({@link #REGISTRY_HOST}). */
    static List<String> names(List<String> seed) {
        int resolver = seed.indexOf(RESOLVER);
        return seed.stream()
                .filter(name -> resolver < 0 || seed.indexOf(name) < resolver
                        || ASKED_EARLY.contains(name))
                .filter(PlatformModel::privateExposure)
                .filter(name -> !registry(name)).toList();
    }

    /** Whether {@code name} serves the registry's host, declared or by its label. */
    static boolean registry(String name) {
        return REGISTRY_HOST.equals(hostLabel(name))
                || name.equals(PlatformModel.nameOfLabel(REGISTRY_HOST));
    }

    /** Whether a seed deploy of {@code name} writes its record. */
    public static boolean wanted(String name) {
        return names().contains(name);
    }

    /** The host label the deployer serves {@code name} at: the declared host, else the derived one. */
    public static String hostLabel(String name) {
        return PlatformModel.DECLARED_HOSTS.getOrDefault(name, PlatformModel.browserLabel(name));
    }

    /** The record's name relative to the zone, as qits-dns writes it: {@code <host>.qits}. */
    public static String relativeName(String name) {
        return hostLabel(name) + "." + PlatformModel.PROJECT;
    }

    /** One owned RRSet at the name, with its ownership label's value. */
    public record Owned(HetznerZone.RrSet rrset, String exposure) {
    }

    /** One write, in order. */
    public enum Action { CREATE, SET_RECORDS, SET_EXPOSURE, CHANGE_TTL, DELETE }

    /** One step: the action, the type it acts on, and the values a create or set writes. */
    public record Step(Action action, String type, List<String> values) {
    }

    /**
     * <b>What makes {@code relative} hold {@code A <vip>} in qits-dns's shape</b>, from the owned
     * RRSets the zone lists: nothing when it does already.
     */
    public static List<Step> plan(List<Owned> owned, String relative, String vip) {
        List<Step> steps = new ArrayList<>();
        Owned address = null;
        List<Owned> cnames = new ArrayList<>();
        for (Owned candidate : owned) {
            HetznerZone.RrSet rrset = candidate.rrset();
            if (!rrset.name().equalsIgnoreCase(relative)) {
                continue;
            }
            if ("A".equalsIgnoreCase(rrset.type())) {
                address = candidate;
            } else if ("CNAME".equalsIgnoreCase(rrset.type())) {
                cnames.add(candidate);
            }
        }
        if (address != null) {
            if (!HetznerZone.PRIVATE.equals(address.exposure())) {
                steps.add(new Step(Action.SET_EXPOSURE, "A", List.of()));
            }
            if (!same(address.rrset().values(), List.of(vip))) {
                steps.add(new Step(Action.SET_RECORDS, "A", List.of(vip)));
            }
            if (address.rrset().ttl() != HetznerZone.TTL) {
                steps.add(new Step(Action.CHANGE_TTL, "A", List.of()));
            }
            return steps;
        }
        // A CNAME cannot stand beside an A: qits-dns switches the type with a delete and a create
        // back to back, and so does this.
        cnames.forEach(cname -> steps.add(new Step(Action.DELETE, "CNAME", List.of())));
        steps.add(new Step(Action.CREATE, "A", List.of(vip)));
        return steps;
    }

    private static boolean same(List<String> a, List<String> b) {
        return normalised(a).equals(normalised(b));
    }

    private static Set<String> normalised(List<String> values) {
        Set<String> out = new TreeSet<>();
        values.forEach(value -> out.add(value.strip().toLowerCase(Locale.ROOT)));
        return out;
    }
}

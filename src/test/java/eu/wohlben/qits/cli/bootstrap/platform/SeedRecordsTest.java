package eu.wohlben.qits.cli.bootstrap.platform;

import eu.wohlben.qits.cli.bootstrap.api.HetznerZone;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The private names a cold boot writes before qits-dns answers (qits-3261): which, under what
 * name, and what makes the zone hold qits-dns's own shape.
 */
class SeedRecordsTest {

    private static final String VIP = "10.231.8.206";

    private static SeedRecords.Owned owned(String name, String type, String value, String exposure,
                                           int ttl) {
        return new SeedRecords.Owned(new HetznerZone.RrSet(name, type, List.of(value), ttl), exposure);
    }

    /**
     * <b>Derived, not listed</b>: every private seed deploy before qits-dns. Today that is the idp
     * and qits-events, which qits-dns needs to read the log, and the three deployed between them —
     * and the three later ones that qits-projects and qits-workspaces call (qits-4838).
     */
    @Test
    void theNamesAreThePrivateSeedDeploysBeforeQitsDns() {
        assertThat(SeedRecords.names()).containsExactly(
                "idp", PlatformModel.CERTIFICATES, PlatformModel.PROJECTS, PlatformModel.WORKSPACES, PlatformModel.EVENTS,
                PlatformModel.GITHOST, "system", PlatformModel.RELEASE);
        int resolver = PlatformModel.SEED_DEPLOYED.indexOf(SeedRecords.RESOLVER);
        assertThat(resolver).isPositive();
        assertThat(SeedRecords.names()).allMatch(name ->
                (PlatformModel.SEED_DEPLOYED.indexOf(name) < resolver
                        || SeedRecords.ASKED_EARLY.contains(name))
                        && PlatformModel.privateExposure(name));
        assertThat(SeedRecords.wanted("dns")).isFalse();
        assertThat(SeedRecords.wanted("mirror")).isFalse();
    }

    /**
     * <b>Never the registry</b> (qits-3560): dns-records owns {@code registry.qits}, so even a seed
     * order that put the registry before qits-dns writes no record for it.
     */
    @Test
    void theRegistryIsNeverWrittenWhateverTheOrder() {
        List<String> registries = PlatformModel.CORE.stream().filter(SeedRecords::registry).toList();
        assertThat(registries).isNotEmpty();
        List<String> reordered = new java.util.ArrayList<>(registries);
        reordered.addAll(PlatformModel.SEED_DEPLOYED);
        assertThat(SeedRecords.names(reordered)).doesNotContainAnyElementsOf(registries)
                .containsExactlyElementsOf(SeedRecords.names());
        assertThat(SeedRecords.names(reordered)).map(SeedRecords::relativeName)
                .doesNotContain("registry.qits");
    }

    /** The name relative to the zone is the host the deployer serves, under the project qits. */
    @Test
    void theNameIsTheServedHostUnderQits() {
        assertThat(SeedRecords.relativeName("idp")).isEqualTo("idp.qits");
        assertThat(SeedRecords.relativeName("events")).isEqualTo("events.qits");
        assertThat(SeedRecords.relativeName(PlatformModel.WORKSPACES)).isEqualTo("workspaces.qits");
    }

    @Test
    void anEmptyZoneGetsTheAddressCreated() {
        assertThat(SeedRecords.plan(List.of(), "idp.qits", VIP)).containsExactly(
                new SeedRecords.Step(SeedRecords.Action.CREATE, "A", List.of(VIP)));
    }

    @Test
    void theRightRecordGetsNothing() {
        assertThat(SeedRecords.plan(List.of(owned("IDP.qits", "A", VIP, "private", 60),
                owned("events.qits", "A", "10.231.8.214", "private", 60)), "idp.qits", VIP))
                .isEmpty();
    }

    @Test
    void anOwnedAddressIsCorrectedInPlace() {
        assertThat(SeedRecords.plan(List.of(owned("idp.qits", "A", "10.231.1.1", "public", 3600)),
                "idp.qits", VIP)).containsExactly(
                new SeedRecords.Step(SeedRecords.Action.SET_EXPOSURE, "A", List.of()),
                new SeedRecords.Step(SeedRecords.Action.SET_RECORDS, "A", List.of(VIP)),
                new SeedRecords.Step(SeedRecords.Action.CHANGE_TTL, "A", List.of()));
    }

    @Test
    void anOwnedCnameIsDeletedBeforeTheCreate() {
        assertThat(SeedRecords.plan(List.of(owned("idp.qits", "CNAME", "node.qits-dev.eu.",
                "public", 60)), "idp.qits", VIP)).containsExactly(
                new SeedRecords.Step(SeedRecords.Action.DELETE, "CNAME", List.of()),
                new SeedRecords.Step(SeedRecords.Action.CREATE, "A", List.of(VIP)));
    }
}

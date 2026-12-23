package eu.wohlben.qits.cli.bootstrap.platform;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The formula, at the sizes that made it: a 16 GB VPS holds one workspace and one desk — the
 * smallest answer is never zero and never under the reservations.
 */
class TargetSlotsTest {

    private static long gib(double amount) {
        return (long) (amount * 1024 * 1024 * 1024);
    }

    /** 16 - 10 leaves 6, one slot of 4 GiB. */
    @Test
    void aSixteenGibHostHasOneAgentSlot() {
        assertThat(TargetSlots.agentSlotsFor(gib(16))).isOne();
    }

    /** What `free` reports on a 16 GB VPS — the firmware and the kernel take the rest. */
    @Test
    void theFigureAsixteenGigabyteVpsActuallyReportsHasOneAgentSlot() {
        assertThat(TargetSlots.agentSlotsFor(gib(15.2))).isOne();
    }

    /** 32 - 10 = 22, five slots of 4 GiB. */
    @Test
    void aThirtyTwoGibHostHasFiveAgentSlots() {
        assertThat(TargetSlots.agentSlotsFor(gib(32))).isEqualTo(5);
    }

    /** Under the reserve, and still ONE: a drained target is no target. */
    @Test
    void aHostSmallerThanTheReserveStillHasOneAgentSlot() {
        assertThat(TargetSlots.agentSlotsFor(gib(8))).isOne();
    }

    /** An unreadable host memory is the smallest host, never zero slots. */
    @Test
    void anUnreadableHostHasOneAgentSlot() {
        assertThat(TargetSlots.agentSlotsFor(0)).isOne();
    }

    /**
     * What the target offers to releases (qits-4827): enough for the train's largest command on the
     * smallest machine, half of a larger one, and what is left holds the platform either way.
     */
    @Test
    void theReleaseMemoryHoldsTheTrainsLargestStepAndLeavesThePlatformItsOwn() {
        assertThat(TargetSlots.releaseMemoryFor(gib(15.2))).isEqualTo(10240);
        assertThat(TargetSlots.releaseMemoryFor(gib(32))).isEqualTo(16384);
        assertThat(TargetSlots.releaseMemoryFor(0)).isEqualTo(10240);
        for (double size : new double[] {15, 16, 20, 24, 64}) {
            assertThat(gib(size) - TargetSlots.releaseMemoryFor(gib(size)) * 1024L * 1024L)
                    .as(size + " GiB").isGreaterThanOrEqualTo(gib(5));
        }
    }

    /** A machine the train cannot get through on is named, with what it has and what it needs. */
    @Test
    void aMachineTooSmallForTheTrainIsRefused() {
        assertThat(TargetSlots.releaseRefusal(gib(15.2))).isNull();
        assertThat(TargetSlots.releaseRefusal(0)).isNull();
        assertThat(TargetSlots.releaseRefusal(gib(7.6)))
                .contains("host 7.6 GiB, and it needs 15 GiB")
                .contains("one step of them asks for up to 10240 MB");
    }

    /** This machine has memory, and whatever it is the answer is a sane slot count. */
    @Test
    void readsThisHostsMemory() {
        assertThat(TargetSlots.hostMemoryBytes()).isGreaterThan(gib(0.5));
        assertThat(TargetSlots.agentSlotsFor(TargetSlots.hostMemoryBytes()))
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    void describesTheHostForTheBootLog() {
        assertThat(TargetSlots.describe(gib(15.2))).isEqualTo("host 15.2 GiB");
        assertThat(TargetSlots.describe(0)).isEqualTo("host memory unreadable");
    }

    /**
     * The total is the agent share, never under the reservations: one workspace and one desk on
     * the smallest host.
     */
    @Test
    void theTargetTotalIsTheAgentShareAndNeverUnderItsReservations() {
        assertThat(TargetSlots.targetSlotsFor(gib(16), 2)).isEqualTo(2);
        assertThat(TargetSlots.targetSlotsFor(0, 2)).isEqualTo(2);
        assertThat(TargetSlots.targetSlotsFor(gib(32), 2)).isEqualTo(5);
        assertThat(TargetSlots.targetSlotsFor(gib(16), 0)).isOne();
    }
}

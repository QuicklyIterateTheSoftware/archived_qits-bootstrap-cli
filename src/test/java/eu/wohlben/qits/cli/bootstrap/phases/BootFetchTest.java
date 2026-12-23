package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.proc.ProcessResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A clone the network lost is tried again; one the remote refused is not (qits-4838). */
class BootFetchTest {

    private static final String URL = "https://git.example.test/org/qits-dns-service.git";

    private final AtomicInteger tries = new AtomicInteger();
    private final AtomicLong clock = new AtomicLong();
    private final Recorder ctx = new Recorder();

    private static ProcessResult failed(String... output) {
        return new ProcessResult(128, List.of(output), List.of(output), false, false);
    }

    /** {@code failures} first, then a clone that works. */
    private void fetch(ProcessResult failure, int failures) throws Exception {
        Boot.fetchRetrying(ctx, "clone of qits-dns-service", URL, "the hint",
                () -> tries.incrementAndGet() <= failures ? failure
                        : new ProcessResult(0, List.of(), List.of(), false, false),
                clock::get, clock::addAndGet);
    }

    @Test
    void aResetConnectionIsTriedAgainAfterAPause() throws Exception {
        fetch(failed("fatal: unable to access '" + URL + "': Recv failure: Connection reset by peer"),
                2);

        assertThat(tries.get()).isEqualTo(3);
        assertThat(clock.get()).isEqualTo(30_000);
        assertThat(ctx.logs).hasSize(2);
        assertThat(ctx.logs.getFirst()).contains("clone of qits-dns-service")
                .contains("try 1 of 4 failed").contains("Connection reset by peer");
    }

    @Test
    void theTriesEnd() {
        assertThatThrownBy(() -> fetch(failed("fatal: early EOF"), 99))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("clone of qits-dns-service from " + URL + " failed 4 times")
                .hasMessageContaining("early EOF");
        assertThat(tries.get()).isEqualTo(4);
    }

    @Test
    void aRefusalIsNotTriedAgainAndNamesTheRepository() {
        for (String words : List.of("remote: Repository not found.",
                "fatal: could not read Username for 'https://git.example.test': terminal prompts "
                        + "disabled",
                "fatal: Authentication failed for '" + URL + "'",
                "git@git.example.test: Permission denied (publickey).",
                "fatal: Remote branch main not found in upstream origin")) {
            tries.set(0);
            assertThatThrownBy(() -> fetch(failed(words), 99))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(URL)
                    .hasMessageContaining("It may be private")
                    .hasMessageContaining(words);
            assertThat(tries.get()).as(words).isEqualTo(1);
        }
    }

    /** A pull that cannot fast-forward is no network error: once, with the caller's hint. */
    @Test
    void aMovedHistoryIsNotTriedAgain() {
        assertThatThrownBy(() -> fetch(failed("fatal: Not possible to fast-forward, aborting."), 99))
                .hasMessageContaining("the hint");
        assertThat(tries.get()).isEqualTo(1);
    }
}

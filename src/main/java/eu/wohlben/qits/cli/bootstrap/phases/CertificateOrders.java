package eu.wohlben.qits.cli.bootstrap.phases;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <b>What qits-certificates says about its orders for the public certificate</b> (qits-4836), read
 * from its log: its status names what it holds and nothing about an order, so the reason of a
 * refused one is said nowhere else.
 * <p>
 * The lines are Go's {@code slog} text, behind docker's {@code <task>@<node> |} prefix:
 * {@code time=… level=ERROR msg="public certificate ACME order failed" … err="acme: …"}. A line that
 * reads otherwise is no event: the wait then says less, and never something wrong.
 */
final class CertificateOrders {

    enum Kind { ORDERING, FAILED, BUSY }

    /** @param text the service's own words: the error of a failure, else the message */
    record Event(Instant at, Kind kind, String text) {

        /**
         * Whether another order would fail the same way, and one against Let's Encrypt's limits
         * would prolong them: a rate limit, or a DNS token Hetzner refuses.
         */
        boolean isFinal() {
            return kind == Kind.FAILED && (text.contains("rateLimited")
                    || text.contains("hetzner dns") && (text.contains("HTTP 401")
                            || text.contains("HTTP 403")));
        }
    }

    private static final String QUOTED = "\"((?:\\\\.|[^\"\\\\])*)\"";
    private static final Pattern LINE = Pattern.compile("time=(\\S+) level=\\S+ msg=" + QUOTED);
    private static final Pattern ERROR = Pattern.compile(" err=(?:" + QUOTED + "|(\\S+))");

    private CertificateOrders() {
    }

    /**
     * The newest event after {@code since}, by the service's own time: after a restart, docker
     * prints the lines of both tasks and not in order.
     */
    static Optional<Event> last(List<String> log, Instant since) {
        Event last = null;
        for (String line : log) {
            Event event = event(line);
            if (event != null && event.at().isAfter(since)
                    && (last == null || !event.at().isBefore(last.at()))) {
                last = event;
            }
        }
        return Optional.ofNullable(last);
    }

    private static Event event(String line) {
        Matcher read = LINE.matcher(line);
        if (!read.find()) {
            return null;
        }
        String message = read.group(2);
        Kind kind = message.equals("ordering public certificate via ACME") ? Kind.ORDERING
                : message.startsWith("public certificate reconcile: another task holds") ? Kind.BUSY
                : line.contains(" level=ERROR ") && (message.startsWith("public certificate reconcile")
                        || message.startsWith("public certificate ACME order failed")
                        || message.startsWith("public certificate reload after")) ? Kind.FAILED
                : null;
        if (kind == null) {
            return null;
        }
        try {
            Matcher error = ERROR.matcher(line);
            String text = kind != Kind.FAILED || !error.find(read.end()) ? message
                    : error.group(1) == null ? error.group(2)
                    : error.group(1).replace("\\n", " ").replace("\\\"", "\"");
            return new Event(OffsetDateTime.parse(read.group(1)).toInstant(), kind, text);
        } catch (DateTimeException e) {
            return null;
        }
    }
}

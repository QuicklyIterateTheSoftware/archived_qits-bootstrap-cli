package eu.wohlben.qits.cli.bootstrap.phases;

import eu.wohlben.qits.cli.bootstrap.engine.PhaseContext;

import java.util.ArrayList;
import java.util.List;

/** A phase context that keeps every log line, and every warning with a {@code !! } prefix. */
class Recorder implements PhaseContext {
    final List<String> logs = new ArrayList<>();

    @Override
    public void log(String line) {
        logs.add(line);
    }

    @Override
    public void status(String status) {
    }

    @Override
    public void note(String note) {
    }

    @Override
    public void warn(String message) {
        logs.add("!! " + message);
    }
}

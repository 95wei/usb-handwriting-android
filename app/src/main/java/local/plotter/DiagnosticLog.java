package local.plotter;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

final class DiagnosticLog {
    private static final int MAX_LINES = 360;
    private final ArrayDeque<String> entries = new ArrayDeque<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);

    synchronized void add(String message) {
        if (entries.size() == MAX_LINES) entries.removeFirst();
        entries.addLast(clock.format(new Date()) + " " + message);
    }

    synchronized String snapshot() {
        return String.join("\n", entries);
    }
}

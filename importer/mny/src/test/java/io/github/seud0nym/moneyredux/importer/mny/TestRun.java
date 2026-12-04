package io.github.seud0nym.moneyredux.importer.mny;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Runs {@link Main} in-process and captures everything it writes: console, stray System.out/err, log files. */
public final class TestRun {

    public record Result(int exit, String console, String stray, String logFiles) {
        public String all() {
            return console + "\n" + stray + "\n" + logFiles;
        }
    }

    private TestRun() {
    }

    public static synchronized Result run(Map<String, String> env, Faults faults, Path logDir, String... args)
            throws Exception {
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        ByteArrayOutputStream stray = new ByteArrayOutputStream();
        PrintStream oldOut = System.out;
        PrintStream oldErr = System.err;
        PrintStream strayStream = new PrintStream(stray, true, StandardCharsets.UTF_8);
        int exit;
        try {
            System.setOut(strayStream);
            System.setErr(strayStream);
            exit = Main.run(args, env, new PrintStream(console, true, StandardCharsets.UTF_8), faults);
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
        return new Result(exit, console.toString(StandardCharsets.UTF_8), stray.toString(StandardCharsets.UTF_8),
                readLogs(logDir));
    }

    static String readLogs(Path logDir) throws Exception {
        if (logDir == null || !Files.isDirectory(logDir)) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        try (Stream<Path> s = Files.list(logDir)) {
            for (Path p : s.sorted().toList()) {
                parts.add(Files.readString(p, StandardCharsets.UTF_8));
            }
        }
        return String.join("\n", parts);
    }
}

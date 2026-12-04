package io.github.seud0nym.moneyredux.importer.mny;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lint rule from docs/privacy-and-logging.md: pipeline code must not write to the console or read exception
 * messages. A line may opt out with the marker {@code lint-allow-console}, which only the logger and main() use.
 */
class LintTest {

    static final List<String> FORBIDDEN = List.of(
            "System.out", "System.err", "printStackTrace", ".getMessage(", ".getLocalizedMessage(", "console.log");

    @Test
    void noDirectConsoleOrExceptionMessages() throws Exception {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (line.contains("lint-allow-console")) {
                        continue;
                    }
                    for (String bad : FORBIDDEN) {
                        if (line.contains(bad)) {
                            violations.add(f + ":" + (i + 1) + " uses " + bad);
                        }
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), String.join("\n", violations));
    }
}

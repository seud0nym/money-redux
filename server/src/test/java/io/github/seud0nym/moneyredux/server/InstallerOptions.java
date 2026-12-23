package io.github.seud0nym.moneyredux.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The jpackage options of the Windows installer, read from the argument file the build passes to
 * jpackage.
 */
final class InstallerOptions {

  static final Path FILE = Path.of("..", "packaging", "windows", "jpackage.args");

  /** A word of an argument file: quoted, or a run without spaces. */
  private static final Pattern WORD = Pattern.compile("\"([^\"]*)\"|(\\S+)");

  private InstallerOptions() {}

  static List<String> words() throws IOException {
    return Files.readAllLines(FILE, StandardCharsets.UTF_8).stream()
        .filter(line -> !line.strip().startsWith("#"))
        .flatMap(line -> WORD.matcher(line).results())
        .map(r -> r.group(1) != null ? r.group(1) : r.group(2))
        .toList();
  }

  /** The values given to {@code option}, in order. */
  static List<String> values(String option) throws IOException {
    List<String> words = words();
    List<String> values = new ArrayList<>();
    for (int i = 0; i + 1 < words.size(); i++) {
      if (words.get(i).equals(option)) {
        values.add(words.get(i + 1));
      }
    }
    return values;
  }

  /**
   * The JVM options of the installed launcher; jpackage splits each {@code --java-options} value.
   */
  static List<String> javaOptions() throws IOException {
    return values("--java-options").stream()
        .flatMap(v -> List.of(v.split("\\s+")).stream())
        .toList();
  }
}

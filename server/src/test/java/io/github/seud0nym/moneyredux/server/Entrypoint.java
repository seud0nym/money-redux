package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The words of the Dockerfile's exec-form ENTRYPOINT, which may continue over several lines. */
final class Entrypoint {

  private static final Pattern WORD = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"");

  private Entrypoint() {}

  static List<String> words(List<String> dockerfile) {
    String joined = String.join("\n", dockerfile).replace("\\\n", " ");
    List<String> entries = joined.lines().filter(l -> l.startsWith("ENTRYPOINT ")).toList();
    assertEquals(1, entries.size(), "one ENTRYPOINT in the Dockerfile");
    List<String> words = new ArrayList<>();
    Matcher m = WORD.matcher(entries.get(0));
    while (m.find()) {
      words.add(m.group(1).replace("\\\"", "\""));
    }
    return words;
  }
}

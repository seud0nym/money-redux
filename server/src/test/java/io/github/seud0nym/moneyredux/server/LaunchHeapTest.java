package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every shipped launch of the server runs with a maximum heap of at least 128 MiB, the smallest
 * that unlocks an encrypted book (D18.2, see {@code DefaultUnlockHeapTest}). Each launch's JVM
 * options are given to a real JVM and the heap it chooses is checked: on a tiny machine it reaches
 * the floor, and on a larger one it is not capped below the JVM's own default.
 */
class LaunchHeapTest {

  private static final long SMALLEST_HEAP = 128L * 1024 * 1024;

  /** A machine or container too small for the default heap to reach the floor by itself. */
  private static final String TINY_MACHINE = "-XX:MaxRAM=96m";

  private static final String LARGER_MACHINE = "-XX:MaxRAM=8g";

  private static final Path ROOT = Path.of("..");

  /** A documented command that runs the server jar; group 1 is its JVM options. */
  private static final Pattern COMMAND =
      Pattern.compile(
          "\\bjava((?:\\s+(?:-(?!jar\\b)\\S+|\"-[^\"]*\"))*)\\s+-jar\\s+\\S*(?:money-redux|server)");

  /** One JVM option of a documented command, quoted or not. */
  private static final Pattern OPTION = Pattern.compile("\"([^\"]*)\"|(\\S+)");

  private static final Pattern MAX_HEAP = Pattern.compile("\\sMaxHeapSize\\s+:?=\\s+(\\d+)");

  @TempDir Path tmp;

  @Test
  void theContainerImageRunsWithAtLeastTheSmallestHeap() throws Exception {
    List<String> lines = Files.readAllLines(ROOT.resolve("Dockerfile"), StandardCharsets.UTF_8);
    List<String> words = Entrypoint.words(lines);
    int java = words.indexOf("java");
    int jar = words.indexOf("-jar");
    assertTrue(java >= 0 && jar > java, "ENTRYPOINT runs the jar");
    // These would add to or override the options checked here.
    assertFalse(lines.stream().anyMatch(l -> l.matches(".*(JAVA_OPTIONS|JAVA_TOOL_OPTIONS).*")));
    assertHeap(words.subList(java + 1, jar), "Dockerfile");
  }

  @Test
  void theWindowsInstallerRunsWithAtLeastTheSmallestHeap() throws Exception {
    assertHeap(InstallerOptions.javaOptions(), "jpackage.args");
  }

  @Test
  void everyDocumentedJarCommandRunsWithAtLeastTheSmallestHeap() throws Exception {
    for (String doc : List.of("README.md", "server/README.md")) {
      int found = 0;
      for (String line : Files.readAllLines(ROOT.resolve(doc), StandardCharsets.UTF_8)) {
        Matcher m = COMMAND.matcher(line);
        while (m.find()) {
          // --version prints and exits: it opens no book.
          if (line.substring(m.end()).split("`", 2)[0].contains("--version")) {
            continue;
          }
          found++;
          assertHeap(options(m.group(1)), doc + ": " + m.group());
        }
      }
      assertTrue(found > 0, "no launch command found in " + doc);
    }
  }

  private static List<String> options(String command) {
    return OPTION
        .matcher(command)
        .results()
        .map(r -> r.group(1) != null ? r.group(1) : r.group(2))
        .toList();
  }

  private void assertHeap(List<String> options, String where)
      throws IOException, InterruptedException {
    long tiny = maxHeap(TINY_MACHINE, options, where);
    assertTrue(tiny >= SMALLEST_HEAP, where + " has a maximum heap of " + tiny + " bytes");
    long larger = maxHeap(LARGER_MACHINE, options, where);
    long unchanged = maxHeap(LARGER_MACHINE, List.of(), where);
    assertTrue(larger >= unchanged, where + " caps the heap at " + larger + " bytes");
  }

  private long maxHeap(String machine, List<String> options, String where)
      throws IOException, InterruptedException {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add(machine);
    options.stream().filter(o -> !o.isEmpty()).forEach(command::add);
    command.add("-XX:+PrintFlagsFinal");
    command.add("-version");
    Path output = Files.createTempFile(tmp, "flags", ".txt");
    ProcessBuilder builder =
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
    // Options from the build machine's environment must not stand in for the shipped ones.
    builder
        .environment()
        .keySet()
        .removeIf(
            k -> List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS").contains(k));
    Process p = builder.start();
    boolean finished = p.waitFor(60, TimeUnit.SECONDS);
    if (!finished) {
      p.destroyForcibly();
    }
    assertTrue(finished, where);
    assertEquals(0, p.exitValue(), where);
    Matcher heap = MAX_HEAP.matcher(Files.readString(output, StandardCharsets.UTF_8));
    assertTrue(heap.find(), where);
    return Long.parseLong(heap.group(1));
  }
}

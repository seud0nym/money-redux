package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** The container image keeps crash files and core dumps out of harm's way (D18.7). */
class CrashFilesTest {

  private static final Path DOCKERFILE = Path.of("..", "Dockerfile");

  @TempDir Path tmp;

  @Test
  void theImageWritesCrashFilesToAnOwnerOnlyFolderInTheDataFolder() throws Exception {
    List<String> lines = Files.readAllLines(DOCKERFILE, StandardCharsets.UTF_8);
    List<String> words = Entrypoint.words(lines);

    assertTrue(words.contains("-XX:ErrorFile=/data/crash/hs_err_pid%p.log"));
    assertTrue(words.contains("-XX:ReplayDataFile=/data/crash/replay_pid%p.log"));
    assertTrue(words.contains("-XX:-CreateCoredumpOnCrash"));
    String text = String.join("\n", lines);
    assertTrue(text.contains("MONEYREDUX_DATA_DIR=/data"));
    assertTrue(text.contains("chown moneyredux:moneyredux /data /data/crash"));
    assertTrue(text.contains("chmod 700 /data /data/crash"));
  }

  @Test
  void noShippedLaunchAsksForAHeapDump() throws Exception {
    for (String file : List.of("Dockerfile", "README.md", "server/README.md")) {
      String text = Files.readString(Path.of("..", file), StandardCharsets.UTF_8);
      assertFalse(text.contains("-XX:+HeapDump"), file);
    }
  }

  /** The entry point's shell, given a command that reports the limit in place of Java. */
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void theImageEntryPointTurnsCoreDumpsOffAndPassesArgumentsOn() throws Exception {
    List<String> words = Entrypoint.words(Files.readAllLines(DOCKERFILE, StandardCharsets.UTF_8));
    int java = words.indexOf("java");
    List<String> command = new ArrayList<>(words.subList(0, java));
    command.addAll(List.of("sh", "-c", "ulimit -c; echo \"$1\"", "sh", "an argument"));
    Path output = tmp.resolve("out.txt");

    Process p =
        new ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();

    assertTrue(p.waitFor(60, TimeUnit.SECONDS));
    assertEquals(0, p.exitValue());
    assertEquals(List.of("0", "an argument"), Files.readAllLines(output, StandardCharsets.UTF_8));
  }
}

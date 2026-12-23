package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The container image and the Windows installer keep crash files and core dumps out of harm's way
 * (D18.7).
 */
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
  void theInstalledLauncherWritesCrashFilesToTheDefaultDataFolderAndNoDump() throws Exception {
    // The launcher expands $LOCALAPPDATA; the folder must be the one the server makes at start.
    String local = tmp.toString();
    Path dataDir = Config.defaultDataDir("Windows 11", Map.of("LOCALAPPDATA", local), tmp);
    List<String> options =
        InstallerOptions.javaOptions().stream()
            .map(o -> o.replace("$LOCALAPPDATA", local))
            .toList();

    for (String option :
        List.of("-XX:ErrorFile=/hs_err_pid%p.log", "-XX:ReplayDataFile=/replay_pid%p.log")) {
      String[] parts = option.split("=/", 2);
      List<Path> files =
          options.stream()
              .filter(o -> o.startsWith(parts[0] + "="))
              .map(o -> Path.of(o.substring(parts[0].length() + 1)))
              .toList();
      assertEquals(List.of(dataDir.resolve("crash").resolve(parts[1])), files, parts[0]);
    }
    assertTrue(options.contains("-XX:-CreateCoredumpOnCrash"));
  }

  @Test
  void theInstallerNeverInstallsIntoTheDataFolder() throws Exception {
    // A per-user install is relative to %LOCALAPPDATA%, where the data folder also lives.
    Path local = tmp;
    Path dataDir =
        Config.defaultDataDir("Windows 11", Map.of("LOCALAPPDATA", local.toString()), tmp);
    assertTrue(InstallerOptions.words().contains("--win-per-user-install"));
    List<String> installDirs = InstallerOptions.values("--install-dir");
    assertEquals(1, installDirs.size());
    Path installDir = local.resolve(installDirs.getFirst());

    assertFalse(installDir.startsWith(dataDir));
    assertFalse(dataDir.startsWith(installDir));
  }

  @Test
  void noShippedLaunchAsksForAHeapDump() throws Exception {
    for (String file :
        List.of("Dockerfile", "README.md", "server/README.md", "packaging/windows/jpackage.args")) {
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

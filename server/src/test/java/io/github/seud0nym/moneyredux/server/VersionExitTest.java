package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VersionExitTest {

  @TempDir Path tmp;

  @Test
  void unreadableBuildMetadataLogsOnlyTheExceptionClassAndExitsOne() throws Exception {
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    Path stdout = tmp.resolve("stdout");
    Path stderr = tmp.resolve("stderr");
    ProcessBuilder pb =
        new ProcessBuilder(java.toString(), Main.class.getName(), "--version")
            .redirectOutput(stdout.toFile())
            .redirectError(stderr.toFile());
    // In the environment, not on the command line, which is short on Windows.
    pb.environment()
        .put(
            "CLASSPATH",
            BrokenBuildMetadata.in(tmp)
                + File.pathSeparator
                + System.getProperty("java.class.path"));
    Process child = pb.start();
    try {
      assertTrue(child.waitFor(60, TimeUnit.SECONDS), "never exited");
    } finally {
      child.destroyForcibly();
    }

    String out = Files.readString(stderr, StandardCharsets.UTF_8);
    assertEquals(1, child.exitValue(), out);
    assertEquals("", Files.readString(stdout, StandardCharsets.UTF_8));
    assertTrue(out.contains("event=version.failed"), out);
    assertTrue(out.contains("IllegalArgumentException"), out);
    assertFalse(out.contains("Malformed"), out);
    assertFalse(out.contains("Exception in thread"), out);
  }
}

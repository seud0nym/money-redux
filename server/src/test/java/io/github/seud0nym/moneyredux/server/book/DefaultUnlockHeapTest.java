package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A default-profile key file is made and unlocked in a JVM whose heap is {@value #HEAP}: the
 * smallest heap the app supports (D18.2). Measured: it fits down to an 80 MiB heap and runs out of
 * memory at 72 MiB.
 */
class DefaultUnlockHeapTest {

  static final String HEAP = "128m";
  private static final String OK = "DEFAULT_UNLOCK_OK";

  @TempDir Path tmp;

  @Test
  void aDefaultProfileUnlockFitsTheSmallestSupportedHeap()
      throws IOException, InterruptedException {
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    Path output = tmp.resolve("child.txt");
    Process p =
        new ProcessBuilder(
                java.toString(),
                "-Xmx" + HEAP,
                "-cp",
                System.getProperty("java.class.path"),
                Child.class.getName())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    boolean finished = p.waitFor(120, TimeUnit.SECONDS);
    if (!finished) {
      p.destroyForcibly();
    }
    String out = Files.readString(output, StandardCharsets.UTF_8);
    assertTrue(finished, "the child JVM did not finish");
    assertEquals(0, p.exitValue(), out);
    assertTrue(out.contains(OK), out);
  }

  /** Runs in the child JVM. Prints only a fixed marker: no key or password. */
  static final class Child {
    public static void main(String[] args) {
      byte[] dataKey = new byte[PasswordKey.KEY_BYTES];
      Arrays.fill(dataKey, (byte) 0x5a);
      byte[] password = "CANARY_HEAP_PASSWORD_7f3e".getBytes(StandardCharsets.UTF_8);
      KeyFile f = KeyFile.create(dataKey, password);
      if (!Arrays.equals(dataKey, f.unwrap(KeyFile.PASSWORD, password))) {
        System.exit(2);
      }
      System.out.println(OK);
    }
  }
}

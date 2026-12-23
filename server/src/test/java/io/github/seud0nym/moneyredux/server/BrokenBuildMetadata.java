package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A {@code git.properties} that {@link BuildInfo} cannot read, for a child JVM (issue #337). */
final class BrokenBuildMetadata {

  private BrokenBuildMetadata() {}

  /** A class path folder, made under {@code tmp}, to put ahead of the real one. */
  static Path in(Path tmp) throws IOException {
    Path folder = Files.createDirectory(tmp.resolve("broken-metadata"));
    // Not a Unicode escape: Properties.load refuses it.
    Files.writeString(folder.resolve("git.properties"), "git.commit.id.full=\\uZZZZ\n");
    return folder;
  }

  static void assertStoppedTheStart(String out, String event) {
    assertTrue(out.contains(event), out);
    assertTrue(out.contains("IllegalArgumentException"), out);
    assertFalse(out.contains("BindException"), out);
    assertFalse(out.contains("event=server.started"), out);
  }
}

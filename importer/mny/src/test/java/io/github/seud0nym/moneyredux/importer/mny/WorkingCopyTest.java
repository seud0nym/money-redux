package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The working copy of the Money file goes where the caller says, and never stays there. */
class WorkingCopyTest {

  @TempDir static Path tmp;
  static Path money;

  @BeforeAll
  static void fixture() throws Exception {
    Log.silenceLibraryLogging();
    money = SyntheticMoney.create(tmp);
  }

  private static Path newDir(String name) throws Exception {
    return Files.createDirectories(tmp.resolve(name));
  }

  private static List<Path> under(Path dir) throws Exception {
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(p -> !p.equals(dir)).toList();
    }
  }

  /** Records what is in {@code work} once the copy is made, then fails if asked to. */
  private static Faults watching(Path work, List<Path> seen, boolean fail) {
    return new Faults() {
      @Override
      public void at(Point point, int tableNo, long row) throws Exception {
        if (point == Point.AFTER_COPY) {
          seen.addAll(under(work));
          if (fail) {
            throw new IllegalStateException();
          }
        }
      }
    };
  }

  private static TestRun.Result raw(String name, Path work, Faults faults) throws Exception {
    Path out = newDir("out_" + name);
    Path logs = newDir("logs_" + name);
    return TestRun.run(
        Map.of(),
        faults,
        logs,
        "raw",
        "--money",
        money.toString(),
        "--out",
        out.toString(),
        "--work",
        work.toString(),
        "--logs",
        logs.toString());
  }

  private static void assertCopyWasIn(Path work, List<Path> seen) {
    assertTrue(
        seen.stream()
            .anyMatch(
                p ->
                    p.getFileName().toString().equals("copy.bin")
                        && p.getParent().getParent().equals(work)),
        "no copy in the given folder");
  }

  @Test
  void theCopyIsMadeInTheGivenFolderAndRemovedAfterARun() throws Exception {
    Path work = newDir("CANARY_WORK_ok");
    List<Path> seen = new ArrayList<>();

    TestRun.Result r = raw("ok", work, watching(work, seen, false));

    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertCopyWasIn(work, seen);
    assertEquals(List.of(), under(work));
    assertFalse(r.all().contains("CANARY_WORK"), "a path was logged");
  }

  @Test
  void theCopyIsRemovedAfterAFailedRun() throws Exception {
    Path work = newDir("CANARY_WORK_failed");
    List<Path> seen = new ArrayList<>();

    TestRun.Result r = raw("failed", work, watching(work, seen, true));

    assertEquals(Main.EXIT_FAILURE, r.exit(), r.console());
    assertCopyWasIn(work, seen);
    assertEquals(List.of(), under(work));
    assertFalse(r.all().contains("CANARY_WORK"), "a path was logged");
  }

  @Test
  void aWorkFolderThatDoesNotExistStopsTheRun() throws Exception {
    Path work = tmp.resolve("CANARY_WORK_missing");

    TestRun.Result r = raw("missing", work, Faults.NONE);

    assertEquals(Main.EXIT_FAILURE, r.exit(), r.console());
    assertTrue(r.console().contains("WORK_DIR_NOT_A_DIRECTORY"), r.console());
    assertFalse(Files.exists(work));
    assertFalse(r.all().contains("CANARY_WORK"), "a path was logged");
  }
}

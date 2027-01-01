package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney;
import io.github.seud0nym.moneyredux.importer.mny.raw.RawArchiver;
import io.github.seud0nym.moneyredux.importer.mny.source.MoneySource;
import io.github.seud0nym.moneyredux.importer.mny.stage.Stager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the importer does where there are no POSIX permissions (docs/architecture.md, Importer
 * output files): an ACL for the owner alone, or nothing written. On Windows the other tests check
 * the ACLs of real files; these use file systems in memory.
 */
class PrivateOutputTest {

  @TempDir static Path tmp;
  static Path money;
  static Path raw;

  @BeforeAll
  static void fixture() throws Exception {
    Log.silenceLibraryLogging();
    money = SyntheticMoney.create(tmp);
    Path out = Files.createDirectories(tmp.resolve("out"));
    Path logs = Files.createDirectories(tmp.resolve("logs"));
    TestRun.Result r =
        TestRun.run(
            Map.of(),
            Faults.NONE,
            logs,
            "raw",
            "--money",
            money.toString(),
            "--out",
            out.toString(),
            "--logs",
            logs.toString());
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    raw = out.resolve("raw.sqlite");
  }

  /** As on Windows: ACLs and no POSIX permissions. Files there belong to the current user. */
  private static FileSystem aclOnly() {
    return Jimfs.newFileSystem(
        Configuration.windows().toBuilder()
            .setAttributeViews("basic", "owner", "acl")
            .setDefaultAttributeValue(
                "owner:owner", ProcessHandle.current().info().user().orElseThrow())
            .build());
  }

  /** A file system with neither POSIX permissions nor ACLs. */
  private static FileSystem neither() {
    return Jimfs.newFileSystem(
        Configuration.windows().toBuilder().setAttributeViews("basic").build());
  }

  private static List<String> names(Path dir) throws Exception {
    try (Stream<Path> s = Files.list(dir)) {
      return s.map(p -> p.getFileName().toString()).sorted().toList();
    }
  }

  private static void assertRefused(Step step, Reason reason, StepFailure f) {
    assertEquals(step, f.step());
    assertEquals(reason, f.reason());
  }

  @Test
  void withOnlyAclsTheDirectoryAndFilesAllowTheirOwnerAlone() throws Exception {
    try (FileSystem fs = aclOnly()) {
      Path dir = fs.getPath("C:\\CANARY_PRIVATE");
      PrivateOutput.directory(Step.REPORT, dir);
      assertTrue(OwnerOnly.isPrivateDirectory(dir));
      PrivateOutput.directory(Step.REPORT, dir);

      Path file = dir.resolve("canary");
      PrivateOutput.createFile(Step.WRITE_RAW, file, SqliteFiles.PLAIN);
      assertTrue(OwnerOnly.isPrivateFile(file));
      assertThrows(
          FileAlreadyExistsException.class,
          () -> PrivateOutput.createFile(Step.WRITE_RAW, file, SqliteFiles.PLAIN));
    }
  }

  @Test
  void withOnlyAclsAnExistingDirectoryIsCheckedAndNotChanged() throws Exception {
    try (FileSystem fs = aclOnly()) {
      Path dir = Files.createDirectory(fs.getPath("C:\\CANARY_PRIVATE"));
      for (int i = 0; i < 2; i++) {
        assertRefused(
            Step.REPORT,
            Reason.PRIVATE_DIR_PERMISSIONS,
            assertThrows(StepFailure.class, () -> PrivateOutput.directory(Step.REPORT, dir)));
      }
    }
  }

  @Test
  void withNeitherNothingIsMade() throws Exception {
    try (FileSystem fs = neither()) {
      Path dir = fs.getPath("C:\\CANARY_PRIVATE");
      assertRefused(
          Step.REPORT,
          Reason.PRIVATE_DIR_PERMISSIONS,
          assertThrows(StepFailure.class, () -> PrivateOutput.directory(Step.REPORT, dir)));
      assertFalse(Files.exists(dir));
      Files.createDirectory(dir);
      assertRefused(
          Step.REPORT,
          Reason.PRIVATE_DIR_PERMISSIONS,
          assertThrows(StepFailure.class, () -> PrivateOutput.directory(Step.REPORT, dir)));
      Path file = fs.getPath("C:\\canary");
      assertRefused(
          Step.WRITE_RAW,
          Reason.OUTPUT_FILE_PERMISSIONS,
          assertThrows(
              StepFailure.class,
              () -> PrivateOutput.createFile(Step.WRITE_RAW, file, SqliteFiles.PLAIN)));
      assertFalse(Files.exists(file));
    }
  }

  @Test
  void aPlainFileThatDidNotKeepItsPermissionsIsRemoved() throws Exception {
    Path file = tmp.resolve("canary-dropped");
    assertRefused(
        Step.WRITE_RAW,
        Reason.OUTPUT_FILE_PERMISSIONS,
        assertThrows(
            StepFailure.class,
            () ->
                PrivateOutput.createAndOpen(Step.WRITE_RAW, file, SqliteFiles.PLAIN, _ -> false)));
    assertFalse(Files.exists(file));
    assertThrows(
        IOException.class,
        () ->
            PrivateOutput.createAndOpen(
                Step.WRITE_RAW,
                file,
                SqliteFiles.PLAIN,
                _ -> {
                  throw new IOException();
                }));
    assertFalse(Files.exists(file), "nor one that could not be read back");

    PrivateOutput.createFile(Step.WRITE_RAW, file, SqliteFiles.PLAIN);
    assertTrue(OwnerOnly.isPrivateFile(file), "a retry is not refused by what was left");
  }

  @Test
  void anEncryptedFileIsNotReadBack() throws Exception {
    Path file = tmp.resolve("canary-encrypted");
    SqliteFiles keyed = SqliteFiles.keyed(new byte[SqliteFiles.KEY_BYTES]);
    PrivateOutput.createAndOpen(Step.WRITE_RAW, file, keyed, _ -> false).close();
    assertTrue(OwnerOnly.isPrivateFile(file), "but is made owner-only all the same");
  }

  @Test
  void rawStopsAndKeepsTheEarlierFile() throws Exception {
    ByteArrayOutputStream console = new ByteArrayOutputStream();
    Log log = Log.consoleOnly(new PrintStream(console, true, StandardCharsets.UTF_8));
    try (FileSystem fs = neither();
        MoneySource source = MoneySource.open(money, null, tmp, log, Faults.NONE)) {
      Path out = Files.createDirectory(fs.getPath("C:\\CANARY_OUT"));
      byte[] earlier = {1, 2, 3};
      Files.write(out.resolve("raw.sqlite"), earlier);
      StepFailure f =
          assertThrows(
              StepFailure.class,
              () ->
                  new RawArchiver(SqliteFiles.PLAIN, log, Faults.NONE)
                      .archive(
                          source.database(),
                          new RawArchiver.SourceFacts(
                              source.sizeBytes(), source.mtime(), Instant.now(), source.identity()),
                          out));
      assertRefused(Step.WRITE_RAW, Reason.OUTPUT_FILE_PERMISSIONS, f);
      assertEquals(List.of("raw.sqlite"), names(out));
      assertArrayEquals(earlier, Files.readAllBytes(out.resolve("raw.sqlite")));
      f.log(log);
    }
    String text = console.toString(StandardCharsets.UTF_8);
    assertTrue(text.contains("step=WRITE_RAW reason=OUTPUT_FILE_PERMISSIONS"), text);
    assertFalse(text.contains("CANARY"), "no path is logged");
  }

  @Test
  void stagingStopsAndPublishesNothing() throws Exception {
    ByteArrayOutputStream console = new ByteArrayOutputStream();
    Log log = Log.consoleOnly(new PrintStream(console, true, StandardCharsets.UTF_8));
    try (FileSystem fs = neither()) {
      Path out = Files.createDirectory(fs.getPath("C:\\CANARY_OUT"));
      Stager stager = new Stager(SqliteFiles.PLAIN, false, log);
      LocalDate day = LocalDate.of(2026, 12, 1);
      StepFailure staging =
          assertThrows(StepFailure.class, () -> stager.stage(raw, out, null, day));
      assertRefused(Step.WRITE_STAGING, Reason.OUTPUT_FILE_PERMISSIONS, staging);
      staging.log(log);
      StepFailure report =
          assertThrows(
              StepFailure.class, () -> stager.stage(raw, out, out.resolve("private"), day));
      assertRefused(Step.REPORT, Reason.PRIVATE_DIR_PERMISSIONS, report);
      report.log(log);
      assertEquals(List.of(), names(out));
    }
    String text = console.toString(StandardCharsets.UTF_8);
    assertTrue(text.contains("step=WRITE_STAGING reason=OUTPUT_FILE_PERMISSIONS"), text);
    assertTrue(text.contains("step=REPORT reason=PRIVATE_DIR_PERMISSIONS"), text);
    assertFalse(text.contains("CANARY"), "no path is logged");
  }
}

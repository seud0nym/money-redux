package io.github.seud0nym.moneyredux.importer.mny.source;

import com.healthmarketscience.jackcess.Database;
import com.healthmarketscience.jackcess.DatabaseBuilder;
import com.healthmarketscience.jackcess.DateTimeType;
import com.healthmarketscience.jackcess.crypt.CryptCodecProvider;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.Faults;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import io.github.seud0nym.moneyredux.importer.mny.log.Code;
import io.github.seud0nym.moneyredux.importer.mny.log.Field;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * A read-only view of a Money file. The file itself is never opened: it is copied into a private
 * directory of its own (in the system temp folder, or in a folder the caller chooses), the copy is
 * checked and made read-only, and the copy is opened read-only. Closing deletes the copy.
 */
public final class MoneySource implements AutoCloseable {

  /** Header offset of the MSISAM salt, the 4 random bytes that identify a Money file. */
  static final int SALT_OFFSET = 0x72;

  static final int SALT_LENGTH = 4;

  private final Log log;
  private final Path workDir;
  private final Path copy;
  private final Thread cleanupHook;
  private Database db;
  private long sizeBytes;
  private java.time.Instant mtime;
  private String identity;

  private MoneySource(Log log, Path workDir, Path copy) {
    this.log = log;
    this.workDir = workDir;
    this.copy = copy;
    this.cleanupHook = new Thread(this::deleteCopy, "money-copy-cleanup");
    Runtime.getRuntime().addShutdownHook(cleanupHook);
  }

  /**
   * Copies and opens {@code source}. {@code password} may be null or empty for a file without one.
   *
   * @param workParent the folder to make the copy's private directory in, which must exist; null
   *     for the system temp folder. A process that is killed leaves the copy there, so a caller
   *     that sweeps a folder of its own at start passes a folder inside it
   * @throws StepFailure on any problem; nothing is left behind
   */
  public static MoneySource open(
      Path source, String password, Path workParent, Log log, Faults faults) {
    if (!Files.isRegularFile(source)) {
      throw StepFailure.of(Step.COPY, Reason.SOURCE_NOT_A_FILE);
    }
    Path workDir =
        StepFailure.guard(
            Step.COPY,
            () ->
                workParent == null
                    ? Files.createTempDirectory("mb-extract-")
                    : Files.createTempDirectory(workParent, "mb-extract-"));
    MoneySource ms = new MoneySource(log, workDir, workDir.resolve("copy.bin"));
    try {
      ms.copyFrom(source, faults);
      ms.openCopy(password, faults);
      return ms;
    } catch (RuntimeException | Error e) {
      ms.close();
      throw e;
    }
  }

  private void copyFrom(Path source, Faults faults) {
    StepFailure.guard(
        Step.COPY,
        () -> {
          Files.copy(source, copy);
          long sourceSize = Files.size(source);
          sizeBytes = sourceSize;
          mtime = Files.getLastModifiedTime(source).toInstant();
          long copySize = Files.size(copy);
          if (sourceSize != copySize) {
            throw StepFailure.of(Step.COPY, Reason.SIZE_MISMATCH);
          }
          if (!copy.toFile().setReadOnly()) {
            throw StepFailure.of(Step.COPY, Reason.EXCEPTION);
          }
          identity = identityOf(copy);
          faults.at(Faults.Point.AFTER_COPY, 0, -1);
          log.event(Code.SOURCE_COPIED)
              .with(Field.SIZE_DIGITS, Long.toString(copySize).length())
              .emit();
          return null;
        });
  }

  private void openCopy(String password, Faults faults) {
    StepFailure.guard(
        Step.OPEN,
        () -> {
          CryptCodecProvider codec =
              (password == null || password.isEmpty())
                  ? new CryptCodecProvider()
                  : new CryptCodecProvider(password);
          db = new DatabaseBuilder().setPath(copy).setReadOnly(true).setCodecProvider(codec).open();
          db.setDateTimeType(DateTimeType.LOCAL_DATE_TIME);
          int tables = db.getTableNames().size();
          faults.at(Faults.Point.AFTER_OPEN, 0, -1);
          log.event(Code.SOURCE_OPENED)
              .with(Field.FORMAT, db.getFileFormat())
              .with(Field.TABLES, tables)
              .emit();
          return null;
        });
  }

  public Database database() {
    return db;
  }

  public long sizeBytes() {
    return sizeBytes;
  }

  public java.time.Instant mtime() {
    return mtime;
  }

  /**
   * The file's identity: the SHA-256, in lowercase hex, of the MSISAM salt at header offset 0x72.
   * It differs between files and is assumed (not yet verified, docs/money-notes.md) to stay the
   * same when Money saves the file, so a consumer can tell a re-import of the same file from
   * another file without the file's name. Null for a file too short to have the salt (such a file
   * does not open).
   */
  public String identity() {
    return identity;
  }

  static String identityOf(Path file) throws java.io.IOException {
    byte[] salt = new byte[SALT_LENGTH];
    try (InputStream in = Files.newInputStream(file)) {
      in.skipNBytes(SALT_OFFSET);
      if (in.readNBytes(salt, 0, SALT_LENGTH) != SALT_LENGTH) {
        return null;
      }
    } catch (java.io.EOFException tooShort) {
      return null;
    }
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(salt));
    } catch (java.security.NoSuchAlgorithmException e) {
      // Every Java platform has SHA-256.
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void close() {
    if (db != null) {
      try {
        db.close();
      } catch (Throwable t) {
        log.event(Code.CLEANUP_FAILED)
            .with(Field.STEP, Step.CLEANUP)
            .with(Field.EXCEPTION, t)
            .emit();
      }
      db = null;
    }
    deleteCopy();
    try {
      Runtime.getRuntime().removeShutdownHook(cleanupHook);
    } catch (IllegalStateException alreadyShuttingDown) {
      // The hook is running or will run; it deletes the copy.
    }
  }

  private synchronized void deleteCopy() {
    try {
      if (Files.exists(copy)) {
        copy.toFile().setWritable(true);
        Files.delete(copy);
      }
      Files.deleteIfExists(workDir);
    } catch (Throwable t) {
      log.event(Code.CLEANUP_FAILED).with(Field.STEP, Step.CLEANUP).with(Field.EXCEPTION, t).emit();
    }
  }
}

package io.github.seud0nym.moneyredux.importer.mny;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.fs.OwnerOnly.NotRestrictedException;
import java.io.IOException;
import java.nio.channels.WritableByteChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Makes everything the importer writes that holds data: raw.sqlite, staging.sqlite, the private
 * report and its directory. One rule for all of them (docs/architecture.md, Importer output files):
 * each is owner-only before anything is written to it, by POSIX permissions or else (Windows) by an
 * ACL for its owner alone, or the run stops.
 *
 * <p>Some drives take a permission without an error and do not keep it (FAT on Linux, some network
 * shares), so a plain file's access is read back. An encrypted one (the server's imports) is made
 * the same way, but is not read back: it cannot be read without the run's key, and a server whose
 * data is on such a drive must still be able to import.
 */
public final class PrivateOutput {

  private PrivateOutput() {}

  /** Creates a new, empty file for {@code files} to open; fails if anything is already there. */
  public static void createFile(Step step, Path file, SqliteFiles files) throws IOException {
    createAndOpen(step, file, files).close();
  }

  /**
   * Creates a new file and opens it for writing; fails if anything, a symbolic link included, is
   * already there.
   *
   * @throws StepFailure with {@link Reason#OUTPUT_FILE_PERMISSIONS} if the file is not owner-only;
   *     it is removed
   */
  public static WritableByteChannel createAndOpen(Step step, Path file, SqliteFiles files)
      throws IOException {
    return createAndOpen(step, file, files, OwnerOnly::isPrivateFile);
  }

  /** Reads back whether a file is its owner's alone. */
  @FunctionalInterface
  interface Readback {
    boolean isPrivate(Path file) throws IOException;
  }

  /** For tests, which have no drive that drops permissions. */
  static WritableByteChannel createAndOpen(
      Step step, Path file, SqliteFiles files, Readback readback) throws IOException {
    WritableByteChannel channel;
    try {
      channel = OwnerOnly.createAndOpen(file);
    } catch (NotRestrictedException e) {
      throw StepFailure.of(step, Reason.OUTPUT_FILE_PERMISSIONS, e);
    }
    if (files.encrypted()) {
      return channel;
    }
    try {
      if (!readback.isPrivate(file)) {
        throw StepFailure.of(step, Reason.OUTPUT_FILE_PERMISSIONS);
      }
      return channel;
    } catch (IOException | RuntimeException e) {
      try {
        channel.close();
        Files.deleteIfExists(file);
      } catch (IOException | RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  /**
   * Creates the private directory (owner-only) or, if it exists, refuses one that is not a real
   * directory, is accessible to others, or is owned by another user: such a directory would let
   * another local user swap the report's temporary file, or read the check inputs (such as
   * money-balances.csv). On Windows, owner-only means an ACL that allows nobody but the owner, so
   * an existing folder made with Explorer (which also lists SYSTEM and Administrators) is refused:
   * let the importer create it.
   *
   * @throws StepFailure with {@link Reason#PRIVATE_DIR_PERMISSIONS}
   */
  public static void directory(Step step, Path dir) throws IOException {
    boolean there = Files.exists(dir, LinkOption.NOFOLLOW_LINKS);
    if (!there) {
      try {
        OwnerOnly.createDirectories(dir);
      } catch (NotRestrictedException e) {
        throw StepFailure.of(step, Reason.PRIVATE_DIR_PERMISSIONS, e);
      } catch (FileAlreadyExistsException raced) {
        // Made by someone else since the check: validate it, never change it.
        there = true;
      }
    }
    // One made here is the process's own, so only its access is read back. (With POSIX permissions
    // one that another user made since the check is not told apart, but owner-only it is closed to
    // us.)
    if (there ? !OwnerOnly.isPrivateDirectory(dir) : !OwnerOnly.isPrivateFile(dir)) {
      throw StepFailure.of(step, Reason.PRIVATE_DIR_PERMISSIONS);
    }
  }
}

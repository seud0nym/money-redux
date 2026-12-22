package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Remembers, across a lock and a restart, that the user has not yet confirmed they saved the
 * recovery key of a book an import made (docs/schema-design.md D18.10): an empty file, {@code
 * <book>.keys.unsaved}, beside the key file. It holds nothing, and whether it is there decides only
 * whether a notice is shown, so a failure to write or delete it is logged and goes no further.
 */
public final class RecoveryMark {

  private static final String SUFFIX = ".unsaved";

  private RecoveryMark() {}

  static Path pathFor(Path bookFile) {
    Path keys = KeyFile.pathFor(bookFile);
    return keys.resolveSibling(keys.getFileName() + SUFFIX);
  }

  /** Whether the recovery key is still to be confirmed. */
  public static boolean present(Path bookFile) {
    return Files.exists(pathFor(bookFile), LinkOption.NOFOLLOW_LINKS);
  }

  /** Records that the recovery key is still to be confirmed. */
  public static void set(Path bookFile, Log log) {
    try {
      // Owner-only, as the book and its key file are.
      Book.createPrivately(pathFor(bookFile));
    } catch (FileAlreadyExistsException e) {
      // Left by an earlier book here: it says the same.
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_RECOVERY_MARK_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /** Records that the recovery key was confirmed, or that there is no longer one to confirm. */
  public static void clear(Path bookFile, Log log) {
    try {
      Files.deleteIfExists(pathFor(bookFile));
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_RECOVERY_MARK_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }
}

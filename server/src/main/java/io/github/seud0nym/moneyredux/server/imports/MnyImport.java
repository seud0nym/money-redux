package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import io.github.seud0nym.moneyredux.common.log.Exceptions;
import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.ReadOnlyFile;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.jooq.DSLContext;

/**
 * Imports a Money staging file (importer/mny/docs/staging-schema.md) into a book: the core ledger,
 * investments, loans, schedules, the budget and savings goals of docs/schema-design.md section 6.1,
 * then the checks of section 6.2, in one database transaction. Any failure leaves the book as it
 * was and is reported as an {@link ImportException} with a reason.
 *
 * <p>Into a book that already has a Money import, the same Money file is re-imported instead
 * ({@link Reimport}, design D15): only what changed in Money is applied, and Money wins.
 *
 * <p>The staging file is opened read-only and never written. Logs carry counts, reason codes and
 * Money ids only.
 */
public final class MnyImport {

  /** The staging schema version this build reads. */
  public static final int STAGING_VERSION = 18;

  /**
   * Staging holds every amount in hundredths, so the book's base currency must have two decimal
   * places ({@code BASE_CURRENCY_NOT_CENTS}).
   */
  public static final int BASE_MINOR_UNITS = 2;

  private MnyImport() {}

  /** Whether the book keeps whole account numbers (D11): off until its user turns it on. */
  static boolean keepsFullAccountNumbers(DSLContext db) {
    Long keep =
        db.select(BOOK.KEEP_FULL_ACCOUNT_NUMBERS)
            .from(BOOK)
            .fetchOne(BOOK.KEEP_FULL_ACCOUNT_NUMBERS);
    return keep != null && keep == 1;
  }

  /**
   * What the user confirms with an import.
   *
   * @param ownFile the staging file comes from the book's own Money file. Used only by a re-import
   *     into a book that cannot tell by itself, since it has not recorded Money's id for the file:
   *     the identity is then recorded with the re-import ({@link ImportResult#identityAdopted()}).
   *     Without it such a book is refused ({@code BOOK_IDENTITY_MISSING}). A file with another id,
   *     or whose transactions are not the book's, is refused all the same ({@code DIFFERENT_FILE}).
   * @param older a re-import of a snapshot saved earlier than the last import's is to go ahead
   *     (design D15b); without it, it is refused ({@code SOURCE_OLDER})
   * @param removals how many rows made in the app a re-import may remove, as the refusal told
   *     ({@link AppRemoval#total()}); null for none confirmed. A re-import that would remove
   *     another number is refused ({@code APP_ENTRIES_NOT_CONFIRMED})
   */
  public record Confirmed(boolean ownFile, boolean older, Long removals) {
    /** Nothing confirmed. */
    public static final Confirmed NONE = new Confirmed(false, false, null);
  }

  /**
   * The book a first import makes, for a book with no {@code book} row yet: it is written with the
   * import, in its transaction ({@link BookSetup#forMoneyImport(DSLContext, String, String,
   * String)}), so a failed import leaves no {@code book} row.
   *
   * @param name the book's name; never logged
   * @param baseCurrencyCode the base currency, a current currency with {@link #BASE_MINOR_UNITS}
   * @param locale a BCP 47 tag choosing the account group file
   */
  public record NewBook(String name, String baseCurrencyCode, String locale) {
    @Override
    public String toString() {
      // The name is the user's: never in a log or an error, even by accident.
      return "NewBook[]";
    }
  }

  /**
   * An import without the user's confirmation that the staging file is the book's own: see {@link
   * #run(Book, Path, Confirmed, Log)}.
   */
  public static ImportResult run(Book book, Path staging, Log log) {
    return run(book, staging, false, log);
  }

  /**
   * @param ownFileConfirmed see {@link Confirmed#ownFile()}; no older snapshot is confirmed
   * @throws ImportException with a reason; the book is unchanged
   */
  public static ImportResult run(Book book, Path staging, boolean ownFileConfirmed, Log log) {
    return run(book, staging, new Confirmed(ownFileConfirmed, false, null), log);
  }

  /**
   * Each new account is filed under its kind's default group ({@code account_kind_default}); a kind
   * with no default leaves the account with no group, counted.
   *
   * @param confirmed what the user confirms
   * @throws ImportException with a reason; the book is unchanged
   */
  public static ImportResult run(Book book, Path staging, Confirmed confirmed, Log log) {
    return run(book, staging, confirmed, null, log);
  }

  /**
   * @param newBook the book to make with this import, for a book with no {@code book} row; null for
   *     a book that has one
   * @throws ImportException with a reason; the book is unchanged
   */
  public static ImportResult run(
      Book book, Path staging, Confirmed confirmed, NewBook newBook, Log log) {
    return run(book, staging, null, confirmed, newBook, log);
  }

  /**
   * @param stagingKey the key staging is encrypted with, or null for a plain file; only read
   * @param newBook the book to make with this import, for a book with no {@code book} row; null for
   *     a book that has one
   * @throws ImportException with a reason; the book is unchanged
   */
  public static ImportResult run(
      Book book, Path staging, byte[] stagingKey, Confirmed confirmed, NewBook newBook, Log log) {
    return run(book, staging, stagingKey, confirmed, newBook, () -> true, log);
  }

  /**
   * @param beforeNewBook as {@link ImportService#beforeNewBook}; not asked without {@code newBook}
   */
  static ImportResult run(
      Book book,
      Path staging,
      byte[] stagingKey,
      Confirmed confirmed,
      NewBook newBook,
      BooleanSupplier beforeNewBook,
      Log log) {
    long started = System.nanoTime();
    log.event(Code.IMPORT_STARTED).emit();
    ImportResult result;
    try {
      if (newBook == null && Reimport.applies(book.dsl())) {
        result = Reimport.run(book, () -> read(staging, stagingKey), confirmed, log);
      } else {
        result = firstImport(book, read(staging, stagingKey), newBook, beforeNewBook, log);
      }
    } catch (ImportException e) {
      throw fail(log, Exceptions.outOfMemory(e) ? outOfMemoryFailure(e.original()) : e);
    } catch (RuntimeException | OutOfMemoryError e) {
      // The transaction is rolled back by now, and what filled the memory is let go of.
      throw fail(
          log,
          Exceptions.outOfMemory(e)
              ? outOfMemoryFailure(e)
              : new ImportException(Reason.WRITE_FAILED, e));
    }
    // Committed. A failure to log from here on is not a failed import, so it is not reported as
    // one.
    if (result.identityAdopted()) {
      // That it was adopted, never the identity itself.
      log.event(Code.IMPORT_IDENTITY_ADOPTED).emit();
    }
    for (Map.Entry<ImportCount, Long> e : result.counts().entrySet()) {
      log.event(Code.IMPORT_COUNTED)
          .with(Field.IMPORT_COUNT, e.getKey())
          .with(Field.COUNT, e.getValue())
          .emit();
    }
    int table = 0;
    for (Map.Entry<String, Map<SyncAction, Long>> t : result.synced().entrySet()) {
      table++;
      for (Map.Entry<SyncAction, Long> a : t.getValue().entrySet()) {
        if (a.getValue() == 0) {
          continue;
        }
        log.event(Code.IMPORT_SYNCED)
            .with(Field.TABLE, Ident.of(t.getKey(), table))
            .with(Field.SYNC_ACTION, a.getKey())
            .with(Field.COUNT, a.getValue())
            .emit();
      }
    }
    log.event(Code.IMPORT_DONE)
        .with(Field.IMPORT_RUN, result.importRunId())
        .with(Field.MS, (System.nanoTime() - started) / 1_000_000)
        .emit();
    return result;
  }

  private static ImportResult firstImport(
      Book book, Staged staged, NewBook newBook, BooleanSupplier beforeNewBook, Log log) {
    return book.dsl()
        .transactionResult(
            cfg -> {
              if (newBook != null) {
                makeBook(cfg.dsl(), newBook);
              }
              ImportResult result = new Writer(cfg.dsl(), staged, log).run();
              if (newBook != null && !beforeNewBook.getAsBoolean()) {
                throw new ImportException(Reason.WRITE_FAILED);
              }
              return result;
            });
  }

  private static ImportException outOfMemoryFailure(Throwable t) {
    return new ImportException(Reason.OUT_OF_MEMORY, t);
  }

  /** Writes the new book's {@code book} row, currencies and account groups, inside the import. */
  private static void makeBook(DSLContext db, NewBook newBook) {
    try {
      BookSetup.forMoneyImport(db, newBook.name(), newBook.baseCurrencyCode(), newBook.locale());
    } catch (BookException e) {
      throw switch (e.reason()) {
        case ALREADY_SET_UP -> new ImportException(Reason.BOOK_EXISTS);
        case INVALID_NAME, INVALID_BASE_CURRENCY -> new ImportException(Reason.NEW_BOOK_INVALID);
        default -> new ImportException(Reason.WRITE_FAILED, e);
      };
    }
  }

  private static Staged read(Path staging, byte[] key) {
    if (!Files.isRegularFile(staging)) {
      throw new ImportException(Reason.STAGING_NOT_FOUND);
    }
    if (!ReadOnlyFile.isUsable(staging)) {
      throw new ImportException(Reason.STAGING_UNREADABLE);
    }
    try (Connection c = ReadOnlyFile.connect(staging, key)) {
      return Staged.read(c, STAGING_VERSION);
    } catch (ImportException e) {
      throw e;
    } catch (Exception e) {
      throw new ImportException(Reason.STAGING_UNREADABLE, e);
    }
  }

  private static ImportException fail(Log log, ImportException e) {
    Log.Event ev = log.event(Code.IMPORT_FAILED).with(Field.IMPORT_REASON, e.reason());
    if (e.original() != null) {
      ev.with(Field.EXCEPTION, e);
    }
    if (e.mnyId() != null) {
      ev.with(Field.MNY_ID, e.mnyId());
    }
    ev.emit();
    return e;
  }
}

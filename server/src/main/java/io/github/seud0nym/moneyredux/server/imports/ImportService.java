package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Exceptions;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.ApiException;
import io.github.seud0nym.moneyredux.server.ErrorCode;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Runs a Money import in the background, one at a time: the uploaded file is copied into a fresh
 * folder under {@code tempRoot}, the importer extracts it to staging there, {@link MnyImport} reads
 * staging into the book, and the folder is deleted before the run is reported finished (also when
 * it fails). Each change of {@link ImportStatus} goes to the listeners.
 *
 * <p>The folder holds the user's Money file, so the file's name is never read, and logs carry
 * reason codes and counts only. Into a book that already has a Money import this is a re-import
 * ({@link MnyImport}).
 */
public final class ImportService implements AutoCloseable {

  /** The book runs write to; null until the first run has made it ({@link NewBookFile}). */
  private volatile Book book;

  private final Extractor extractor;
  private final Path tempRoot;
  private final Log log;
  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "import");
            t.setDaemon(true);
            return t;
          });
  private volatile BooleanSupplier beforeNewBook = () -> true;

  private final List<Consumer<ImportStatus>> listeners = new CopyOnWriteArrayList<>();

  private final Duration closeWait;

  private final ImportTurn turn;

  private ImportStatus status;

  /** The uids of the accounts {@link #status} names, if it is how a run ended. */
  private List<String> namedAccounts = List.of();

  /** The folder of the run in progress, so a run abandoned at close can be cleaned up. */
  private Path currentWork;

  /**
   * @param book the open book, or null when there is none yet: a run must then make it
   * @param tempRoot where each run's folder is made; created if missing, and it must be local
   */
  public ImportService(Book book, Extractor extractor, Path tempRoot, Log log) {
    this(book, extractor, tempRoot, log, new ImportTurn());
  }

  /**
   * @param turn shared with the services of the server's other books
   */
  public ImportService(Book book, Extractor extractor, Path tempRoot, Log log, ImportTurn turn) {
    this(book, extractor, tempRoot, log, Duration.ofSeconds(CLOSE_WAIT_SECONDS), turn);
  }

  /**
   * @param closeWait how long {@link #close} waits for a run, before and after interrupting it
   */
  public ImportService(Book book, Extractor extractor, Path tempRoot, Log log, Duration closeWait) {
    this(book, extractor, tempRoot, log, closeWait, new ImportTurn());
  }

  private ImportService(
      Book book, Extractor extractor, Path tempRoot, Log log, Duration closeWait, ImportTurn turn) {
    this.turn = turn;
    // A number of its own: a window may still hold the status of a service this one replaces.
    this.status = ImportStatus.idle(turn.nextRunNumber());
    this.closeWait = closeWait;
    this.book = book;
    this.extractor = extractor;
    this.tempRoot = tempRoot;
    this.log = log;
    try {
      prepareRoot(tempRoot, log);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Makes a temp folder owner-only and empties it: it holds nothing but a run in progress and spool
   * files, so anything found when nothing uses it is left over from a process that was killed, and
   * holds a Money file. Called by every new service for its book's own folder, and at start, before
   * any book is open, for the folder all of them are in, so a book that starts locked does not keep
   * a killed run's Money file until it is unlocked.
   *
   * @return the spool folder, made again empty
   */
  public static Path prepareRoot(Path root, Log log) throws IOException {
    Files.createDirectories(root);
    // Owner-only (a POSIX mode, or an ACL on Windows); refuses to go on if it cannot be.
    OwnerOnly.restrict(root);
    try (Stream<Path> left = Files.list(root)) {
      for (Path p : left.toList()) {
        deleteQuietly(p, log);
      }
    }
    return Files.createDirectories(spoolDir(root));
  }

  /** Where a backup of the book is made; whoever sends it deletes it. */
  public Path spoolDir() {
    return spoolDir(tempRoot);
  }

  /** The spool folder in a temp folder. */
  public static Path spoolDir(Path root) {
    return root.resolve("spool");
  }

  /** Where each run's folder goes. */
  public Path tempRoot() {
    return tempRoot;
  }

  /**
   * What a run asks just before it commits an import that gives the book its name ({@link
   * MnyImport.NewBook}): if the answer is false, the import fails and nothing of it is kept.
   */
  public void beforeNewBook(BooleanSupplier ready) {
    beforeNewBook = ready;
  }

  /** Calls {@code listener} with each new status, from the thread that changed it. */
  public void onChange(Consumer<ImportStatus> listener) {
    listeners.add(listener);
  }

  public synchronized ImportStatus status() {
    return status;
  }

  /**
   * How a run ended, as kept while its book is closed (locked, or being re-keyed): the status with
   * no names in it, and the uids of the accounts it named.
   */
  public record Outcome(ImportStatus status, List<String> namedAccounts) {}

  /** The last run's outcome, to keep for the book's next service; null if no run has ended. */
  public synchronized Outcome outcome() {
    if (!ImportStatus.DONE.equals(status.state()) && !ImportStatus.FAILED.equals(status.state())) {
      return null;
    }
    return new Outcome(ImportStatus.withAppAccounts(status, List.of()), namedAccounts);
  }

  /**
   * Reports an earlier service's outcome for the same book, until a run starts. The names of the
   * accounts it named are read from the book again. Call before the service is used; listeners are
   * not told.
   */
  public void restore(Outcome earlier) {
    ImportStatus restored = earlier.status();
    if (!earlier.namedAccounts().isEmpty()) {
      restored =
          ImportStatus.withAppAccounts(
              restored,
              book.dsl()
                  .select(ACCOUNT.NAME)
                  .from(ACCOUNT)
                  .where(ACCOUNT.UID.in(earlier.namedAccounts()))
                  .orderBy(ACCOUNT.NAME)
                  .fetch(ACCOUNT.NAME));
    }
    synchronized (this) {
      status = restored;
      namedAccounts = earlier.namedAccounts();
    }
  }

  /**
   * The uids of the accounts a status names. Looked up as the run ends, when the names are still
   * theirs. Not "every account made here": a refused import names what it would have left alone,
   * and one it would have taken for a Money account is made here again once it is undone.
   */
  private List<String> uidsNamed(ImportStatus s) {
    if (!ImportStatus.namesAccounts(s)) {
      return List.of();
    }
    try {
      return book.dsl()
          .select(ACCOUNT.UID)
          .from(ACCOUNT)
          .where(ACCOUNT.MNY_ID.isNull())
          .and(ACCOUNT.NAME.in(ImportStatus.appAccounts(s)))
          .fetch(ACCOUNT.UID);
    } catch (RuntimeException e) {
      // The run has ended all the same: after a lock its outcome then names no accounts.
      log.event(Code.IMPORT_JOB_FAILED).with(Field.EXCEPTION, e).emit();
      return List.of();
    }
  }

  /**
   * Copies the file and starts the run.
   *
   * @param money the uploaded file's bytes
   * @param savedAtMs when the file was last saved, epoch milliseconds (the browser's {@code
   *     File.lastModified}): set as the copy's modification time, so staging records it (design
   *     D15b)
   * @param password the Money file's password, or null
   * @param confirmed what the user confirms (see {@link MnyImport.Confirmed})
   * @return the status, RUNNING
   * @throws ApiException 409 {@code CONFLICT} when a run is in progress
   */
  public ImportStatus start(
      InputStream money, long savedAtMs, String password, MnyImport.Confirmed confirmed) {
    return start(money, savedAtMs, password, confirmed, null);
  }

  /**
   * Copies the file and starts the run.
   *
   * @param newBook the book the import makes, for a book with no {@code book} row yet; null for one
   *     that has it (see {@link MnyImport.NewBook})
   * @return the status, RUNNING
   * @throws ApiException 409 {@code CONFLICT} when a run is in progress
   */
  public ImportStatus start(
      InputStream money,
      long savedAtMs,
      String password,
      MnyImport.Confirmed confirmed,
      MnyImport.NewBook newBook) {
    return start(money, savedAtMs, password, confirmed, newBook, null);
  }

  /**
   * Copies the file and starts the run.
   *
   * @param newFile makes the book file, when there is no book yet; null when there is one. This
   *     service closes it, when the run ends or if it cannot start
   * @return the status, RUNNING
   * @throws ApiException 409 {@code CONFLICT} when a run is in progress, or {@code NO_BOOK} when
   *     there is neither a book nor {@code newFile}
   */
  public ImportStatus start(
      InputStream money,
      long savedAtMs,
      String password,
      MnyImport.Confirmed confirmed,
      MnyImport.NewBook newBook,
      NewBookFile newFile) {
    boolean started = false;
    try {
      ImportStatus first = begin(money, savedAtMs, password, confirmed, newBook, newFile);
      started = true;
      return first;
    } finally {
      if (!started && newFile != null) {
        newFile.close();
      }
    }
  }

  private ImportStatus begin(
      InputStream money,
      long savedAtMs,
      String password,
      MnyImport.Confirmed confirmed,
      MnyImport.NewBook newBook,
      NewBookFile newFile) {
    if (book == null && newFile == null) {
      throw new ApiException(409, ErrorCode.NO_BOOK, Map.of());
    }
    long runNumber;
    synchronized (this) {
      if (ImportStatus.RUNNING.equals(status.state())) {
        throw new ApiException(409, ErrorCode.CONFLICT, Map.of());
      }
      if (!turn.take()) {
        throw new ApiException(409, ErrorCode.IMPORT_ELSEWHERE, Map.of());
      }
      // Claimed before the copy, so a second upload cannot start while this one is read.
      runNumber = turn.nextRunNumber();
      status = ImportStatus.running(runNumber, ImportStatus.EXTRACTING);
    }
    Path work = null;
    Path file;
    try {
      work = Files.createTempDirectory(tempRoot, "import-");
      file = work.resolve("money.mny");
      Files.copy(money, file);
      Files.setLastModifiedTime(file, FileTime.fromMillis(savedAtMs));
    } catch (IOException | RuntimeException e) {
      deleteQuietly(work, log);
      turn.release();
      publish(ImportStatus.failed(runNumber, "INTERNAL_ERROR", null));
      log.event(Code.IMPORT_JOB_FAILED).with(Field.EXCEPTION, e).emit();
      throw new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
    }
    ImportStatus first = status();
    Path runDir = work;
    synchronized (this) {
      currentWork = runDir;
    }
    // Told before the worker starts, so the first message is always ahead of the later ones.
    notifyListeners(first);
    try {
      worker.execute(() -> run(runNumber, runDir, file, password, confirmed, newBook, newFile));
    } catch (RuntimeException e) {
      deleteQuietly(runDir, log);
      turn.release();
      publish(ImportStatus.failed(runNumber, "INTERNAL_ERROR", null));
      throw new ApiException(503, ErrorCode.SHUTTING_DOWN, Map.of());
    }
    return first;
  }

  private void run(
      long runNumber,
      Path work,
      Path file,
      String password,
      MnyImport.Confirmed confirmed,
      MnyImport.NewBook newBook,
      NewBookFile newFile) {
    ImportStatus outcome = ImportStatus.failed(runNumber, "INTERNAL_ERROR", null);
    // Closed, and so the run's key zeroed, before the finally block tells anyone the run ended.
    try (Extraction extracted =
        extractor.extract(file, password, keepsFullAccountNumbers(), work)) {
      publish(ImportStatus.running(runNumber, ImportStatus.IMPORTING));
      // Only now, with the Money file read and so its password proved, is a new book made (D18.10).
      Book target = newFile == null ? book : newFile.create();
      ImportResult r =
          MnyImport.run(
              target, extracted.staging(), extracted.key(), confirmed, newBook, beforeNewBook, log);
      // Committed: whatever happens next, the import is done and its book is kept.
      outcome =
          ImportStatus.done(
              runNumber, r, newFile == null && password != null && !password.isEmpty());
      if (newFile != null) {
        book = target;
        newFile.keep();
      }
    } catch (ExtractFailed e) {
      log.event(Code.IMPORT_EXTRACT_FAILED).with(Field.EXTRACT_KIND, e.kind()).emit();
      outcome =
          ImportStatus.failed(
              runNumber,
              switch (e.kind()) {
                case FAILED -> "EXTRACT_FAILED";
                case VERIFY_FAILED -> "EXTRACT_VERIFY_FAILED";
                case OUT_OF_MEMORY -> ImportException.Reason.OUT_OF_MEMORY.name();
              },
              null);
    } catch (ImportException e) {
      // Already logged by MnyImport, with its reason.
      outcome = ImportStatus.failed(runNumber, e);
    } catch (RuntimeException e) {
      log.event(Code.IMPORT_JOB_FAILED).with(Field.EXCEPTION, e).emit();
    } catch (Error e) {
      // Reported as failed below, but never swallowed.
      if (Exceptions.outOfMemory(e)) {
        outcome = ImportStatus.failed(runNumber, ImportException.Reason.OUT_OF_MEMORY.name(), null);
      }
      log.event(Code.IMPORT_JOB_FAILED).with(Field.EXCEPTION, e).emit();
      throw e;
    } finally {
      // The user's file and staging are gone before anyone is told the run ended.
      deleteQuietly(work, log);
      // Before the outcome is told, so a failed run has left no book when the user tries again.
      closeQuietly(newFile);
      synchronized (this) {
        if (work.equals(currentWork)) {
          currentWork = null;
        }
      }
      turn.release();
      publish(outcome);
    }
  }

  /** Off for a book this import makes: only its owner can turn it on, and it has none yet. */
  private boolean keepsFullAccountNumbers() {
    return book != null && MnyImport.keepsFullAccountNumbers(book.dsl());
  }

  private void closeQuietly(NewBookFile newFile) {
    if (newFile == null) {
      return;
    }
    try {
      newFile.close();
    } catch (RuntimeException e) {
      log.event(Code.IMPORT_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  void publish(ImportStatus next) {
    List<String> named = uidsNamed(next);
    synchronized (this) {
      status = next;
      namedAccounts = named;
    }
    notifyListeners(next);
  }

  private void notifyListeners(ImportStatus s) {
    for (Consumer<ImportStatus> l : listeners) {
      try {
        l.accept(s);
      } catch (RuntimeException e) {
        // A window that cannot be told must not stop the import.
        log.event(Code.IMPORT_PROGRESS_FAILED).with(Field.EXCEPTION, e).emit();
      }
    }
  }

  /**
   * Deletes a folder and what is in it, going on past an entry that cannot be deleted. A failure is
   * logged; what is left is swept when the service next starts. The run's result is not changed by
   * it: by then the import has committed.
   */
  private static void deleteQuietly(Path dir, Log log) {
    if (dir == null) {
      return;
    }
    List<Path> entries;
    try (Stream<Path> walk = Files.walk(dir)) {
      entries = walk.sorted(Comparator.reverseOrder()).toList();
    } catch (IOException | RuntimeException e) {
      log.event(Code.IMPORT_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      return;
    }
    for (Path p : entries) {
      try {
        // The importer's copy of the Money file is read-only, and Windows will not delete that.
        if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          p.toFile().setWritable(true);
        }
        Files.deleteIfExists(p);
      } catch (IOException | RuntimeException e) {
        log.event(Code.IMPORT_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      }
    }
  }

  /** How long {@link #close} waits for a run in progress before it interrupts it. */
  static final long CLOSE_WAIT_SECONDS = 60;

  /**
   * Stops accepting runs and waits for the one in progress to finish and clean up, so the caller
   * can close the book. After the wait the run is interrupted and waited for again.
   *
   * @throws ImportAbandonedException when the run is still going after the second wait: it is
   *     abandoned, its folder (the uploaded file and staging) is deleted as far as it can be, and
   *     the next start sweeps what is left
   */
  @Override
  public void close() {
    worker.shutdown();
    try {
      if (!worker.awaitTermination(closeWait.toNanos(), TimeUnit.NANOSECONDS)) {
        worker.shutdownNow();
        if (!worker.awaitTermination(closeWait.toNanos(), TimeUnit.NANOSECONDS)) {
          Path abandoned;
          synchronized (this) {
            abandoned = currentWork;
          }
          deleteQuietly(abandoned, log);
          log.event(Code.IMPORT_ABANDONED).emit();
          throw new ImportAbandonedException();
        }
      }
    } catch (InterruptedException e) {
      worker.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}

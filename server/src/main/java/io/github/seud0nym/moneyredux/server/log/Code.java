package io.github.seud0nym.moneyredux.server.log;

import static io.github.seud0nym.moneyredux.server.log.Field.*;

import io.github.seud0nym.moneyredux.common.log.LogCode;
import java.util.EnumSet;
import java.util.Set;

/** Every event the server can log, with the fields it requires and the fields it may also carry. */
public enum Code implements LogCode {
  SERVER_STARTED(
      "server.started", Level.INFO, EnumSet.of(MODE, PORT), EnumSet.of(VERSION, COMMIT_SHORT)),
  /**
   * Server mode has no account yet and no OIDC provider, so nobody can use it: the first account is
   * made in the browser, with the code in {@code sign-in-code.txt} in the data folder.
   */
  SERVER_FIRST_ACCOUNT_NEEDED(
      "server.first_account_needed", Level.WARN, EnumSet.noneOf(Field.class)),
  /** Someone signed in; never who. */
  SIGNED_IN("sign_in.signed_in", Level.INFO, EnumSet.noneOf(Field.class)),
  SIGNED_OUT("sign_in.signed_out", Level.INFO, EnumSet.noneOf(Field.class)),
  /** A wrong name, password or first-account code: the client's consecutive failures so far. */
  SIGN_IN_FAILED("sign_in.failed", Level.WARN, EnumSet.of(FAILURES)),
  /** A sign-in was refused unheard: the client, or every client, must wait. */
  SIGN_IN_THROTTLED("sign_in.throttled", Level.WARN, EnumSet.of(SECONDS)),
  /**
   * A sign-in through the OIDC provider did not succeed: the reason, and the HTTP status if it was
   * the provider's answer that ended it. Never who, nor anything the provider sent.
   */
  SIGN_IN_OIDC_FAILED(
      "sign_in.oidc_failed", Level.WARN, EnumSet.of(OIDC_REASON), EnumSet.of(STATUS, EXCEPTION)),
  /** A later sync of the data folder succeeded: the accounts in use are now on the disk. */
  SIGN_IN_FILE_SYNCED("sign_in.file_synced", Level.INFO, EnumSet.noneOf(Field.class)),
  SIGN_IN_USER_ADDED("sign_in.user_added", Level.INFO, EnumSet.noneOf(Field.class)),
  SIGN_IN_USER_REMOVED("sign_in.user_removed", Level.INFO, EnumSet.noneOf(Field.class)),
  SIGN_IN_PASSWORD_CHANGED("sign_in.password_changed", Level.INFO, EnumSet.noneOf(Field.class)),
  /**
   * The accounts file, or a file with a code for the operator, could not be read, written or
   * deleted. At start the server then stops: a damaged accounts file is never taken for no
   * accounts.
   */
  SIGN_IN_FILE_FAILED("sign_in.file_failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  /** The new accounts file is in use, but a power cut could still bring the old one back. */
  SIGN_IN_FILE_NOT_SYNCED("sign_in.file_not_synced", Level.WARN, EnumSet.of(EXCEPTION)),
  /** A window's connection could not be closed as its session ended; it is sent nothing more. */
  SIGN_IN_SOCKET_CLOSE_FAILED("sign_in.socket_close_failed", Level.WARN, EnumSet.of(EXCEPTION)),
  /** Server mode: another app, in either mode, runs on the data folder; this start ended. */
  SERVER_DATA_DIR_IN_USE("server.data_dir_in_use", Level.ERROR, EnumSet.noneOf(Field.class)),
  /**
   * Server mode with {@code allow-shared-data-dir}: group or others may write to the data folder.
   */
  SERVER_DATA_DIR_SHARED("server.data_dir_shared", Level.WARN, EnumSet.noneOf(Field.class)),
  /**
   * Server mode with {@code allow-plain-secrets}: passwords and keys may cross the network in clear
   * (docs/schema-design.md D18.5).
   */
  SERVER_PLAIN_SECRETS_ALLOWED(
      "server.plain_secrets_allowed", Level.WARN, EnumSet.noneOf(Field.class)),
  /**
   * Server mode: group or others can read the machine key file ({@code book-key-file}). Not
   * refused: Docker and Kubernetes mount secrets readable by all, with one user in the container.
   */
  SERVER_BOOK_KEY_FILE_READABLE(
      "server.book_key_file_readable", Level.WARN, EnumSet.noneOf(Field.class)),
  /**
   * Server mode: how many lines of the machine key file, blank ones apart, are no machine key. The
   * keys on the others are used.
   */
  SERVER_BOOK_KEY_FILE_LINES_INVALID(
      "server.book_key_file_lines_invalid", Level.WARN, EnumSet.of(BOOK_KEY_REASON, COUNT)),
  /**
   * The owner-only {@code crash/} folder in the data folder could not be made (D18.7). Logged, not
   * refused, but a crash file may then land where others can read it: fix or remove {@code crash}.
   */
  SERVER_CRASH_DIR_UNUSABLE("server.crash_dir_unusable", Level.WARN, EnumSet.of(EXCEPTION)),
  SERVER_STOPPED("server.stopped", Level.INFO, EnumSet.noneOf(Field.class)),
  SERVER_START_FAILED("server.start_failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  /**
   * Something failed on a thread where nothing waits for the result, such as one of the file
   * dialog's. Java itself would print it with its message, which can hold a path.
   */
  SERVER_THREAD_FAILED("server.thread_failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  /** The first screen's queries could not be prepared at start; the server carries on. */
  SERVER_WARM_UP_FAILED("server.warm_up_failed", Level.WARN, EnumSet.of(EXCEPTION)),
  /** {@code --version} could not read the build metadata (issue #470). */
  VERSION_FAILED("version.failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  CONFIG_INVALID("config.invalid", Level.ERROR, EnumSet.of(CONFIG_REASON), EnumSet.of(CONFIG_KEY)),
  WEB_UI_MISSING("web_ui.missing", Level.WARN, EnumSet.noneOf(Field.class)),
  SERVER_IDLE("server.idle", Level.INFO, EnumSet.noneOf(Field.class)),
  SHUTDOWN_STEP_FAILED("server.shutdown_step_failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  /**
   * Server mode could not take SIGINT or SIGTERM from the JVM (issue #166): a stop then runs the
   * shutdown in a shutdown hook, whose exit status cannot report a failed step.
   */
  SERVER_STOP_SIGNALS_UNHANDLED(
      "server.stop_signals_unhandled",
      Level.WARN,
      EnumSet.noneOf(Field.class),
      EnumSet.of(EXCEPTION)),
  STANDALONE_FAILED(
      "standalone.failed", Level.ERROR, EnumSet.of(STANDALONE_REASON), EnumSet.of(EXCEPTION)),
  /** The window telling the user why a launch failed could not be shown (issue #217). */
  FAILURE_NOTICE_FAILED(
      "standalone.notice_failed", Level.WARN, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  INSTANCE_REUSED("standalone.instance_reused", Level.INFO, EnumSet.noneOf(Field.class)),
  WINDOW_OPENED("window.opened", Level.INFO, EnumSet.of(BROWSER)),
  WINDOW_OPEN_FAILED("window.open_failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  /** A launch brought the open window forward instead of opening another (issue #541). */
  WINDOW_BROUGHT_FORWARD("window.brought_forward", Level.INFO, EnumSet.noneOf(Field.class)),
  /** A window is connected but could not be brought forward, so the launch opens another. */
  WINDOW_NOT_BROUGHT_FORWARD(
      "window.not_brought_forward", Level.WARN, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  /** The window could not be put under the app's taskbar icon; it works under one of its own. */
  WINDOW_LABEL_FAILED("window.label_failed", Level.WARN, EnumSet.of(EXCEPTION)),
  /** Standalone: the system's file dialog could not be shown, or failed. */
  FILE_DIALOG_FAILED("window.file_dialog_failed", Level.WARN, EnumSet.of(EXCEPTION)),
  /**
   * The list of books ({@code books.json}) could not be read, or written. One that cannot be read
   * or made stops the start; after another failed write the app goes on, and writes it again with
   * the next change.
   */
  BOOKS_FILE_FAILED(
      "books.file_failed", Level.ERROR, EnumSet.of(BOOK_LIST_REASON), EnumSet.of(EXCEPTION)),
  /** The new list of books is in use, but a power cut could still bring the old one back. */
  BOOKS_FILE_NOT_SYNCED("books.file_not_synced", Level.WARN, EnumSet.of(EXCEPTION)),
  /** The list of books was missing and made again from the books found: how many. */
  BOOKS_LIST_REMADE("books.list_remade", Level.WARN, EnumSet.of(COUNT)),
  /**
   * Server mode: nobody may open this many books, as after the list was lost. Someone signed in
   * types the code in {@code books-code.txt} in the data folder.
   */
  BOOKS_NOBODY("books.nobody", Level.WARN, EnumSet.of(COUNT)),
  /** Someone was put on a book's list, or on those of the books that had nobody; never who. */
  BOOKS_PERSON_ADDED("books.person_added", Level.INFO, EnumSet.noneOf(Field.class)),
  BOOKS_PERSON_REMOVED("books.person_removed", Level.INFO, EnumSet.noneOf(Field.class)),
  /** The user deleted a book, and all of its files that go with it are gone. */
  BOOKS_DELETED("books.deleted", Level.INFO, EnumSet.noneOf(Field.class)),
  /**
   * A book that the user deleted is off the list, but some of its files could not be deleted, or
   * that it is done not be noted, which is logged on its own: the next start tries again.
   */
  BOOKS_DELETION_PENDING("books.deletion_pending", Level.WARN, EnumSet.noneOf(Field.class)),
  /** At start: this many deletions that had not finished were. */
  BOOKS_DELETIONS_FINISHED("books.deletions_finished", Level.WARN, EnumSet.of(COUNT)),
  /** Standalone: the user took a book off the list; its files stay. */
  BOOKS_FORGOTTEN("books.forgotten", Level.INFO, EnumSet.noneOf(Field.class)),
  /** Standalone: the user added a book to the list by choosing its file. */
  BOOKS_FILE_ADDED("books.file_added", Level.INFO, EnumSet.noneOf(Field.class)),
  /** Standalone: the user chose the file of a book that was missing. */
  BOOKS_FOUND("books.found", Level.INFO, EnumSet.noneOf(Field.class)),
  /** The connection of a window whose user may not open its book could not be closed. */
  BOOKS_SOCKET_CLOSE_FAILED("books.socket_close_failed", Level.WARN, EnumSet.of(EXCEPTION)),
  /**
   * At start: what this many setups of a further book left, as they did not finish, was deleted.
   */
  BOOKS_UNFINISHED_DELETED("books.unfinished_deleted", Level.WARN, EnumSet.of(COUNT)),
  /**
   * A book's name could not be read for the list of books: once for each. The list keeps the name
   * it had, or has none until the book is opened.
   */
  BOOKS_NAME_NOT_READ(
      "books.name_not_read", Level.WARN, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  BOOK_CREATED("book.created", Level.INFO, EnumSet.noneOf(Field.class)),
  BOOK_OPENED("book.opened", Level.INFO, EnumSet.noneOf(Field.class)),
  BOOK_MIGRATED("book.migrated", Level.INFO, EnumSet.of(MIGRATIONS)),
  BOOK_CLOSED("book.closed", Level.INFO, EnumSet.noneOf(Field.class)),
  BOOK_FAILED("book.failed", Level.ERROR, EnumSet.of(BOOK_REASON, EXCEPTION)),
  /**
   * The configured book's folder can be written to by group or others, or its file can be read by
   * them. Logged, not refused (docs/architecture.md, Book files).
   */
  BOOK_LOCATION_SHARED("book.location_shared", Level.WARN, EnumSet.noneOf(Field.class)),
  /**
   * A book could not be unlocked: a password or key that does not unwrap the data key, a key file
   * that is missing or not valid, or a malformed recovery key (D18.2, D18.3). The reason only.
   */
  BOOK_UNLOCK_FAILED(
      "book.unlock_failed", Level.WARN, EnumSet.of(BOOK_KEY_REASON), EnumSet.of(EXCEPTION)),
  /** The book was unlocked: opened with its data key, migrated, and given its user (D18.4). */
  BOOK_UNLOCKED("book.unlocked", Level.INFO, EnumSet.noneOf(Field.class)),
  /** The book was locked: closed, and its data key zeroed (D18.4). */
  BOOK_LOCKED("book.locked", Level.INFO, EnumSet.noneOf(Field.class)),
  /**
   * Follows each {@code book.unlock_failed} that counts against the client (a wrong password or
   * recovery key): the client's consecutive failures so far (D18.8).
   */
  BOOK_UNLOCK_FAILURES("book.unlock_failures", Level.WARN, EnumSet.of(FAILURES)),
  /** An unlock was refused unheard: the client, or every client, must wait (D18.8). */
  BOOK_UNLOCK_THROTTLED("book.unlock_throttled", Level.WARN, EnumSet.of(SECONDS)),
  /**
   * The book's key file could not be written (the one before it, if any, is unchanged), or it was
   * written but the folder's fsync failed: the reason says which.
   */
  BOOK_KEY_FILE_FAILED(
      "book.key_file_failed", Level.ERROR, EnumSet.of(BOOK_KEY_REASON), EnumSet.of(EXCEPTION)),
  /** A plain book was encrypted: copied, verified and swapped in (D18.6). */
  BOOK_ENCRYPTED("book.encrypted", Level.INFO, EnumSet.noneOf(Field.class)),
  /** An encrypted book's encryption was removed, and its key file deleted (D18.6). */
  BOOK_DECRYPTED("book.decrypted", Level.INFO, EnumSet.noneOf(Field.class)),
  /** The book was re-encrypted under a new data key: a new recovery key (D18.6). */
  BOOK_KEY_ROTATED("book.key_rotated", Level.INFO, EnumSet.noneOf(Field.class)),
  /** The book password's wrap was replaced in the key file; the book was not touched (D18.6). */
  BOOK_PASSWORD_CHANGED("book.password_changed", Level.INFO, EnumSet.noneOf(Field.class)),
  /** A machine key was made, with its own wrap in the key file (D18.5), replacing any before it. */
  BOOK_MACHINE_KEY_MADE("book.machine_key_made", Level.INFO, EnumSet.noneOf(Field.class)),
  /** The machine key's wrap was removed from the key file: that key no longer unlocks the book. */
  BOOK_MACHINE_KEY_REVOKED("book.machine_key_revoked", Level.INFO, EnumSet.noneOf(Field.class)),
  /** Server mode: someone's sign-in password now unlocks the book too; never whose. */
  BOOK_SIGN_IN_UNLOCK_ON("book.sign_in_unlock_on", Level.INFO, EnumSet.noneOf(Field.class)),
  /** Server mode: a sign-in password no longer unlocks the book, or its account was removed. */
  BOOK_SIGN_IN_UNLOCK_OFF("book.sign_in_unlock_off", Level.INFO, EnumSet.noneOf(Field.class)),
  /**
   * Server mode: someone signed in, but the book their password unlocks could not be served, so it
   * stays locked. By type only; a wrap that does not open the book is {@code book.unlock_failed}.
   */
  BOOK_SIGN_IN_UNLOCK_FAILED("book.sign_in_unlock_failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  /**
   * Encrypting, removing encryption or rotating failed, at the step the reason names (D18.6). Up to
   * the book's rename the old book is in use, unchanged.
   */
  BOOK_REKEY_FAILED(
      "book.rekey_failed", Level.ERROR, EnumSet.of(REKEY_REASON), EnumSet.of(EXCEPTION)),
  /** A full backup of the book was made (D13). */
  BOOK_BACKED_UP("book.backed_up", Level.INFO, EnumSet.noneOf(Field.class)),
  /** A portable export of the book was made (D13). */
  BOOK_EXPORTED("book.exported", Level.INFO, EnumSet.noneOf(Field.class)),
  /** A backup or an export could not be made; no file is left. */
  BOOK_BACKUP_FAILED(
      "book.backup_failed", Level.ERROR, EnumSet.of(BACKUP_REASON), EnumSet.of(EXCEPTION)),
  /** The book in a backup or an export was checked and put in place (D13). */
  BOOK_RESTORED("book.restored", Level.INFO, EnumSet.noneOf(Field.class)),
  /**
   * The book a restore took the place of was kept beside the new one, with its key file (D13): the
   * open one until the next such restore, a locked one for good.
   */
  BOOK_KEPT("book.kept", Level.INFO, EnumSet.noneOf(Field.class)),
  /** The open books that earlier restores replaced, and kept until this one, were deleted (D13). */
  BOOK_KEPT_DELETED("book.kept_deleted", Level.INFO, EnumSet.of(COUNT)),
  /**
   * A backup or an export was not restored, for the reason given; the live book, if any, was not
   * touched.
   */
  BOOK_RESTORE_FAILED(
      "book.restore_failed", Level.WARN, EnumSet.of(BACKUP_REASON), EnumSet.of(EXCEPTION)),
  /**
   * What a re-key left, interrupted by a crash or unable to clean up or finish, was cleaned up or
   * finished: at start, or later when it was tried again (D18.6).
   */
  BOOK_REKEY_RECOVERED("book.rekey_recovered", Level.WARN, EnumSet.of(REKEY_RECOVERY)),
  /**
   * A key file that does not belong to the book, found at start or when another was to take its
   * name, was renamed to {@code <book>.keys.unused}, never deleted (D18.6).
   */
  BOOK_KEY_FILE_UNUSED("book.key_file_unused", Level.WARN, EnumSet.noneOf(Field.class)),
  /** A key file's temporary copy, left by a write that did not finish, was deleted at start. */
  BOOK_KEY_FILE_LEFTOVER_DELETED(
      "book.key_file_leftover_deleted", Level.WARN, EnumSet.noneOf(Field.class)),
  /**
   * A temporary file from creating a book, a re-key's copy, or a key file's leftover temporary copy
   * could not be deleted.
   */
  BOOK_CLEANUP_FAILED(
      "book.cleanup_failed", Level.WARN, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  /**
   * The mark that a book's recovery key is still to be confirmed could not be written or deleted
   * (D18.10): the notice about it may be missing, or stay, after the next start.
   */
  BOOK_RECOVERY_MARK_FAILED(
      "book.recovery_mark_failed", Level.WARN, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  /** Argon2Timing started: the parameters, the machine as the JVM sees it, and the run count. */
  BOOK_ARGON2_TIMING_STARTED(
      "book.argon2_timing_started",
      Level.INFO,
      EnumSet.of(MEMORY_KIB, ITERATIONS, PARALLELISM, CORES, HEAP_MIB, COUNT)),
  /** One timed Argon2id derivation; run 1 is the first in a fresh JVM. */
  BOOK_ARGON2_TIMED("book.argon2_timed", Level.INFO, EnumSet.of(RUN, MS)),
  /**
   * Argon2Timing's result: the first derivation against D18.2's bar of about 1 s, and the median of
   * the rest when there are any.
   */
  BOOK_ARGON2_TIMING_RESULT(
      "book.argon2_timing_result",
      Level.INFO,
      EnumSet.of(COLD_MS, TIMING_VERDICT),
      EnumSet.of(WARM_MS)),
  /** Argon2Timing could not finish, for example for want of heap. */
  BOOK_ARGON2_TIMING_FAILED(
      "book.argon2_timing_failed", Level.ERROR, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  /** Argon2Timing was given an argument it does not take: at most one, a run count up to COUNT. */
  BOOK_ARGON2_TIMING_USAGE("book.argon2_timing_usage", Level.ERROR, EnumSet.of(COUNT)),
  /** Occurrences of bills marked to be entered automatically were entered: how many. */
  BILL_AUTO_ENTERED("bill.auto_entered", Level.INFO, EnumSet.of(COUNT)),
  /** A bill could not be entered automatically, and stays listed as overdue: the code says why. */
  BILL_AUTO_ENTER_REFUSED("bill.auto_enter_refused", Level.WARN, EnumSet.of(ERROR_CODE)),
  /** Entering a bill automatically, or finding those due, failed; the request carries on. */
  BILL_AUTO_ENTER_FAILED("bill.auto_enter_failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  IMPORT_STARTED("import.started", Level.INFO, EnumSet.noneOf(Field.class)),
  IMPORT_COUNTED("import.counted", Level.INFO, EnumSet.of(IMPORT_COUNT, COUNT)),
  IMPORT_CHECK_FAILED(
      "import.check_failed", Level.ERROR, EnumSet.of(COUNT), EnumSet.of(CHECK, MNY_ID)),
  IMPORT_SYNCED("import.synced", Level.INFO, EnumSet.of(TABLE, SYNC_ACTION, COUNT)),
  /** A book with no Money file identity took the re-imported file's (issue #109). */
  IMPORT_IDENTITY_ADOPTED("import.identity_adopted", Level.INFO, EnumSet.noneOf(Field.class)),
  IMPORT_DONE("import.done", Level.INFO, EnumSet.of(IMPORT_RUN, MS)),
  IMPORT_FAILED(
      "import.failed",
      Level.ERROR,
      EnumSet.of(IMPORT_REASON),
      EnumSet.of(EXCEPTION, COUNT, MNY_ID)),
  /** The importer's extract step ended without a staging file; its own log has the reason. */
  IMPORT_EXTRACT_FAILED("import.extract_failed", Level.ERROR, EnumSet.of(EXTRACT_KIND)),
  /** An import run failed for a reason not named by the importer or the import itself. */
  IMPORT_JOB_FAILED("import.job_failed", Level.ERROR, EnumSet.of(EXCEPTION)),
  /** An import's temporary folder could not be deleted. */
  IMPORT_CLEANUP_FAILED(
      "import.cleanup_failed", Level.ERROR, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  /** A run was still going when the service closed at shutdown; it was abandoned. */
  IMPORT_ABANDONED("import.abandoned", Level.ERROR, EnumSet.noneOf(Field.class)),
  /** A progress message could not be sent to a window. */
  IMPORT_PROGRESS_FAILED(
      "import.progress_failed", Level.WARN, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  /** A data change message could not be sent to a window, which is dropped. */
  CHANGE_BROADCAST_FAILED(
      "change.broadcast_failed", Level.WARN, EnumSet.noneOf(Field.class), EnumSet.of(EXCEPTION)),
  REQUEST_FAILED(
      "request.failed", Level.ERROR, EnumSet.of(STATUS, ERROR_CODE), EnumSet.of(EXCEPTION));

  private final String id;
  private final Level level;
  private final Set<Field> required;
  private final Set<Field> allowed;

  Code(String id, Level level, Set<Field> required) {
    this(id, level, required, EnumSet.noneOf(Field.class));
  }

  Code(String id, Level level, Set<Field> required, Set<Field> optional) {
    this.id = id;
    this.level = level;
    this.required = required;
    EnumSet<Field> all = EnumSet.noneOf(Field.class);
    all.addAll(required);
    all.addAll(optional);
    this.allowed = all;
  }

  @Override
  public String id() {
    return id;
  }

  @Override
  public Level level() {
    return level;
  }

  @Override
  public Set<Field> required() {
    return required;
  }

  @Override
  public Set<Field> allowed() {
    return allowed;
  }
}

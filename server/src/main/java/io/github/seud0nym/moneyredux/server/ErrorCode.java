package io.github.seud0nym.moneyredux.server;

/**
 * Error codes the API returns. The web UI turns a code and its parameters into text through
 * react-i18next; the server never sends an English sentence.
 */
public enum ErrorCode {
  BAD_REQUEST,
  /**
   * Standalone: the request did not carry this launch's token cookie. Server mode: it carried no
   * session that is still valid, or came from a window of an earlier sign-in in the same browser.
   * Nothing was done; sign in. HTTP 401.
   */
  UNAUTHORIZED,
  /**
   * The {@code Host} header is not one this server answers to: standalone, its loopback address and
   * port; server mode, an IP literal, a local-only name or a listed one.
   */
  HOST_NOT_ALLOWED,
  /** Server mode: the client's address is outside the allowed networks, or cannot be known. */
  CLIENT_NOT_ALLOWED,
  /** Server mode: a forwarded request from a proxy that is not among the trusted proxies. */
  PROXY_NOT_TRUSTED,
  /**
   * Server mode: a request that changes data, or a WebSocket upgrade, sent from a page on another
   * origin.
   */
  ORIGIN_NOT_ALLOWED,
  /**
   * A write from a web app built from another version than this server's, such as a tab open since
   * before an upgrade. Nothing was written; reload the page. HTTP 409.
   */
  WEB_APP_OUTDATED,
  /** Standalone: the launch code is unknown, already used or expired. */
  LAUNCH_CODE_INVALID,
  /** Standalone: the server is shutting down and cannot take another window; launch again. */
  SHUTTING_DOWN,
  NOT_FOUND,
  /**
   * A request that needs a book named none ({@link Books#HEADER}), and there is not exactly one
   * that whoever is signed in may open. HTTP 400.
   */
  BOOK_NOT_NAMED,
  /** The book named is in the list, but the app does not have it open. HTTP 423. */
  BOOK_CLOSED,
  /**
   * Standalone: the book could not be opened, and the one that was open still is. Parameter {@code
   * problem}: {@code MISSING}, {@code IN_USE} or {@code UNREADABLE}, as in the list. HTTP 409.
   */
  BOOK_OPEN_FAILED,
  /** Standalone: the system's file dialog is open already, and has no answer yet. HTTP 409. */
  FILE_DIALOG_OPEN,
  /**
   * Standalone: the file or folder chosen is not known (any more), is not of the kind needed, or
   * was used already: it is to be chosen again. HTTP 409.
   */
  FILE_CHOICE_GONE,
  /** Standalone: the file chosen is no book, or one that is damaged. HTTP 409. */
  BOOK_FILE_NOT_A_BOOK,
  /**
   * Standalone: the file chosen may be an encrypted book, but its key file is not beside it, so
   * only its recovery key could unlock it. HTTP 409.
   */
  BOOK_FILE_NO_KEYS,
  /** Standalone: another app has the book chosen open. HTTP 409. */
  BOOK_FILE_IN_USE,
  /** Standalone: the file chosen could not be read or opened; the log says why. HTTP 409. */
  BOOK_FILE_UNREADABLE,
  /** Standalone: the file chosen for a missing book is another book of the list. HTTP 409. */
  BOOK_FILE_LISTED,
  /**
   * Standalone: the file or folder chosen is one that the app, or uninstalling it, may delete, or
   * the folder is in the data folder. HTTP 409.
   */
  PLACE_RESERVED,
  /** Standalone: nothing can be written in the folder chosen. HTTP 409. */
  FOLDER_NOT_WRITABLE,
  /** Import: one into another book is running, and only one runs at a time. HTTP 409. */
  IMPORT_ELSEWHERE,
  /**
   * Forecast, spending and portfolio: the book has no base currency, as a new book has not until it
   * is named or filled by an import, so there is nothing to add up. HTTP 409.
   */
  NO_BASE_CURRENCY,
  /** Bills: the schedule has no occurrence left to enter or skip. */
  BILL_ENDED,
  /** Bills: the occurrence named is not the schedule's next one (already entered or skipped). */
  BILL_NOT_DUE,
  /**
   * Bills: what entering the occurrence would write is not what the request's version names: it has
   * changed since the bill was read, by an edit or a re-import. Nothing was written. HTTP 409.
   */
  BILL_CHANGED,
  /** Bills: the schedule has no account to enter the transaction in; it can only be skipped. */
  BILL_NO_ACCOUNT,
  /** Bills: the occurrence's split lines do not add up to its amount. */
  BILL_SPLITS_MISMATCH,
  /** Bills: a transfer line goes to an account in another currency. */
  BILL_TRANSFER_CURRENCY,
  /** Schedules: the schedule has ended; it is kept for history and can no longer be changed. */
  SCHEDULE_ENDED,
  /**
   * Schedules: a transaction was entered from the schedule, so it cannot be deleted; end it
   * instead.
   */
  SCHEDULE_HAS_ENTRIES,
  /**
   * Schedules: the schedule as sent has no occurrence to come (its next date is after its end date,
   * or every occurrence is done); end it instead.
   */
  SCHEDULE_NO_OCCURRENCE,
  /**
   * Schedules: {@code card_spending} or {@code loan}, which are worked out from other data, on a
   * schedule that does not have it already, or {@code loan} without its principal line.
   */
  SCHEDULE_METHOD_NOT_ALLOWED,
  /** Schedules: the date in {@code field} is not one of the schedule's coming rule dates. */
  NOT_AN_OCCURRENCE,
  /**
   * Schedules: the change on the date in {@code field} cannot be undone, as the date is before the
   * next due date or already entered. HTTP 409.
   */
  SCHEDULE_OCCURRENCE_PASSED,
  /** The change would duplicate something that must be unique, such as a category name. */
  CONFLICT,
  /** Categories: a category cannot be moved under itself or one of its subcategories. */
  MOVE_CYCLE,
  /** Categories: a category cannot be moved under a parent of the other kind. */
  MOVE_KIND_MISMATCH,
  /** Categories: the move would put the category or a subcategory below the third level. */
  MOVE_TOO_DEEP,
  /** Categories: an income category and an expense category cannot be merged. */
  MERGE_KIND_MISMATCH,
  /** Categories: merging would move a subcategory below the third level. */
  MERGE_TOO_DEEP,
  /**
   * Categories: both categories have a system role (such as loan interest), and one category holds
   * only one.
   */
  MERGE_ROLE_CONFLICT,
  /** A request body that is not {@code application/json}. */
  UNSUPPORTED_MEDIA_TYPE,
  /** A valuation adjustment for an account that is not value-only (decision D5). */
  NOT_VALUE_ONLY,
  /** A transaction's split lines do not add up to its amount. */
  SPLITS_DO_NOT_SUM,
  /** The uid in {@code field} names no row of the kind the field needs. */
  UNKNOWN_REFERENCE,
  /**
   * A transfer line names its own transaction's account, or a transaction would move to the account
   * at the other side of one of its transfers.
   */
  TRANSFER_SAME_ACCOUNT,
  /**
   * A transfer's other amount is missing (the currencies differ), does not match (the currencies
   * are the same), or has the same sign as the line.
   */
  TRANSFER_AMOUNT,
  /** A transfer line on a transaction that cannot hold one (an opening balance or valuation). */
  TRANSFER_NOT_ALLOWED,
  /**
   * The change would delete, move, void or unpair a transfer whose other side is one line of a
   * split transaction: edit it from that transaction.
   */
  TRANSFER_IN_SPLIT,
  /**
   * Moving a transaction: it is an opening balance or a valuation, which belongs to its account.
   * HTTP 409.
   */
  TXN_MOVE_KIND,
  /**
   * Moving a transaction: the account it is in, or the one it would go to, is an investment account
   * or is kept by valuation. HTTP 409.
   */
  TXN_MOVE_ACCOUNT,
  /** Moving a transaction: the account it would go to is closed. HTTP 409. */
  TXN_MOVE_CLOSED,
  /** Moving a transaction: the account it would go to is in another currency. HTTP 409. */
  TXN_MOVE_CURRENCY,
  /**
   * Copying a transaction: the account the copy would go to is an investment account or is kept by
   * valuation. HTTP 409.
   */
  TXN_COPY_ACCOUNT,
  /** Copying a transaction: the account the copy would go to is closed. HTTP 409. */
  TXN_COPY_CLOSED,
  /**
   * An investment activity, or a transaction holding one's cash, cannot be changed here. Nor can a
   * short sale or a transfer of shares as an investment transaction: they only come from Money.
   */
  INVESTMENT_TXN,
  /**
   * Investment transactions: the account is not an investment account, or is kept by valuation, so
   * it holds no securities. HTTP 409.
   */
  NOT_INVESTMENT_ACCOUNT,
  /** Investment transactions: the total is not quantity x price with the commission. */
  INVESTMENT_TOTAL_MISMATCH,
  /** Investment transactions: the account named for the cash is in another currency. */
  INVESTMENT_CASH_CURRENCY,
  /**
   * Investment transactions: the change would leave fewer than no units held at the end of a day,
   * such as a sale of more than is held or the removal of a purchase sold since. HTTP 409.
   */
  HOLDING_TOO_SMALL,
  /**
   * The transaction changed after the editor read it: the version sent is not its current version.
   * Nothing was written; read it again.
   */
  STALE,
  /**
   * The uid a new transaction was sent with is already used, by a transaction this request would
   * not write (another request's, or one changed since), or by one since deleted. Nothing was
   * written. A retry of a create whose answer was lost gets this when the first request was saved
   * and the entry has changed since.
   */
  UID_IN_USE,
  /**
   * Transactions, and discarding or undoing a statement: the request would change the amount, the
   * void flag or the cleared state of a reconciled transaction, delete one or move one to another
   * account; it may be the other side of a transfer. Nothing was written. Ask the user, then send
   * the request again with {@code confirmReconciled} set to {@code confirm}, a number that stands
   * for these transactions on these statements: when they are no longer the same, the request is
   * refused again. Other parameters: {@code count}, how many such transactions there are; {@code
   * statementOn}, the dates of the finished statements they are on, which would become unfinished,
   * separated by commas; {@code accountUid}, those statements' accounts in the same order; {@code
   * withoutStatement}, how many of them are on no statement, as those that Money reconciled are.
   * HTTP 409.
   */
  TXN_RECONCILED,
  /** Statements: an investment account, or one kept by valuation, is not reconciled. HTTP 409. */
  ACCOUNT_NOT_RECONCILABLE,
  /** Statements: the account has an unfinished statement: finish or discard it first. HTTP 409. */
  STATEMENT_UNFINISHED,
  /** Statements: the statement is finished, so it can only be read or undone. HTTP 409. */
  STATEMENT_FINISHED,
  /** Statements: the difference is not zero, so the statement cannot be finished. HTTP 409. */
  STATEMENT_NOT_BALANCED,
  /** Statements: only the account's latest finished statement can be undone. HTTP 409. */
  STATEMENT_NOT_LATEST,
  /**
   * Statements: the transaction in {@code field} cannot be ticked, as it is not in the statement's
   * list: it is void, reconciled, or ticked for another statement. HTTP 409.
   */
  STATEMENT_TXN_NOT_LISTED,
  /**
   * Statements: the transaction the statement entered ({@code field}: {@code fee}, {@code interest}
   * or {@code adjustment}) has been split or made a transfer, or is ticked for another statement,
   * so it cannot be changed or deleted from the statement; change it in the register. HTTP 409.
   */
  STATEMENT_ENTRY_LOCKED,
  /** Accounts: {@code kind} cannot change once the account exists. */
  ACCOUNT_KIND_FIXED,
  /**
   * Accounts: {@code currencyCode} cannot change on an account imported from Money, or once a
   * transaction, a statement or a schedule refers to the account.
   */
  ACCOUNT_CURRENCY_LOCKED,
  /**
   * Transactions, schedules and valuations: an amount was entered in a currency (the {@code field}
   * named) that its account is no longer in; parameter {@code currency} is the one it is in now.
   * Nothing was written. HTTP 409.
   */
  ACCOUNT_CURRENCY_CHANGED,
  /**
   * Accounts: the field in {@code field} does not apply to this kind of account ({@code kind}),
   * such as a credit limit on a bank account.
   */
  ACCOUNT_FIELD_NOT_ALLOWED,
  /** Accounts: {@code closedOn} is before {@code openedOn}. */
  ACCOUNT_CLOSED_BEFORE_OPENED,
  /** Accounts: the related account is the account itself. */
  ACCOUNT_RELATED_SELF,
  /**
   * Securities: {@code currencyCode} cannot change once the security has a price or a transaction.
   */
  SECURITY_CURRENCY_LOCKED,
  /**
   * Securities, and investment transactions: a price was entered in a currency (the {@code field}
   * named) that the security is not in, or no longer; parameter {@code currency} is the one it is
   * in now. Nothing was written. HTTP 409.
   */
  SECURITY_CURRENCY_CHANGED,
  /**
   * Securities: the security has a price, a split, a transaction or a lot, so it cannot be deleted;
   * hide or close it instead.
   */
  SECURITY_IN_USE,
  /**
   * Import, and naming a new book: the details of a new book (base currency, name) were sent, but
   * the book has been made already. Nothing ran.
   */
  BOOK_EXISTS,
  /**
   * A book route while the book is not open: it is locked, being re-keyed, or not made yet
   * (docs/schema-design.md D18.4). HTTP 423.
   */
  BOOK_LOCKED,
  /**
   * A route that needs the book, while the file at its place is damaged or no book at all: only a
   * restore, which sets that file aside, helps (D13). HTTP 423.
   */
  BOOK_DAMAGED,
  /** Unlock, or show the recovery key: the password or the recovery key is wrong. HTTP 401. */
  UNLOCK_FAILED,
  /** Sign-in: the name or the password is wrong; which one is not said. HTTP 401. */
  SIGN_IN_FAILED,
  /**
   * Sign-in: the code for the first account is not the one in the server's data folder. HTTP 403.
   */
  SIGN_IN_CODE_WRONG,
  /** Sign-in: the first account has been made already; sign in with an account. HTTP 409. */
  SIGN_IN_ACCOUNT_EXISTS,
  /** Accounts to sign in with: the name is blank, too long, reserved or has hidden characters. */
  USER_NAME_INVALID,
  /** Accounts to sign in with: the name is taken, whatever its case. HTTP 409. */
  USER_EXISTS,
  /**
   * Accounts to sign in with, and a book's people: the one shown has been removed since, or
   * replaced by another with its name. Nothing was changed; read the list again. HTTP 409.
   */
  USER_GONE,
  /** Accounts to sign in with: the last one cannot be removed. HTTP 409. */
  LAST_USER,
  /**
   * Accounts to sign in with: nobody else may open one of this account's books, so it cannot be
   * removed. Share the book first, or delete it. HTTP 409.
   */
  USER_LAST_ON_BOOK,
  /**
   * Deleting a book: someone else may open it too. Take them off its list first, or yourself. HTTP
   * 409.
   */
  BOOK_SHARED,
  /** Deleting a book: the name typed is not the book's. HTTP 400. */
  BOOK_NAME_WRONG,
  /**
   * Deleting a book: its file is a symbolic link, which the app does not follow, so the book itself
   * would stay. Nothing is deleted. HTTP 409.
   */
  BOOK_IS_LINK,
  /**
   * Deleting a book: it is off the list for good, but some of its files could not be deleted. The
   * next start tries again; the log says why. HTTP 500.
   */
  BOOK_DELETE_PENDING,
  /** A book's people: the last one cannot be taken off it. HTTP 409. */
  BOOK_LAST_PERSON,
  /**
   * The code for books that nobody may open is not the one in the server's data folder. HTTP 403.
   */
  BOOKS_CODE_WRONG,
  /** Every book has someone who may open it, so there is no code. HTTP 409. */
  BOOKS_CODE_NOT_NEEDED,
  /**
   * Accounts to sign in with: this needs the caller's own password typed again, and they have none
   * here, as they signed in through the OIDC provider. HTTP 409.
   */
  NO_SIGN_IN_PASSWORD,
  /**
   * OIDC sign-in: it was not finished, took too long, was begun in another browser, or the
   * provider's answer did not pass the checks; the log says which. Start again.
   */
  OIDC_SIGN_IN_FAILED,
  /** OIDC sign-in: the provider knows this person, but {@code oidc-allowed-users} does not. */
  OIDC_USER_NOT_ALLOWED,
  /**
   * OIDC sign-in: the provider could not be reached, or does not describe itself as it must; the
   * log says which. HTTP 502.
   */
  OIDC_UNAVAILABLE,
  /**
   * Too many failed unlocks or sign-ins: parameter {@code retryAfterSeconds} only (D18.8). HTTP
   * 429.
   */
  UNLOCK_THROTTLED,
  /**
   * Server mode: a route that carries a password or a key, from a client that is not loopback
   * (D18.5). HTTP 403.
   */
  SECRET_NEEDS_TLS,
  /** The book is encrypted but has no key file: unlock with the recovery key. HTTP 409. */
  BOOK_KEY_FILE_MISSING,
  /**
   * The key file cannot be read, or belongs to another book (or the book is damaged): unlock with
   * the recovery key. HTTP 409.
   */
  BOOK_KEY_FILE_INVALID,
  /** A typed recovery key is malformed: its length, a character or its checksum. HTTP 400. */
  RECOVERY_KEY_INVALID,
  /** Setup: the recovery key's last group typed back does not match. HTTP 400. */
  RECOVERY_NOT_CONFIRMED,
  /**
   * Setup, encrypt or replace the recovery key: the recovery key confirmed is not the latest one
   * made. Another window started the same change since, so this key was not used. HTTP 409.
   */
  RECOVERY_KEY_SUPERSEDED,
  /**
   * Claiming the recovery key of a book an import made: the claim token is not this book's, or it
   * is void, because the key was confirmed or the book was locked since. *Show recovery key* still
   * shows it. HTTP 409.
   */
  RECOVERY_CLAIM_INVALID,
  /**
   * Setup, encrypt, replace or confirm the recovery key: the recovery key was not made or shown
   * first, or the server restarted (or the book was locked) since. HTTP 409.
   */
  SETUP_NOT_STARTED,
  /** There is no book yet: set one up first. HTTP 409. */
  NO_BOOK,
  /**
   * The book is not encrypted, so it cannot be locked, has no recovery key or password to change,
   * and its encryption cannot be removed. HTTP 409.
   */
  BOOK_NOT_ENCRYPTED,
  /** Encrypt this book: it is encrypted already. HTTP 409. */
  BOOK_ENCRYPTED,
  /**
   * Encrypting the book, removing its encryption or replacing its key failed; the old book is in
   * use, unchanged (docs/schema-design.md D18.6). HTTP 500.
   */
  BOOK_REKEY_FAILED,
  /**
   * As {@code BOOK_REKEY_FAILED}, for an encrypted book, but an unencrypted copy of it could not be
   * deleted and is still beside it: deleting it is tried again before the next change of key, when
   * the book is locked or closed, and at the next start. The book is locked if it could not be
   * opened again. HTTP 500.
   */
  BOOK_REKEY_PLAIN_COPY_LEFT,
  /**
   * Encrypting the book, removing its encryption or replacing its key is done and the book is open,
   * but its key file is not in place, or not yet gone: the next start finishes it. HTTP 500.
   */
  BOOK_REKEY_KEY_FILE_PENDING,
  /** The book could not be backed up; the log says why. HTTP 500. */
  BACKUP_FAILED,
  /** The backup would be larger than a restore accepts, so none is made. HTTP 409. */
  BACKUP_TOO_LARGE,
  /**
   * Backup: the encrypted book was opened with its recovery key, so nothing shows that its key
   * file, and so its password, belongs to it. HTTP 409.
   */
  BACKUP_PASSWORD_UNCHECKED,
  /**
   * Backup, and restore over the open book, in server mode: the open book is encrypted and its
   * password was not sent. HTTP 400.
   */
  BOOK_PASSWORD_NEEDED,
  /**
   * Restore over the open book: what was sent as that book's password is not it. ({@code
   * UNLOCK_FAILED} is about the book in the backup.) HTTP 401.
   */
  BOOK_PASSWORD_WRONG,
  /** Restore: the backup password does not open the backup. HTTP 401. */
  BACKUP_PASSWORD_WRONG,
  /** Restore: the file is not a backup of ours, or it is damaged. HTTP 400. */
  BACKUP_INVALID,
  /** Restore: a later version of the app made the backup. HTTP 400. */
  BACKUP_TOO_NEW,
  /**
   * Restore: the backup holds an encrypted book, so the book's password or recovery key is needed
   * as well as the backup password. HTTP 400.
   */
  BACKUP_BOOK_SECRET_NEEDED,
  /**
   * Restore: the key file in the backup is not its book's, so the book's password cannot open it;
   * its recovery key can. HTTP 400.
   */
  BACKUP_KEY_FILE_INVALID,
  /**
   * Restore: the checked book could not be put in place, or its copy could not be written; the book
   * that was there, if any, is unchanged. HTTP 500.
   */
  RESTORE_FAILED,
  /**
   * Restore: the backup's book is in place and open, but its key file is not: the next start
   * finishes it. HTTP 500.
   */
  RESTORE_KEY_FILE_PENDING,
  /**
   * The book cannot be locked, re-keyed, set up, backed up or restored now: an import is running,
   * or requests did not finish in time. HTTP 409.
   */
  BOOK_BUSY,
  /**
   * A route that carries a secret refused its request: not JSON, a missing or unknown field, or a
   * value of the wrong kind. No detail, because the parser's message could quote the secret. HTTP
   * 400.
   */
  INVALID_REQUEST,
  INTERNAL_ERROR
}

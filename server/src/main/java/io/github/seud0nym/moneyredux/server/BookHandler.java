package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.UploadedFile;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiContentProperty;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The book's state, unlock, lock and setup, and encrypting, re-keying, removing the encryption of
 * and changing the password of the book (docs/schema-design.md D18.3, D18.4, D18.6, D18.8, D18.9);
 * and its full backup, its portable export and the restore of either (D13). These routes are served
 * in every state; every other book route waits for {@code UNLOCKED}.
 *
 * <p>The routes that carry a password or a key read their body with {@link SecretBody}: any failure
 * is 400 {@code INVALID_REQUEST} with no detail, and nothing of it is logged. In server mode they
 * are refused (403 {@code SECRET_NEEDS_TLS}) unless the client is loopback, the request came
 * through a trusted proxy that reports HTTPS, or the operator set {@code allow-plain-secrets}
 * (D18.5). Every response here is sent {@code Cache-Control: no-store}; the recovery key and the
 * machine key travel only in a {@code POST} response body, written from characters that are then
 * zeroed. In server mode, {@code BOOK_KEY_FILE_MISSING} and {@code BOOK_KEY_FILE_INVALID} reach
 * only a loopback client: any other gets 401 {@code UNLOCK_FAILED}, and the log has the reason.
 */
final class BookHandler {

  static final String STATE_PATH = "/api/book/state";
  static final String UNLOCK_PATH = "/api/book/unlock";
  static final String LOCK_PATH = "/api/book/lock";
  static final String REOPEN_PATH = "/api/book/reopen";
  static final String SETUP_KEY_PATH = "/api/book/setup/key";
  static final String SETUP_ENCRYPTED_PATH = "/api/book/setup/encrypted";
  static final String SETUP_PLAIN_PATH = "/api/book/setup/plain";
  static final String RECOVERY_KEY_PATH = "/api/book/recovery-key";
  static final String CLAIM_PATH = "/api/book/recovery-key/claim";
  static final String CONFIRM_PATH = "/api/book/recovery-key/confirm";
  static final String ENCRYPT_KEY_PATH = "/api/book/encrypt/key";
  static final String ENCRYPT_PATH = "/api/book/encrypt";
  static final String ROTATE_KEY_PATH = "/api/book/rotate/key";
  static final String ROTATE_PATH = "/api/book/rotate";
  static final String DECRYPT_PATH = "/api/book/decrypt";
  static final String PASSWORD_PATH = "/api/book/password";
  static final String MACHINE_KEY_PATH = "/api/book/machine-key";
  static final String MACHINE_KEY_REVOKE_PATH = "/api/book/machine-key/revoke";

  static final String BACKUP_PATH = "/api/book/backup";
  static final String RESTORE_PATH = "/api/book/restore";

  static final String EXPORT_PATH = "/api/book/export";

  /** The name a backup is downloaded as: never the book's own name. */
  static final String BACKUP_FILE = "money-redux-backup.age";

  /** The name an export is downloaded as. */
  static final String EXPORT_FILE = "money-redux-export.age";

  /** Every route of this handler starts with it. */
  static final String PREFIX = "/api/book/";

  /** The WebSocket message type that carries a {@link BookStatus}. */
  static final String WS_TYPE = "book";

  private static final String PASSWORD = "password";
  private static final String RECOVERY_KEY = "recoveryKey";
  private static final String CLAIM_TOKEN = "claimToken";
  private static final String LAST_GROUP = "lastGroup";
  private static final String ISSUANCE_ID = "issuanceId";
  private static final String CONFIRM_PLAIN = "confirmNotEncrypted";
  private static final String NEW_PASSWORD = "newPassword";
  private static final String MACHINE_KEY = "machineKey";

  private static final String BACKUP_PASSWORD = "backupPassword";
  private static final String EXPORT_PASSWORD = "exportPassword";
  private static final String CONFIRM_REPLACE = "confirmReplace";
  private static final String CURRENT_PASSWORD = "currentPassword";

  private BookHandler() {}

  /** Registers every route of this handler. */
  static void install(JavalinConfig cfg) {
    cfg.routes.get(STATE_PATH, route(BookHandler::state));
    cfg.routes.post(UNLOCK_PATH, route(BookHandler::unlock));
    cfg.routes.post(LOCK_PATH, route(BookHandler::lock));
    cfg.routes.post(REOPEN_PATH, route(BookHandler::reopen));
    cfg.routes.post(SETUP_KEY_PATH, route(BookHandler::setupKey));
    cfg.routes.post(SETUP_ENCRYPTED_PATH, route(BookHandler::setupEncrypted));
    cfg.routes.post(SETUP_PLAIN_PATH, route(BookHandler::setupPlain));
    cfg.routes.post(RECOVERY_KEY_PATH, route(BookHandler::recoveryKey));
    cfg.routes.post(CLAIM_PATH, route(BookHandler::claimRecoveryKey));
    cfg.routes.post(CONFIRM_PATH, route(BookHandler::confirmRecoveryKey));
    cfg.routes.post(ENCRYPT_KEY_PATH, route(BookHandler::encryptKey));
    cfg.routes.post(ENCRYPT_PATH, route(BookHandler::encrypt));
    cfg.routes.post(ROTATE_KEY_PATH, route(BookHandler::rotateKey));
    cfg.routes.post(ROTATE_PATH, route(BookHandler::rotate));
    cfg.routes.post(DECRYPT_PATH, route(BookHandler::decrypt));
    cfg.routes.post(PASSWORD_PATH, route(BookHandler::changePassword));
    cfg.routes.get(MACHINE_KEY_PATH, route(BookHandler::machineKeyState));
    cfg.routes.post(MACHINE_KEY_PATH, route(BookHandler::makeMachineKey));
    cfg.routes.post(MACHINE_KEY_REVOKE_PATH, route(BookHandler::revokeMachineKey));
    cfg.routes.post(BACKUP_PATH, route(BookHandler::backup));
    cfg.routes.post(EXPORT_PATH, route(BookHandler::export));
    cfg.routes.post(RESTORE_PATH, ServerApp.forBook(BookHandler::restore));
  }

  private static Handler route(Handler handler) {
    return masked(ServerApp.forBook(handler));
  }

  /**
   * A route whose {@code BOOK_KEY_FILE_MISSING} and {@code BOOK_KEY_FILE_INVALID} reach a client
   * that is not loopback, in server mode, as 401 {@code UNLOCK_FAILED} (D18.8): what is wrong with
   * the server's files is the operator's to know, and the log says it.
   */
  static Handler masked(Handler handler) {
    return ctx -> {
      try {
        handler.handle(ctx);
      } catch (ApiException e) {
        if ((e.code() == ErrorCode.BOOK_KEY_FILE_MISSING
                || e.code() == ErrorCode.BOOK_KEY_FILE_INVALID)
            && !exempt(ctx)) {
          throw new ApiException(401, ErrorCode.UNLOCK_FAILED, Map.of());
        }
        throw e;
      }
    };
  }

  /** What goes over the WebSocket when the state changes, and when a window connects. */
  public record BookMessage(
      String type,
      String id,
      BookState state,
      boolean encrypted,
      boolean recoveryKeyPending,
      int replacements,
      long stateNumber,
      int passwordChanges,
      boolean newBook,
      boolean plainCopyLeft) {
    static BookMessage of(String id, BookStatus status) {
      return new BookMessage(
          WS_TYPE,
          id,
          status.state(),
          status.encrypted(),
          status.recoveryKeyPending(),
          status.replacements(),
          status.stateNumber(),
          status.passwordChanges(),
          status.newBook(),
          status.plainCopyLeft());
    }
  }

  /** Request of {@code POST /api/book/unlock}: exactly one of the two. */
  public record UnlockRequest(
      @OpenApiNullable String password, @OpenApiNullable String recoveryKey) {}

  /** Request of the routes that take the book password. */
  public record PasswordRequest(String password) {}

  /** Request of {@code POST /api/book/recovery-key/claim}: the token the import answered. */
  public record ClaimRecoveryKey(String claimToken) {}

  /** Request of {@code POST /api/book/recovery-key/confirm}: the key's last group of four. */
  public record ConfirmRecoveryKey(String lastGroup) {}

  /**
   * Request of the second step of a setup, an encrypt or a rotation: the recovery key's last group
   * of four, and the issuance id that came with the key.
   */
  public record ConfirmIssuedRecoveryKey(String issuanceId, String lastGroup) {}

  /** Request of {@code POST /api/book/setup/plain}: must be true. */
  public record ConfirmPlain(boolean confirmNotEncrypted) {}

  /** Request of {@code POST /api/book/decrypt}: the password, and the risk confirmed (true). */
  public record RemoveEncryption(String password, boolean confirmNotEncrypted) {}

  /**
   * Request of {@code POST /api/book/password}: the current password or the recovery key (exactly
   * one), and the new password.
   */
  public record ChangePassword(
      @OpenApiNullable String password, @OpenApiNullable String recoveryKey, String newPassword) {}

  /**
   * Request of {@code POST /api/book/backup}: the password the backup is to be opened with, and the
   * book's own, which server mode asks for when the book is encrypted.
   */
  public record BackupRequest(String backupPassword, @OpenApiNullable String password) {}

  /**
   * Request of {@code POST /api/book/export}: the password the export is to be opened with, and the
   * book's own, as for a backup.
   */
  public record ExportRequest(String exportPassword, @OpenApiNullable String password) {}

  /** Response of {@code POST /api/book/recovery-key/claim}: in 14 groups of four, {@code -}. */
  public record NewRecoveryKey(String recoveryKey) {}

  /**
   * Response of the first step of a setup or an encrypt: the recovery key, in 14 groups of four
   * joined by {@code -}, and the id of its issuance, which the second step sends back. The id is
   * not secret.
   */
  public record IssuedRecoveryKey(String recoveryKey, String issuanceId) {}

  /**
   * Response of {@code POST /api/book/rotate/key}: the new recovery key and the id of its issuance,
   * as {@link IssuedRecoveryKey}, whether the book has a machine key that stops working once the
   * recovery key is replaced, and whether anyone's sign-in password then stops unlocking the book.
   */
  public record ReplacementRecoveryKey(
      String recoveryKey,
      String issuanceId,
      boolean machineKeyDropped,
      boolean signInUnlockDropped) {}

  /** Response of {@code POST /api/book/recovery-key}: grouped, and as 64 hex digits. */
  public record RecoveryKeyShown(String recoveryKey, String hex) {}

  /**
   * Response of {@code POST /api/book/machine-key}: the new machine key, in 14 groups of four
   * joined by {@code -}, for the file that {@code book-key-file} names. Shown once.
   */
  public record NewMachineKey(String machineKey) {}

  /** Response of {@code GET /api/book/machine-key} and of revoking it. */
  public record MachineKeyState(boolean present) {}

  /**
   * Response of {@code GET /api/book/state}: the book's id in the list, its status ({@code CLOSED}
   * if the app does not have it open), and whether this client may send a password or recovery key.
   * When it may not ({@code SECRET_NEEDS_TLS}), the screens say so instead of asking for one, so a
   * secret never crosses the network only to be refused. Signed in: this window can sign out; false
   * in standalone, which has no sign-in. Has a sign-in password: who is signed in has an account
   * here; false for someone who came through the OIDC provider.
   */
  public record BookStateView(
      String id,
      BookState state,
      boolean encrypted,
      boolean recoveryKeyPending,
      int replacements,
      long stateNumber,
      int passwordChanges,
      boolean newBook,
      boolean plainCopyLeft,
      boolean secretsAllowed,
      boolean signedIn,
      boolean hasSignInPassword) {}

  @OpenApi(
      path = STATE_PATH,
      methods = HttpMethod.GET,
      operationId = "getBookState",
      summary =
          "Whether there is a book, whether it is locked, damaged or encrypted, and whether this client may"
              + " send a password or key",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStateView.class)})
      })
  static void state(Context ctx) {
    noStore(ctx);
    ctx.appData(ServerApp.BOOKS).requireNotClosed(ctx.header(Books.HEADER), ctx);
    ServedBook book = ServerApp.book(ctx);
    BookStatus s = book.status();
    Sessions.Session session = SignIn.session(ctx.attributeMap());
    ctx.json(
        new BookStateView(
            book.id(),
            s.state(),
            s.encrypted(),
            s.recoveryKeyPending(),
            s.replacements(),
            s.stateNumber(),
            s.passwordChanges(),
            s.newBook(),
            s.plainCopyLeft(),
            safeForSecrets(ctx),
            session != null,
            session != null && session.user().hasPassword()));
  }

  @OpenApi(
      path = UNLOCK_PATH,
      methods = HttpMethod.POST,
      operationId = "unlockBook",
      summary = "Unlock the book with its password or its recovery key",
      description =
          "Exactly one of password and recoveryKey. Already unlocked: answers the state."
              + " Errors: 400 INVALID_REQUEST or RECOVERY_KEY_INVALID, 401 UNLOCK_FAILED, 403"
              + " SECRET_NEEDS_TLS, 409 NO_BOOK, BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID,"
              + " 423 BOOK_LOCKED (re-keying) or BOOK_DAMAGED, 429 UNLOCK_THROTTLED"
              + " (retryAfterSeconds).",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = UnlockRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void unlock(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD, RECOVERY_KEY))) {
      char[] password = body.string(PASSWORD);
      char[] recovery = body.string(RECOVERY_KEY);
      // A field given as anything but a string (true, say) is not absent: it is invalid.
      if ((password == null && body.has(PASSWORD))
          || (recovery == null && body.has(RECOVERY_KEY))
          || (password == null) == (recovery == null)
          || (password != null && password.length == 0)
          || (recovery != null && recovery.length == 0)) {
        throw SecretBody.invalid();
      }
      BookStatus status;
      if (password != null) {
        byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(password));
        try {
          status = holder(ctx).unlock(bytes, null, clientKey(ctx), exempt(ctx));
        } finally {
          Arrays.fill(bytes, (byte) 0);
        }
      } else {
        status = holder(ctx).unlock(null, recovery, clientKey(ctx), exempt(ctx));
      }
      ctx.json(status);
    }
  }

  @OpenApi(
      path = REOPEN_PATH,
      methods = HttpMethod.POST,
      operationId = "reopenBook",
      summary = "Open a plain book that did not reopen after a change",
      description =
          "For a book that is LOCKED and not encrypted: nothing unlocks it, so it is only opened"
              + " again. Already unlocked: answers the state. Errors: 409 NO_BOOK, 423 BOOK_LOCKED"
              + " (encrypted: unlock it instead), BOOK_DAMAGED or BOOK_CLOSED, 500 INTERNAL_ERROR"
              + " (it still does not open).",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void reopen(Context ctx) {
    noStore(ctx);
    ctx.json(holder(ctx).reopenPlain());
  }

  @OpenApi(
      path = LOCK_PATH,
      methods = HttpMethod.POST,
      operationId = "lockBook",
      summary =
          "Lock now: close the book, drop its key, and show the unlock screen in every window",
      description =
          "Only a window that may unlock again may lock: in server mode, a client that may not"
              + " send a password (SECRET_NEEDS_TLS) is refused, so it cannot leave a book it could"
              + " not open. Errors: 403 SECRET_NEEDS_TLS, 409 NO_BOOK, BOOK_NOT_ENCRYPTED or"
              + " BOOK_BUSY (an import is running, or requests did not finish within 30 seconds),"
              + " 423 BOOK_DAMAGED.",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void lock(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    ctx.json(holder(ctx).lock());
  }

  @OpenApi(
      path = SETUP_KEY_PATH,
      methods = HttpMethod.POST,
      operationId = "beginBookSetup",
      summary = "Setup, step 1: choose the book password and get the recovery key",
      description =
          "Only while there is no book. The key is shown once here; step 2 makes the book once"
              + " its last group is typed back, and takes the issuanceId answered here. A setup"
              + " begun earlier can then no longer be finished. Errors: 400 INVALID_REQUEST, 403"
              + " SECRET_NEEDS_TLS, 409 BOOK_EXISTS.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = IssuedRecoveryKey.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void setupKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD))) {
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(PASSWORD)));
      BookHolder.Issued issued;
      try {
        issued = holder(ctx).beginEncryptedSetup(bytes);
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      writeIssued(ctx, issued, "");
    }
  }

  @OpenApi(
      path = SETUP_ENCRYPTED_PATH,
      methods = HttpMethod.POST,
      operationId = "finishBookSetup",
      summary = "Setup, step 2: confirm the recovery key and make the encrypted book",
      description =
          "issuanceId is the one step 1 answered with the key. Errors: 400 INVALID_REQUEST or"
              + " RECOVERY_NOT_CONFIRMED, 403 SECRET_NEEDS_TLS, 409 BOOK_EXISTS, SETUP_NOT_STARTED"
              + " or RECOVERY_KEY_SUPERSEDED (step 1 was done again since, so this key is not"
              + " used).",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ConfirmIssuedRecoveryKey.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void setupEncrypted(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(ISSUANCE_ID, LAST_GROUP))) {
      String issuanceId = issuanceId(body);
      char[] typed = body.requiredString(LAST_GROUP);
      ctx.json(runFor(ctx, book -> book.finishEncryptedSetup(issuanceId, typed)));
    }
  }

  @OpenApi(
      path = SETUP_PLAIN_PATH,
      methods = HttpMethod.POST,
      operationId = "setupPlainBook",
      summary = "Setup without a password: make a book that is not encrypted",
      description =
          "confirmNotEncrypted must be true: the user has confirmed the risk. In server mode, like"
              + " the encrypted setup, only from a client that may send a password: one that could"
              + " not would otherwise be left with only this choice. Errors: 400 INVALID_REQUEST,"
              + " 403 SECRET_NEEDS_TLS, 409 BOOK_EXISTS.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ConfirmPlain.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void setupPlain(Context ctx) {
    noStore(ctx);
    // No secret is sent, but the choice not to encrypt is made where one would be.
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(CONFIRM_PLAIN))) {
      if (!Boolean.TRUE.equals(body.bool(CONFIRM_PLAIN))) {
        throw SecretBody.invalid();
      }
      ctx.json(runFor(ctx, BookHolder::setupPlain));
    }
  }

  @OpenApi(
      path = RECOVERY_KEY_PATH,
      methods = HttpMethod.POST,
      operationId = "showRecoveryKey",
      summary = "Show the recovery key again, after the password is typed again",
      description =
          "Also the key as 64 hex digits, for programs that open the book without the app."
              + " Errors: 400 INVALID_REQUEST, 401 UNLOCK_FAILED, 403 SECRET_NEEDS_TLS, 409"
              + " BOOK_NOT_ENCRYPTED, 423 BOOK_LOCKED or BOOK_DAMAGED, 429 UNLOCK_THROTTLED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = RecoveryKeyShown.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void recoveryKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD))) {
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(PASSWORD)));
      char[][] keys;
      try {
        keys = holder(ctx).recoveryKey(bytes, clientKey(ctx), exempt(ctx));
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      try {
        writeSecretJson(ctx, new String[] {RECOVERY_KEY, "hex"}, keys);
      } finally {
        for (char[] k : keys) {
          Arrays.fill(k, '\0');
        }
      }
    }
  }

  @OpenApi(
      path = CLAIM_PATH,
      methods = HttpMethod.POST,
      operationId = "claimRecoveryKey",
      summary = "Get the recovery key of the book an import made, with the import's claim token",
      description =
          "The token is in the import's own answer (POST /api/import). The key may be claimed again"
              + " until it is confirmed; the confirmation, Lock now or a restart voids the token,"
              + " and POST /api/book/recovery-key then shows the key. Errors: 400 INVALID_REQUEST,"
              + " 403 SECRET_NEEDS_TLS, 409 RECOVERY_CLAIM_INVALID.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ClaimRecoveryKey.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = NewRecoveryKey.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void claimRecoveryKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(CLAIM_TOKEN))) {
      writeKey(ctx, holder(ctx).claimRecoveryKey(body.requiredString(CLAIM_TOKEN)));
    }
  }

  @OpenApi(
      path = CONFIRM_PATH,
      methods = HttpMethod.POST,
      operationId = "confirmRecoveryKey",
      summary = "Confirm that the recovery key of the book an import made has been saved",
      description =
          "The last group of the key, typed back, after it was claimed or shown. While it is not"
              + " confirmed the book's state has recoveryKeyPending true. Already confirmed: answers"
              + " the state. Errors: 400 INVALID_REQUEST or RECOVERY_NOT_CONFIRMED, 403"
              + " SECRET_NEEDS_TLS, 409 NO_BOOK, BOOK_NOT_ENCRYPTED or SETUP_NOT_STARTED (show the"
              + " key first), 423 BOOK_LOCKED or BOOK_DAMAGED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ConfirmRecoveryKey.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void confirmRecoveryKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(LAST_GROUP))) {
      ctx.json(holder(ctx).confirmRecoveryKey(body.requiredString(LAST_GROUP)));
    }
  }

  @OpenApi(
      path = ENCRYPT_KEY_PATH,
      methods = HttpMethod.POST,
      operationId = "beginEncryptBook",
      summary = "Encrypt this book, step 1: choose its password and get the recovery key",
      description =
          "Only for an open book that is not encrypted. The key is shown once here; step 2"
              + " encrypts the book once its last group is typed back, and takes the issuanceId"
              + " answered here. An encrypt begun earlier can then no longer be finished. Errors:"
              + " 400 INVALID_REQUEST, 403 SECRET_NEEDS_TLS, 409 BOOK_ENCRYPTED or NO_BOOK, 423"
              + " BOOK_LOCKED or BOOK_DAMAGED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = IssuedRecoveryKey.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void encryptKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD))) {
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(PASSWORD)));
      BookHolder.Issued issued;
      try {
        issued = holder(ctx).beginEncrypt(bytes);
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      writeIssued(ctx, issued, "");
    }
  }

  @OpenApi(
      path = ENCRYPT_PATH,
      methods = HttpMethod.POST,
      operationId = "encryptBook",
      summary = "Encrypt this book, step 2: confirm the recovery key and encrypt the book",
      description =
          "The book is copied into an encrypted file, checked and swapped in; meanwhile its state"
              + " is REKEYING. issuanceId is the one step 1 answered with the key. Errors: 400"
              + " INVALID_REQUEST or RECOVERY_NOT_CONFIRMED, 403 SECRET_NEEDS_TLS, 409"
              + " SETUP_NOT_STARTED, RECOVERY_KEY_SUPERSEDED (step 1 was done again since, so this"
              + " key is not used), BOOK_ENCRYPTED, NO_BOOK or BOOK_BUSY"
              + " (an import is running),"
              + " 423 BOOK_LOCKED or BOOK_DAMAGED, 500 BOOK_REKEY_FAILED (the book is"
              + " unchanged) or BOOK_REKEY_KEY_FILE_PENDING (the book is encrypted and open; its"
              + " key file is finished at the next start).",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ConfirmIssuedRecoveryKey.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void encrypt(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(ISSUANCE_ID, LAST_GROUP))) {
      ctx.json(holder(ctx).finishEncrypt(issuanceId(body), body.requiredString(LAST_GROUP)));
    }
  }

  @OpenApi(
      path = ROTATE_KEY_PATH,
      methods = HttpMethod.POST,
      operationId = "beginRotateBookKey",
      summary = "Replace the recovery key, step 1: type the password again and get the new key",
      description =
          "The book stays as it is until step 2, which takes the issuanceId answered here. A"
              + " replacement begun earlier can then no longer be finished. machineKeyDropped: the"
              + " book has a machine key that step 2 will stop from unlocking it, because the"
              + " server's machine key file does not hold it. signInUnlockDropped: step 2 also stops"
              + " the sign-in passwords that unlock the book from doing so. Errors: 400"
              + " INVALID_REQUEST, 401 UNLOCK_FAILED, 403 SECRET_NEEDS_TLS, 409 BOOK_NOT_ENCRYPTED,"
              + " NO_BOOK, BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID, 423 BOOK_LOCKED or"
              + " BOOK_DAMAGED, 429 UNLOCK_THROTTLED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ReplacementRecoveryKey.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void rotateKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD))) {
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(PASSWORD)));
      BookHolder.Rotation begun;
      try {
        begun = holder(ctx).beginRotate(bytes, clientKey(ctx), exempt(ctx));
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      writeIssued(
          ctx,
          begun.issued(),
          ",\"machineKeyDropped\":"
              + begun.machineKeyDropped()
              + ",\"signInUnlockDropped\":"
              + begun.signInUnlockDropped());
    }
  }

  @OpenApi(
      path = ROTATE_PATH,
      methods = HttpMethod.POST,
      operationId = "rotateBookKey",
      summary = "Replace the recovery key, step 2: confirm the new key and re-encrypt the book",
      description =
          "The book is copied under the new key, checked and swapped in; meanwhile its state is"
              + " REKEYING. The old recovery key no longer opens it. issuanceId is the one step 1"
              + " answered with the key. Errors: 400 INVALID_REQUEST or"
              + " RECOVERY_NOT_CONFIRMED, 403 SECRET_NEEDS_TLS, 409 SETUP_NOT_STARTED,"
              + " RECOVERY_KEY_SUPERSEDED (step 1 was done again since, so this key is not used),"
              + " BOOK_NOT_ENCRYPTED, NO_BOOK or BOOK_BUSY,"
              + " 423 BOOK_LOCKED or BOOK_DAMAGED, 500 BOOK_REKEY_FAILED"
              + " (the book is unchanged), BOOK_REKEY_PLAIN_COPY_LEFT (the same, but an unencrypted"
              + " copy left beside the book by an earlier attempt to remove its encryption cannot be"
              + " deleted) or BOOK_REKEY_KEY_FILE_PENDING (the key is replaced and the"
              + " book open; its key file is finished at the next start).",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ConfirmIssuedRecoveryKey.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void rotate(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(ISSUANCE_ID, LAST_GROUP))) {
      ctx.json(holder(ctx).finishRotate(issuanceId(body), body.requiredString(LAST_GROUP)));
    }
  }

  @OpenApi(
      path = DECRYPT_PATH,
      methods = HttpMethod.POST,
      operationId = "removeBookEncryption",
      summary = "Remove the book's encryption, after the password is typed again",
      description =
          "confirmNotEncrypted must be true: the user has confirmed the warning. The book is"
              + " copied into a plain file, checked and swapped in, and the key file is deleted"
              + " last; meanwhile its state is REKEYING. Errors: 400 INVALID_REQUEST, 401"
              + " UNLOCK_FAILED, 403 SECRET_NEEDS_TLS, 409 BOOK_NOT_ENCRYPTED, NO_BOOK,"
              + " BOOK_KEY_FILE_MISSING, BOOK_KEY_FILE_INVALID or BOOK_BUSY,"
              + " 423 BOOK_LOCKED or BOOK_DAMAGED, 429"
              + " UNLOCK_THROTTLED, 500 BOOK_REKEY_FAILED (the book is unchanged),"
              + " BOOK_REKEY_PLAIN_COPY_LEFT (the same, but the unencrypted copy could not be"
              + " deleted: it stays beside the book until a later try or the next start) or"
              + " BOOK_REKEY_KEY_FILE_PENDING (the book is plain and open; its old key file is set"
              + " aside at the next start).",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = RemoveEncryption.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void decrypt(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD, CONFIRM_PLAIN))) {
      char[] password = body.requiredString(PASSWORD);
      if (!Boolean.TRUE.equals(body.bool(CONFIRM_PLAIN))) {
        throw SecretBody.invalid();
      }
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(password));
      try {
        ctx.json(holder(ctx).removeEncryption(bytes, clientKey(ctx), exempt(ctx)));
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
    }
  }

  @OpenApi(
      path = PASSWORD_PATH,
      methods = HttpMethod.POST,
      operationId = "changeBookPassword",
      summary = "Change the book password, with the current password or the recovery key",
      description =
          "Exactly one of password and recoveryKey, and newPassword. The key file is replaced;"
              + " the book is not touched. Errors: 400 INVALID_REQUEST or RECOVERY_KEY_INVALID, 401"
              + " UNLOCK_FAILED, 403 SECRET_NEEDS_TLS, 409 BOOK_NOT_ENCRYPTED, NO_BOOK,"
              + " BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID (use the recovery key), 423"
              + " BOOK_LOCKED or BOOK_DAMAGED, 429 UNLOCK_THROTTLED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ChangePassword.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void changePassword(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD, RECOVERY_KEY, NEW_PASSWORD))) {
      char[] password = body.string(PASSWORD);
      char[] recovery = body.string(RECOVERY_KEY);
      char[] newPassword = body.requiredString(NEW_PASSWORD);
      // A field given as anything but a string (true, say) is not absent: it is invalid.
      if ((password == null && body.has(PASSWORD))
          || (recovery == null && body.has(RECOVERY_KEY))
          || (password == null) == (recovery == null)
          || (password != null && password.length == 0)
          || (recovery != null && recovery.length == 0)
          || newPassword.length == 0) {
        throw SecretBody.invalid();
      }
      byte[] current = password == null ? null : PasswordKey.utf8Nfc(CharBuffer.wrap(password));
      byte[] fresh = null;
      try {
        fresh = PasswordKey.utf8Nfc(CharBuffer.wrap(newPassword));
        ctx.json(holder(ctx).changePassword(current, recovery, fresh, clientKey(ctx), exempt(ctx)));
      } finally {
        if (current != null) {
          Arrays.fill(current, (byte) 0);
        }
        if (fresh != null) {
          Arrays.fill(fresh, (byte) 0);
        }
      }
    }
  }

  // ---- machine key (D18.5) ---------------------------------------------------------------------

  @OpenApi(
      path = MACHINE_KEY_PATH,
      methods = HttpMethod.GET,
      operationId = "getMachineKey",
      summary = "Whether the book has a machine key, which unlocks it at start in server mode",
      description =
          "Errors: 401 UNLOCK_FAILED (server mode, a client that is not loopback, for a key file"
              + " that is missing or invalid), 409 BOOK_NOT_ENCRYPTED, NO_BOOK,"
              + " BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID, 423 BOOK_LOCKED or BOOK_DAMAGED.",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = MachineKeyState.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void machineKeyState(Context ctx) {
    noStore(ctx);
    ctx.json(new MachineKeyState(holder(ctx).hasMachineKey()));
  }

  @OpenApi(
      path = MACHINE_KEY_PATH,
      methods = HttpMethod.POST,
      operationId = "makeMachineKey",
      summary = "Make a machine key, after the password is typed again, and show it once",
      description =
          "32 random bytes with their own wrap in the key file, replacing any machine key the book"
              + " had. Saved to the file that book-key-file names, it unlocks the book when the"
              + " server starts. It is never kept by the server and cannot be shown again. Errors:"
              + " 400 INVALID_REQUEST, 401 UNLOCK_FAILED, 403 SECRET_NEEDS_TLS, 409"
              + " BOOK_NOT_ENCRYPTED, NO_BOOK, BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID, 423"
              + " BOOK_LOCKED or BOOK_DAMAGED, 429 UNLOCK_THROTTLED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = NewMachineKey.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void makeMachineKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD))) {
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(PASSWORD)));
      char[] key;
      try {
        key = holder(ctx).makeMachineKey(bytes, clientKey(ctx), exempt(ctx));
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      try {
        writeSecretJson(ctx, new String[] {MACHINE_KEY}, new char[][] {key});
      } finally {
        Arrays.fill(key, '\0');
      }
    }
  }

  @OpenApi(
      path = MACHINE_KEY_REVOKE_PATH,
      methods = HttpMethod.POST,
      operationId = "revokeMachineKey",
      summary = "Revoke the machine key, after the password is typed again",
      description =
          "Its wrap is removed from the key file, so it no longer unlocks the book; the server then"
              + " starts locked. Without a machine key, nothing changes. Errors: 400"
              + " INVALID_REQUEST, 401 UNLOCK_FAILED, 403 SECRET_NEEDS_TLS, 409 BOOK_NOT_ENCRYPTED,"
              + " NO_BOOK, BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID,"
              + " 423 BOOK_LOCKED or BOOK_DAMAGED, 429"
              + " UNLOCK_THROTTLED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = MachineKeyState.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void revokeMachineKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD))) {
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(PASSWORD)));
      try {
        holder(ctx).revokeMachineKey(bytes, clientKey(ctx), exempt(ctx));
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      ctx.json(new MachineKeyState(false));
    }
  }

  // ---- backup and restore (D13) ----------------------------------------------------------------

  @OpenApi(
      path = BACKUP_PATH,
      methods = HttpMethod.POST,
      operationId = "backUpBook",
      summary = "Make a full backup of the book, with its key file, and download it",
      description =
          "An age file (age-encryption.org) with the backup password, holding a manifest, the"
              + " book's file as it is and, for an encrypted book, its key file: restoring it needs"
              + " the backup password and the book's password or recovery key. In server mode the"
              + " password of an encrypted book is needed too (password). Errors: 400"
              + " INVALID_REQUEST or BOOK_PASSWORD_NEEDED, 401 UNLOCK_FAILED (the book's password;"
              + " also, in server mode, a client that is not loopback, for a key file that is missing"
              + " or invalid), 403 SECRET_NEEDS_TLS, 409 NO_BOOK,"
              + " BOOK_BUSY (an import is running), BOOK_KEY_FILE_MISSING, BOOK_KEY_FILE_INVALID,"
              + " BACKUP_PASSWORD_UNCHECKED (the book was opened with its recovery key) or"
              + " BACKUP_TOO_LARGE (a restore would not accept it),"
              + " 423 BOOK_LOCKED or BOOK_DAMAGED, 429"
              + " UNLOCK_THROTTLED, 500"
              + " BACKUP_FAILED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = BackupRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {
              @OpenApiContent(
                  mimeType = "application/octet-stream",
                  type = "string",
                  format = "binary")
            }),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void backup(Context ctx) {
    download(ctx, BACKUP_PASSWORD, BookHolder::backup, BACKUP_FILE);
  }

  @OpenApi(
      path = EXPORT_PATH,
      methods = HttpMethod.POST,
      operationId = "exportBook",
      summary = "Export the book as JSON, with its key file, and download it",
      description =
          "An age file (age-encryption.org) with the export password, holding a zip of a manifest,"
              + " for an encrypted book its key file, and one JSON file for each table. The export"
              + " password alone protects the rows. Restoring it, with POST /api/book/restore, also"
              + " needs the book's password or recovery key, if the book is encrypted. Errors: as"
              + " POST /api/book/backup.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ExportRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {
              @OpenApiContent(
                  mimeType = "application/octet-stream",
                  type = "string",
                  format = "binary")
            }),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void export(Context ctx) {
    download(ctx, EXPORT_PASSWORD, BookHolder::export, EXPORT_FILE);
  }

  /** {@link BookHolder#backup} or {@link BookHolder#export}. */
  private interface Maker {
    Path make(BookHolder book, byte[] password, BookHolder.Retyped typed);
  }

  /**
   * Makes a backup or an export and sends it.
   *
   * @param outer the request's field for the password the file is to be opened with
   * @param name what the file is downloaded as
   */
  private static void download(Context ctx, String outer, Maker make, String name) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(outer, PASSWORD))) {
      char[] password = body.string(PASSWORD);
      if ((password == null && body.has(PASSWORD)) || (password != null && password.length == 0)) {
        throw SecretBody.invalid();
      }
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(outer)));
      byte[] own = password == null ? null : PasswordKey.utf8Nfc(CharBuffer.wrap(password));
      Path file;
      try {
        file = runFor(ctx, book -> make.make(book, bytes, retyped(ctx, own)));
      } finally {
        Arrays.fill(bytes, (byte) 0);
        if (own != null) {
          Arrays.fill(own, (byte) 0);
        }
      }
      // Whole before the first byte is sent, and sent with its length: a download that is cut off
      // is seen as one by the browser.
      long size;
      InputStream in;
      try {
        size = Files.size(file);
        in =
            Files.newInputStream(file, StandardOpenOption.READ, StandardOpenOption.DELETE_ON_CLOSE);
      } catch (IOException e) {
        holder(ctx).discardBackup(file);
        throw new ApiException(500, ErrorCode.BACKUP_FAILED, Map.of());
      }
      ctx.disableCompression();
      ctx.contentType("application/octet-stream");
      ctx.header("Content-Disposition", "attachment; filename=\"" + name + "\"");
      ctx.header("Content-Length", Long.toString(size));
      ctx.result(in);
    }
  }

  @OpenApi(
      path = RESTORE_PATH,
      methods = HttpMethod.POST,
      operationId = "restoreBook",
      summary =
          "Restore a backup or an export: check all of it, then put its book in place and open it",
      description =
          "Multipart: part file (the backup or export); part backupPassword (an export's own"
              + " password, for one); for a backup of an encrypted"
              + " book, one of parts password (the book's, as it was when the backup was made) and"
              + " recoveryKey; when a book is open, part confirmReplace (true), or when it is"
              + " locked, confirmReplace (locked), or damaged, confirmReplace (damaged): it is"
              + " replaced; and, in server mode, over an open"
              + " encrypted book, part currentPassword"
              + " (that book's). An open book is kept beside the new one until the next restore over"
              + " an open book, and a locked or damaged one for good."
              + " While there is no book, the backup's becomes it. Header X-MoneyRedux-Request is"
              + " required. The open book is only touched once the whole backup has been checked."
              + " Errors: 400 INVALID_REQUEST, BACKUP_INVALID, BACKUP_TOO_NEW,"
              + " BACKUP_BOOK_SECRET_NEEDED, BACKUP_KEY_FILE_INVALID (use the recovery key),"
              + " RECOVERY_KEY_INVALID or BOOK_PASSWORD_NEEDED (currentPassword), 401"
              + " BACKUP_PASSWORD_WRONG, UNLOCK_FAILED (the password or recovery key of the book in"
              + " the backup) or BOOK_PASSWORD_WRONG (currentPassword), 403 SECRET_NEEDS_TLS, 409"
              + " BOOK_EXISTS (confirmReplace is needed, or is not for the state the book is in, or a"
              + " book was made there meanwhile),"
              + " BOOK_BUSY, BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID (the open book's, to a"
              + " loopback client), 423 BOOK_LOCKED (re-keying), 429 UNLOCK_THROTTLED, 500 RESTORE_FAILED (the book is unchanged) or"
              + " RESTORE_KEY_FILE_PENDING (the backup is restored and open; its key file is"
              + " finished at the next unlock or start).",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              content = {
                @OpenApiContent(
                    mimeType = "multipart/form-data",
                    properties = {
                      @OpenApiContentProperty(name = "file", type = "string", format = "binary"),
                      @OpenApiContentProperty(name = "backupPassword", type = "string"),
                      @OpenApiContentProperty(name = "password", type = "string"),
                      @OpenApiContentProperty(name = "recoveryKey", type = "string"),
                      @OpenApiContentProperty(name = "confirmReplace", type = "string"),
                      @OpenApiContentProperty(name = "currentPassword", type = "string")
                    })
              }),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void restore(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    // As for an import's upload: a page on another site cannot send this header.
    String marker = ctx.header(ImportHandler.REQUEST_HEADER);
    if (marker == null || marker.isBlank()) {
      throw SecretBody.invalid();
    }
    UploadedFile upload = ImportHandler.uploadedFile(ctx);
    String backupPassword = ctx.formParam(BACKUP_PASSWORD);
    String password = ctx.formParam(PASSWORD);
    String recoveryKey = ctx.formParam(RECOVERY_KEY);
    String currentPassword = ctx.formParam(CURRENT_PASSWORD);
    if (upload == null
        || backupPassword == null
        || backupPassword.isEmpty()
        || (password != null && (password.isEmpty() || recoveryKey != null))
        || (recoveryKey != null && recoveryKey.isEmpty())
        || (currentPassword != null && currentPassword.isEmpty())) {
      throw SecretBody.invalid();
    }
    // The form's parts are Strings, which cannot be zeroed; the copies made of them here are.
    byte[] outer = PasswordKey.utf8Nfc(backupPassword);
    byte[] inner = password == null ? null : PasswordKey.utf8Nfc(password);
    char[] typedKey = recoveryKey == null ? null : recoveryKey.toCharArray();
    byte[] own = currentPassword == null ? null : PasswordKey.utf8Nfc(currentPassword);
    BookState confirmed = confirmed(ctx.formParam(CONFIRM_REPLACE));
    try {
      ctx.json(
          runFor(
              ctx,
              book ->
                  book.restore(
                      upload::content, outer, inner, typedKey, confirmed, retyped(ctx, own))));
    } finally {
      Arrays.fill(outer, (byte) 0);
      if (inner != null) {
        Arrays.fill(inner, (byte) 0);
      }
      if (typedKey != null) {
        Arrays.fill(typedKey, '\0');
      }
      if (own != null) {
        Arrays.fill(own, (byte) 0);
      }
    }
  }

  /** The state of the book that may be replaced; null, which is none, for anything else. */
  private static BookState confirmed(String confirmReplace) {
    return switch (confirmReplace) {
      case "true" -> BookState.UNLOCKED;
      case "locked" -> BookState.LOCKED;
      case "damaged" -> BookState.DAMAGED;
      case null, default -> null;
    };
  }

  /**
   * The open book's password as this request sent it, or null. Server mode needs it: there the book
   * is open to everyone who is signed in, and a backup holds its key file, whose wraps can be
   * guessed at offline (D13). In standalone, whoever has the window has the files too.
   */
  static BookHolder.Retyped retyped(Context ctx, byte[] password) {
    return new BookHolder.Retyped(
        password, ctx.appData(ServerApp.MODE) != Mode.STANDALONE, clientKey(ctx), exempt(ctx));
  }

  // ---- shared ----------------------------------------------------------------------------------

  /** A new recovery key, as {@link NewRecoveryKey}; the characters are zeroed. */
  private static void writeKey(Context ctx, char[] key) {
    try {
      writeSecretJson(ctx, new String[] {RECOVERY_KEY}, new char[][] {key});
    } finally {
      Arrays.fill(key, '\0');
    }
  }

  /**
   * A recovery key still to be confirmed, as {@link IssuedRecoveryKey}; the characters are zeroed.
   *
   * @param more as for {@link #writeSecretJson}
   */
  private static void writeIssued(Context ctx, BookHolder.Issued issued, String more) {
    char[] key = issued.recoveryKey();
    try {
      writeSecretJson(
          ctx,
          new String[] {RECOVERY_KEY},
          new char[][] {key},
          ",\"" + ISSUANCE_ID + "\":\"" + issued.issuanceId() + "\"" + more);
    } finally {
      Arrays.fill(key, '\0');
    }
  }

  /** The issuance a second step confirms. Not a secret, so a string is fine; still never logged. */
  private static String issuanceId(SecretBody body) {
    return new String(body.requiredString(ISSUANCE_ID));
  }

  private static BookHolder holder(Context ctx) {
    return ServerApp.book(ctx).holder();
  }

  /** {@link BookHolder#runFor} whoever the request is from. */
  private static <T> T runFor(Context ctx, Function<BookHolder, T> action) {
    BookHolder book = holder(ctx);
    return book.runFor(SignIn.person(ctx), () -> action.apply(book));
  }

  /** Every response of these routes; also set before an error is thrown, so errors carry it. */
  static void noStore(Context ctx) {
    ctx.header("Cache-Control", "no-store");
  }

  /** The client as the access rules determine it: the guard's answer in server mode. */
  private static InetAddress client(Context ctx) {
    InetAddress resolved = ctx.attribute(ServerGuard.CLIENT_ATTR);
    return resolved != null ? resolved : Cidr.literal(ctx.req().getRemoteAddr());
  }

  /** The client, for a throttle. */
  static String clientKey(Context ctx) {
    InetAddress c = client(ctx);
    return c == null ? "unknown" : c.getHostAddress();
  }

  /** Loopback, or the standalone window (which only loopback can reach, holding the cookie). */
  static boolean exempt(Context ctx) {
    if (ctx.appData(ServerApp.MODE) == Mode.STANDALONE) {
      return true;
    }
    InetAddress c = client(ctx);
    return c != null && c.isLoopbackAddress();
  }

  /**
   * Server mode: a password or key must not cross the network in clear (D18.5). Only a loopback
   * client, or one whose request came through a trusted proxy that reports HTTPS, may send or
   * receive one, unless the operator set {@code allow-plain-secrets}.
   */
  static void requireSafeForSecrets(Context ctx) {
    if (!safeForSecrets(ctx)) {
      throw new ApiException(403, ErrorCode.SECRET_NEEDS_TLS, Map.of());
    }
  }

  /**
   * Whether this client may send or receive a password or key: the rule above, as a question. The
   * client and whether a trusted proxy reported HTTPS are as {@link ServerGuard} determined them;
   * {@code X-Forwarded-Proto} from any other peer is ignored.
   */
  static boolean safeForSecrets(Context ctx) {
    if (ctx.appData(ServerApp.MODE) != Mode.SERVER
        || Boolean.TRUE.equals(ctx.appData(ServerApp.PLAIN_SECRETS))) {
      return true;
    }
    InetAddress c = client(ctx);
    if (c != null && c.isLoopbackAddress()) {
      return true;
    }
    return Boolean.TRUE.equals(ctx.attribute(ServerGuard.HTTPS_ATTR));
  }

  /**
   * Writes {@code {"name": "value", ...}} from characters, never a {@code String}, and zeroes the
   * bytes it built. The values are the recovery key's alphabet, hyphens and hex digits: nothing to
   * escape.
   */
  private static void writeSecretJson(Context ctx, String[] names, char[][] values) {
    writeSecretJson(ctx, names, values, "");
  }

  /**
   * @param more JSON that holds no secret, written after the values: empty, or {@code ,"name":…}
   */
  private static void writeSecretJson(Context ctx, String[] names, char[][] values, String more) {
    int size = 2 + more.length();
    for (int i = 0; i < names.length; i++) {
      size += names[i].length() + values[i].length + 6;
    }
    CharBuffer out = CharBuffer.allocate(size);
    out.put('{');
    for (int i = 0; i < names.length; i++) {
      if (i > 0) {
        out.put(',');
      }
      out.put('"').put(names[i]).put("\":\"").put(values[i]).put('"');
    }
    out.put(more);
    out.put('}');
    out.flip();
    ByteBuffer encoded = StandardCharsets.UTF_8.encode(out);
    byte[] bytes = new byte[encoded.remaining()];
    encoded.get(bytes);
    Arrays.fill(out.array(), '\0');
    if (encoded.hasArray()) {
      Arrays.fill(encoded.array(), (byte) 0);
    }
    ctx.contentType("application/json");
    // Javalin writes these bytes out; the array is the response's, so it is not zeroed here.
    ctx.result(bytes);
  }
}

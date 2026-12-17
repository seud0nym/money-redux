package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/**
 * The book's state, unlock, lock and setup, and encrypting, re-keying, removing the encryption of
 * and changing the password of the book (docs/schema-design.md D18.3, D18.4, D18.6, D18.8, D18.9).
 * These routes are served in every state; every other book route waits for {@code UNLOCKED}.
 *
 * <p>The routes that carry a password or a key read their body with {@link SecretBody}: any failure
 * is 400 {@code INVALID_REQUEST} with no detail, and nothing of it is logged. In server mode they
 * are refused (403 {@code SECRET_NEEDS_TLS}) to a client that is not loopback, until TLS is handled
 * (D18.5). Every response here is sent {@code Cache-Control: no-store}; the recovery key travels
 * only in a {@code POST} response body, written from characters that are then zeroed.
 */
final class BookHandler {

  static final String STATE_PATH = "/api/book/state";
  static final String UNLOCK_PATH = "/api/book/unlock";
  static final String LOCK_PATH = "/api/book/lock";
  static final String SETUP_KEY_PATH = "/api/book/setup/key";
  static final String SETUP_ENCRYPTED_PATH = "/api/book/setup/encrypted";
  static final String SETUP_PLAIN_PATH = "/api/book/setup/plain";
  static final String RECOVERY_KEY_PATH = "/api/book/recovery-key";
  static final String ENCRYPT_KEY_PATH = "/api/book/encrypt/key";
  static final String ENCRYPT_PATH = "/api/book/encrypt";
  static final String ROTATE_KEY_PATH = "/api/book/rotate/key";
  static final String ROTATE_PATH = "/api/book/rotate";
  static final String DECRYPT_PATH = "/api/book/decrypt";
  static final String PASSWORD_PATH = "/api/book/password";

  /** Every route of this handler starts with it. */
  static final String PREFIX = "/api/book/";

  /** The WebSocket message type that carries a {@link BookStatus}. */
  static final String WS_TYPE = "book";

  private static final String PASSWORD = "password";
  private static final String RECOVERY_KEY = "recoveryKey";
  private static final String LAST_GROUP = "lastGroup";
  private static final String CONFIRM_PLAIN = "confirmNotEncrypted";
  private static final String NEW_PASSWORD = "newPassword";

  private BookHandler() {}

  /** What goes over the WebSocket when the state changes, and when a window connects. */
  public record BookMessage(String type, BookState state, boolean encrypted) {
    static BookMessage of(BookStatus status) {
      return new BookMessage(WS_TYPE, status.state(), status.encrypted());
    }
  }

  /** Request of {@code POST /api/book/unlock}: exactly one of the two. */
  public record UnlockRequest(
      @OpenApiNullable String password, @OpenApiNullable String recoveryKey) {}

  /** Request of the routes that take the book password. */
  public record PasswordRequest(String password) {}

  /** Request of {@code POST /api/book/setup/encrypted}. */
  public record ConfirmRecoveryKey(String lastGroup) {}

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

  /** Response of {@code POST /api/book/setup/key}: in 14 groups of four joined by {@code -}. */
  public record NewRecoveryKey(String recoveryKey) {}

  /** Response of {@code POST /api/book/recovery-key}: grouped, and as 64 hex digits. */
  public record RecoveryKeyShown(String recoveryKey, String hex) {}

  /**
   * Response of {@code GET /api/book/state}: the book's status, and whether this client may send a
   * password or recovery key. When it may not ({@code SECRET_NEEDS_TLS}), the screens say so
   * instead of asking for one, so a secret never crosses the network only to be refused.
   */
  public record BookStateView(BookState state, boolean encrypted, boolean secretsAllowed) {}

  @OpenApi(
      path = STATE_PATH,
      methods = HttpMethod.GET,
      operationId = "getBookState",
      summary =
          "Whether there is a book, whether it is locked and encrypted, and whether this client may"
              + " send a password or key",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStateView.class)})
      })
  static void state(Context ctx) {
    noStore(ctx);
    BookStatus s = holder(ctx).status();
    ctx.json(new BookStateView(s.state(), s.encrypted(), safeForSecrets(ctx)));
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
              + " 423 BOOK_LOCKED (re-keying), 429 UNLOCK_THROTTLED (retryAfterSeconds).",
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
      path = LOCK_PATH,
      methods = HttpMethod.POST,
      operationId = "lockBook",
      summary =
          "Lock now: close the book, drop its key, and show the unlock screen in every window",
      description =
          "Only a window that may unlock again may lock: in server mode, until TLS, a client on"
              + " the LAN is refused, so it cannot leave a book that only the server itself can"
              + " open. Errors: 403 SECRET_NEEDS_TLS, 409 NO_BOOK, BOOK_NOT_ENCRYPTED or BOOK_BUSY"
              + " (an import is running, or requests did not finish within 30 seconds).",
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
              + " its last group is typed back. Errors: 400 INVALID_REQUEST, 403 SECRET_NEEDS_TLS,"
              + " 409 BOOK_EXISTS.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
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
  static void setupKey(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD))) {
      byte[] bytes = PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(PASSWORD)));
      char[] key;
      try {
        key = holder(ctx).beginEncryptedSetup(bytes);
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      try {
        writeSecretJson(ctx, new String[] {RECOVERY_KEY}, new char[][] {key});
      } finally {
        Arrays.fill(key, '\0');
      }
    }
  }

  @OpenApi(
      path = SETUP_ENCRYPTED_PATH,
      methods = HttpMethod.POST,
      operationId = "finishBookSetup",
      summary = "Setup, step 2: confirm the recovery key and make the encrypted book",
      description =
          "Errors: 400 INVALID_REQUEST or RECOVERY_NOT_CONFIRMED, 403 SECRET_NEEDS_TLS, 409"
              + " BOOK_EXISTS or SETUP_NOT_STARTED.",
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
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void setupEncrypted(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(LAST_GROUP))) {
      ctx.json(holder(ctx).finishEncryptedSetup(body.requiredString(LAST_GROUP)));
    }
  }

  @OpenApi(
      path = SETUP_PLAIN_PATH,
      methods = HttpMethod.POST,
      operationId = "setupPlainBook",
      summary = "Setup without a password: make a book that is not encrypted",
      description =
          "confirmNotEncrypted must be true: the user has confirmed the risk. In server mode, like"
              + " the encrypted setup, only from the server itself: whether the book is encrypted is"
              + " the operator's decision. Errors: 400 INVALID_REQUEST, 403 SECRET_NEEDS_TLS, 409"
              + " BOOK_EXISTS.",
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
      ctx.json(holder(ctx).setupPlain());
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
              + " BOOK_NOT_ENCRYPTED, 423 BOOK_LOCKED, 429 UNLOCK_THROTTLED.",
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
      path = ENCRYPT_KEY_PATH,
      methods = HttpMethod.POST,
      operationId = "beginEncryptBook",
      summary = "Encrypt this book, step 1: choose its password and get the recovery key",
      description =
          "Only for an open book that is not encrypted. The key is shown once here; step 2"
              + " encrypts the book once its last group is typed back. Errors: 400"
              + " INVALID_REQUEST, 403 SECRET_NEEDS_TLS, 409 BOOK_ENCRYPTED or NO_BOOK, 423"
              + " BOOK_LOCKED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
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
      char[] key;
      try {
        key = holder(ctx).beginEncrypt(bytes);
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      writeKey(ctx, key);
    }
  }

  @OpenApi(
      path = ENCRYPT_PATH,
      methods = HttpMethod.POST,
      operationId = "encryptBook",
      summary = "Encrypt this book, step 2: confirm the recovery key and encrypt the book",
      description =
          "The book is copied into an encrypted file, checked and swapped in; meanwhile its state"
              + " is REKEYING. Errors: 400 INVALID_REQUEST or RECOVERY_NOT_CONFIRMED, 403"
              + " SECRET_NEEDS_TLS, 409 SETUP_NOT_STARTED, BOOK_ENCRYPTED, NO_BOOK or BOOK_BUSY"
              + " (an import is running), 423 BOOK_LOCKED, 500 BOOK_REKEY_FAILED (the book is"
              + " unchanged).",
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
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void encrypt(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(LAST_GROUP))) {
      ctx.json(holder(ctx).finishEncrypt(body.requiredString(LAST_GROUP)));
    }
  }

  @OpenApi(
      path = ROTATE_KEY_PATH,
      methods = HttpMethod.POST,
      operationId = "beginRotateBookKey",
      summary = "Replace the recovery key, step 1: type the password again and get the new key",
      description =
          "The book stays as it is until step 2. Errors: 400 INVALID_REQUEST, 401 UNLOCK_FAILED,"
              + " 403 SECRET_NEEDS_TLS, 409 BOOK_NOT_ENCRYPTED, NO_BOOK, BOOK_KEY_FILE_MISSING or"
              + " BOOK_KEY_FILE_INVALID, 423 BOOK_LOCKED, 429 UNLOCK_THROTTLED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PasswordRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = NewRecoveryKey.class)}),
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
      char[] key;
      try {
        key = holder(ctx).beginRotate(bytes, clientKey(ctx), exempt(ctx));
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
      writeKey(ctx, key);
    }
  }

  @OpenApi(
      path = ROTATE_PATH,
      methods = HttpMethod.POST,
      operationId = "rotateBookKey",
      summary = "Replace the recovery key, step 2: confirm the new key and re-encrypt the book",
      description =
          "The book is copied under the new key, checked and swapped in; meanwhile its state is"
              + " REKEYING. The old recovery key no longer opens it. Errors: 400 INVALID_REQUEST or"
              + " RECOVERY_NOT_CONFIRMED, 403 SECRET_NEEDS_TLS, 409 SETUP_NOT_STARTED,"
              + " BOOK_NOT_ENCRYPTED, NO_BOOK or BOOK_BUSY, 423 BOOK_LOCKED, 500 BOOK_REKEY_FAILED"
              + " (the book is unchanged).",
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
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void rotate(Context ctx) {
    noStore(ctx);
    requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(LAST_GROUP))) {
      ctx.json(holder(ctx).finishRotate(body.requiredString(LAST_GROUP)));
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
              + " BOOK_KEY_FILE_MISSING, BOOK_KEY_FILE_INVALID or BOOK_BUSY, 423 BOOK_LOCKED, 429"
              + " UNLOCK_THROTTLED, 500 BOOK_REKEY_FAILED (the book is unchanged).",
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
              + " BOOK_LOCKED, 429 UNLOCK_THROTTLED.",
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

  // ---- shared ----------------------------------------------------------------------------------

  /** A new recovery key, as {@link NewRecoveryKey}; the characters are zeroed. */
  private static void writeKey(Context ctx, char[] key) {
    try {
      writeSecretJson(ctx, new String[] {RECOVERY_KEY}, new char[][] {key});
    } finally {
      Arrays.fill(key, '\0');
    }
  }

  private static BookHolder holder(Context ctx) {
    return ctx.appData(ServerApp.BOOKS);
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

  private static String clientKey(Context ctx) {
    InetAddress c = client(ctx);
    return c == null ? "unknown" : c.getHostAddress();
  }

  /** Loopback, or the standalone window (which only loopback can reach, holding the cookie). */
  private static boolean exempt(Context ctx) {
    if (ctx.appData(ServerApp.MODE) == Mode.STANDALONE) {
      return true;
    }
    InetAddress c = client(ctx);
    return c != null && c.isLoopbackAddress();
  }

  /**
   * Server mode: a password or key must not cross the network in clear. Until TLS is recognised
   * (D18.5, a later build issue), only loopback clients may send or receive one.
   */
  private static void requireSafeForSecrets(Context ctx) {
    if (!safeForSecrets(ctx)) {
      throw new ApiException(403, ErrorCode.SECRET_NEEDS_TLS, Map.of());
    }
  }

  /** Whether this client may send or receive a password or key: the rule above, as a question. */
  private static boolean safeForSecrets(Context ctx) {
    if (ctx.appData(ServerApp.MODE) != Mode.SERVER) {
      return true;
    }
    InetAddress c = client(ctx);
    return c != null && c.isLoopbackAddress();
  }

  /**
   * Writes {@code {"name": "value", ...}} from characters, never a {@code String}, and zeroes the
   * bytes it built. The values are the recovery key's alphabet, hyphens and hex digits: nothing to
   * escape.
   */
  private static void writeSecretJson(Context ctx, String[] names, char[][] values) {
    int size = 2;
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

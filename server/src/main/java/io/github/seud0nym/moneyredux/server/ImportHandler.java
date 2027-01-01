package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.Seed;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.imports.MarkerAccount;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiContentProperty;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.eclipse.jetty.http.HttpException;

/**
 * {@code GET /api/import}: the marker account to add in Money, and where the import stands. {@code
 * POST /api/import}: takes an uploaded Money file and starts importing it in the background;
 * progress goes to every window over the WebSocket as {@code {"type":"import","status":...}}.
 *
 * <p>The upload is multipart, which a web page on another site can send without a CORS preflight,
 * so it must carry the header {@link #REQUEST_HEADER}: a custom header makes a cross-site request
 * preflighted, which this server never allows. The file's name is never read.
 *
 * <p>Both are also served while there is no book: the import then makes it, protected as the user
 * chooses, by default with the Money file's own password (docs/schema-design.md D18.10).
 *
 * <p>In server mode every import, into a new book or an open one, is taken only from a client that
 * may send a secret (D18.5): it can carry the Money file's password, and that is known only once
 * the upload has been read.
 */
final class ImportHandler {

  static final String PATH = "/api/import";

  /** Required on the upload, with any non-empty value. */
  static final String REQUEST_HEADER = "X-MoneyRedux-Request";

  static final String FILE_PART = "file";
  static final String PASSWORD_PART = "password";
  static final String OWN_FILE_PART = "confirmOwnFile";
  static final String OLDER_PART = "confirmOlder";
  static final String REMOVALS_PART = "confirmRemovals";
  static final String LAST_MODIFIED_PART = "lastModified";

  /** The WebSocket message type that carries an {@link ImportStatus}. */
  static final String WS_TYPE = "import";

  private ImportHandler() {}

  static final String BASE_CURRENCY_PART = "baseCurrency";
  static final String BOOK_NAME_PART = "bookName";

  /** How the book file this import makes is protected; only while there is no book. */
  static final String PROTECTION_PART = "protection";

  static final String BOOK_PASSWORD_PART = "bookPassword";
  static final String CONFIRM_PLAIN_PART = "confirmNotEncrypted";

  /** Values of {@link #PROTECTION_PART}: the Money file's password, another, or none. */
  static final String PROTECT_SAME = "same";

  static final String PROTECT_OTHER = "other";
  static final String PROTECT_NONE = "none";

  /** The longest book name taken, in characters (code points). */
  static final int MAX_BOOK_NAME = 100;

  /**
   * What {@code GET /api/import} returns.
   *
   * @param newBook the book has no {@code book} row yet: the first import makes it, and needs its
   *     base currency and name
   * @param chooseProtection there is no book file yet: the import makes it, and takes how it is
   *     protected
   * @param baseCurrencies for a new book, the codes it may take as its base currency, by code
   *     (current currencies with the minor units staging's amounts have); empty otherwise
   * @param defaultBaseCurrency for a new book, the one to offer first: the currency of the user's
   *     locale's region when it is in {@code baseCurrencies}; null otherwise
   */
  public record ImportInfo(
      MarkerAccount marker,
      ImportStatus status,
      boolean newBook,
      boolean chooseProtection,
      List<String> baseCurrencies,
      String defaultBaseCurrency) {}

  /**
   * What {@code POST /api/import} returns: the run's first state, which {@code GET} and the
   * WebSocket then keep current.
   *
   * @param runNumber as {@link ImportStatus#runNumber}
   * @param claimToken when the import makes an encrypted book, what this client claims its recovery
   *     key with once it is made ({@code POST /api/book/recovery-key/claim}); told nowhere else
   */
  public record ImportStarted(
      long runNumber, String state, String step, @OpenApiNullable String claimToken) {
    @Override
    public String toString() {
      // The token is a secret: never in a log or an error, even by accident.
      return "ImportStarted[]";
    }
  }

  /** What goes over the WebSocket. */
  public record ImportMessage(String type, ImportStatus status) {
    static ImportMessage of(ImportStatus status) {
      return new ImportMessage(WS_TYPE, status);
    }
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getImport",
      summary = "The marker account to add in Money, and the state of the import",
      tags = {"Import"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ImportInfo.class)})
      })
  static void info(Context ctx) {
    ImportStatus status = ServerApp.imports(ctx).status();
    boolean noFile = makesBookFile(ctx);
    if (!noFile && ServerApp.dsl(ctx).fetchExists(BOOK)) {
      ctx.json(new ImportInfo(MarkerAccount.standard(), status, false, false, List.of(), null));
      return;
    }
    List<String> choices = baseCurrencies();
    String preferred = localeCurrency(newBookLocale(ctx));
    ctx.json(
        new ImportInfo(
            MarkerAccount.standard(),
            status,
            true,
            noFile,
            choices,
            choices.contains(preferred) ? preferred : null));
  }

  /** There is no book: this request is served without one, and an import makes it. */
  private static boolean makesBookFile(Context ctx) {
    return ctx.attribute(BookHolder.BOOK_ATTR) == null;
  }

  /** The locale of a book with no {@code book} row: its user's, or before that, the server's. */
  private static String newBookLocale(Context ctx) {
    return makesBookFile(ctx)
        ? ServerApp.book(ctx).holder().locale().toLanguageTag()
        : SettingsHandler.currentLocale(ctx, ServerApp.dsl(ctx));
  }

  /** What a new book may take as its base currency, from the seed (its table is still empty). */
  private static List<String> baseCurrencies() {
    return Seed.currentCurrencyCodes(MnyImport.BASE_MINOR_UNITS);
  }

  /** The currency of a locale tag's region, or null when it has none or none is known. */
  static String localeCurrency(String tag) {
    if (tag == null) {
      return null;
    }
    Locale locale = Locale.forLanguageTag(tag);
    if (locale.getCountry().isEmpty()) {
      return null;
    }
    try {
      Currency c = Currency.getInstance(locale);
      return c == null ? null : c.getCurrencyCode();
    } catch (IllegalArgumentException e) {
      // A region with no ISO 3166 currency: no default.
      return null;
    }
  }

  /**
   * The book the import is to make, from the {@code baseCurrency} and {@code bookName} parts, for a
   * book with no {@code book} row; null for a book that has one, which must not be sent them.
   *
   * @throws ApiException 400 {@code BAD_REQUEST} naming the part that is missing or not valid for a
   *     new book; 409 {@code BOOK_EXISTS} when either is sent for a book that exists
   */
  private static MnyImport.NewBook newBook(Context ctx) {
    String currency = ctx.formParam(BASE_CURRENCY_PART);
    String name = ctx.formParam(BOOK_NAME_PART);
    if (!makesBookFile(ctx) && ServerApp.dsl(ctx).fetchExists(BOOK)) {
      if (currency != null || name != null) {
        throw new ApiException(409, ErrorCode.BOOK_EXISTS, Map.of());
      }
      return null;
    }
    if (currency == null || !baseCurrencies().contains(currency)) {
      throw RequestBody.badRequest(BASE_CURRENCY_PART);
    }
    String checked = bookName(name, BOOK_NAME_PART);
    String locale = newBookLocale(ctx);
    return new MnyImport.NewBook(checked, currency, locale == null ? "en" : locale);
  }

  /**
   * A new book's name without the spaces around it.
   *
   * @throws ApiException 400 {@code BAD_REQUEST} naming {@code field} when it is missing, blank or
   *     longer than {@link #MAX_BOOK_NAME}
   */
  static String bookName(String name, String field) {
    String stripped = name == null ? "" : name.strip();
    if (stripped.isEmpty() || stripped.codePointCount(0, stripped.length()) > MAX_BOOK_NAME) {
      throw RequestBody.badRequest(field);
    }
    return stripped;
  }

  /**
   * The password of the book file this import makes, as {@code PasswordKey.utf8Nfc}, which the
   * caller zeroes; null when the user confirmed that it is not to be encrypted. Only for a request
   * that {@link #makesBookFile}.
   *
   * @throws ApiException 400 {@code INVALID_REQUEST} with no detail, for any choice that is missing
   *     or does not fit the other parts
   */
  private static byte[] bookPassword(Context ctx, String moneyPassword) {
    String protection = ctx.formParam(PROTECTION_PART);
    String other = ctx.formParam(BOOK_PASSWORD_PART);
    boolean plainConfirmed = "true".equals(ctx.formParam(CONFIRM_PLAIN_PART));
    if (protection == null
        || PROTECT_OTHER.equals(protection) != (other != null)
        || PROTECT_NONE.equals(protection) != plainConfirmed) {
      throw SecretBody.invalid();
    }
    String chosen =
        switch (protection) {
          case PROTECT_SAME -> moneyPassword;
          case PROTECT_OTHER -> other;
          case PROTECT_NONE -> null;
          default -> throw SecretBody.invalid();
        };
    if (PROTECT_NONE.equals(protection)) {
      return null;
    }
    if (chosen == null || chosen.isEmpty()) {
      throw SecretBody.invalid();
    }
    // NFC for the book's key only: the Money file is opened with the password as typed (D18.10).
    return PasswordKey.utf8Nfc(chosen);
  }

  /** A book that exists keeps its own protection: a request that sends another is refused. */
  private static void refuseProtection(Context ctx) {
    if (ctx.formParam(PROTECTION_PART) != null
        || ctx.formParam(BOOK_PASSWORD_PART) != null
        || ctx.formParam(CONFIRM_PLAIN_PART) != null) {
      throw new ApiException(409, ErrorCode.BOOK_EXISTS, Map.of());
    }
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "startImport",
      summary = "Import an uploaded Money file in the background",
      description =
          "Multipart: part file (the .mny); part lastModified, required (when the file was last"
              + " saved, epoch milliseconds, as the browser's File.lastModified); optional part"
              + " password; optional part confirmOwnFile (true to confirm the file is the book's own"
              + " Money file); optional part confirmOlder (true to import a snapshot saved earlier"
              + " than the last import's); optional part confirmRemovals (how many rows made in the"
              + " app a re-import may remove: removal.total of the import that failed with"
              + " APP_ENTRIES_NOT_CONFIRMED; another number is refused again). For a new book (GET newBook true), required parts"
              + " baseCurrency (one of GET's baseCurrencies) and bookName (not blank, at most 100"
              + " characters): the import makes the book with them, in its transaction; for a"
              + " book that exists, neither may be sent (409 BOOK_EXISTS). While there is no book"
              + " file (GET chooseProtection true), the import makes it once the Money file has been"
              + " read, and part protection says how: same (the Money file's password, part"
              + " password), other (part bookPassword) or none (part confirmNotEncrypted must be"
              + " true); 400 INVALID_REQUEST if they do not fit. An encrypted book's recovery key is"
              + " then claimed with claimToken. If the import fails, no book is left. A book file"
              + " that exists keeps its own password: none of these may be sent (409 BOOK_EXISTS)."
              + " Header X-MoneyRedux-Request is required. Further errors: 403 SECRET_NEEDS_TLS"
              + " (with or without a password), 409 BOOK_BUSY, CONFLICT (an import is running)"
              + " or IMPORT_ELSEWHERE (one into another book is),"
              + " 423 BOOK_LOCKED or BOOK_DAMAGED.",
      tags = {"Import"},
      requestBody =
          @OpenApiRequestBody(
              content = {
                @OpenApiContent(
                    mimeType = "multipart/form-data",
                    properties = {
                      @OpenApiContentProperty(name = "file", type = "string", format = "binary"),
                      @OpenApiContentProperty(
                          name = "lastModified",
                          type = "integer",
                          format = "int64"),
                      @OpenApiContentProperty(name = "password", type = "string"),
                      @OpenApiContentProperty(name = "confirmOwnFile", type = "string"),
                      @OpenApiContentProperty(name = "confirmOlder", type = "string"),
                      @OpenApiContentProperty(
                          name = "confirmRemovals",
                          type = "integer",
                          format = "int64"),
                      @OpenApiContentProperty(name = "baseCurrency", type = "string"),
                      @OpenApiContentProperty(name = "bookName", type = "string"),
                      @OpenApiContentProperty(name = "protection", type = "string"),
                      @OpenApiContentProperty(name = "bookPassword", type = "string"),
                      @OpenApiContentProperty(name = "confirmNotEncrypted", type = "string")
                    })
              }),
      responses = {
        @OpenApiResponse(
            status = "202",
            content = {@OpenApiContent(from = ImportStarted.class)}),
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
  static void start(Context ctx) {
    BookHandler.noStore(ctx);
    // Before the body is read, and also for an import without a password, as setup does.
    BookHandler.requireSafeForSecrets(ctx);
    boolean makesFile = makesBookFile(ctx);
    String marker = ctx.header(REQUEST_HEADER);
    if (marker == null || marker.isBlank()) {
      throw RequestBody.badRequest("header");
    }
    UploadedFile upload = uploadedFile(ctx);
    if (upload == null) {
      throw RequestBody.badRequest(FILE_PART);
    }
    String typed = ctx.formParam(PASSWORD_PART);
    String password = typed == null || typed.isEmpty() ? null : typed;
    long savedAtMs = lastModified(ctx.formParam(LAST_MODIFIED_PART));
    var confirmed =
        new MnyImport.Confirmed(
            "true".equals(ctx.formParam(OWN_FILE_PART)),
            "true".equals(ctx.formParam(OLDER_PART)),
            removals(ctx.formParam(REMOVALS_PART)));
    if (!makesFile) {
      refuseProtection(ctx);
    }
    MnyImport.NewBook newBook = newBook(ctx);
    ImportService imports = ServerApp.imports(ctx);
    ImportStatus status;
    String claimToken;
    try (InputStream in = upload.content()) {
      // From here on the service closes it, whether or not the run starts.
      BookHolder.ImportedBook file = makesFile ? beginBook(ctx, password) : null;
      // Read first: a run that ends at once zeroes it.
      claimToken = file == null ? null : file.claimToken();
      status = imports.start(in, savedAtMs, password, confirmed, newBook, file);
    } catch (IOException e) {
      throw new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
    }
    ctx.status(202)
        .json(new ImportStarted(status.runNumber(), status.state(), status.step(), claimToken));
  }

  /**
   * The {@link #FILE_PART} part (a Money file, or a backup to restore), read with the others. An
   * upload that is not a multipart form, or is cut off, is 400 {@code INVALID_REQUEST} with no
   * detail, as for every request that carries a secret (D18.8). A failure to store it (a full disk)
   * stays an internal error.
   */
  static UploadedFile uploadedFile(Context ctx) {
    try {
      return ctx.uploadedFile(FILE_PART);
    } catch (Exception e) {
      if (e.getCause() instanceof HttpException bad && bad.getCode() == 400) {
        Throwable root = e;
        while (root.getCause() != null) {
          root = root.getCause();
        }
        if (!(root instanceof IOException) || root instanceof EOFException) {
          throw SecretBody.invalid();
        }
      }
      throw e;
    }
  }

  private static BookHolder.ImportedBook beginBook(Context ctx, String moneyPassword) {
    byte[] bookPassword = bookPassword(ctx, moneyPassword);
    try {
      BookHolder book = ServerApp.book(ctx).holder();
      return book.runFor(SignIn.person(ctx), () -> book.beginImport(bookPassword));
    } finally {
      if (bookPassword != null) {
        Arrays.fill(bookPassword, (byte) 0);
      }
    }
  }

  /**
   * How many rows made in the app the user lets a re-import remove; null when not sent.
   *
   * @throws ApiException 400 when it is not a whole number
   */
  private static Long removals(String value) {
    if (value == null) {
      return null;
    }
    if (!value.matches("[0-9]{1,18}")) {
      throw RequestBody.badRequest(REMOVALS_PART);
    }
    return Long.valueOf(value);
  }

  /**
   * The file's saved time from the {@code lastModified} part: decimal epoch milliseconds, above 0.
   *
   * @throws ApiException 400 when it is missing or not such a number
   */
  private static long lastModified(String value) {
    if (value != null && value.matches("[0-9]{1,18}")) {
      long ms = Long.parseLong(value);
      if (ms > 0) {
        return ms;
      }
    }
    throw RequestBody.badRequest(LAST_MODIFIED_PART);
  }
}

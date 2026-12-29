package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import io.github.seud0nym.moneyredux.server.book.AccountNumberEnvelope;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record1;
import org.jooq.impl.DSL;

/**
 * Whole account numbers (docs/schema-design.md, D11): whether the book keeps them, which is off
 * until the user turns it on, and the one route that returns a number. Numbers come from a Money
 * import only. None is ever logged, or put in an error.
 */
final class AccountNumbersHandler {

  static final String SETTING_PATH = "/api/book/account-numbers";
  static final String NUMBER_PATH = "/api/accounts/{uid}/number";

  /** Whether an account has a whole number: selected, as the column is never in a predicate. */
  static final Field<Boolean> KEPT = DSL.field(ACCOUNT.ACCOUNT_NUMBER_SECRET.isNotNull());

  private static final String KEEP_FULL = "keepFull";

  private AccountNumbersHandler() {}

  /**
   * Whether the book keeps whole account numbers.
   *
   * @param keepFull a Money import keeps them
   * @param accounts how many accounts have one now
   */
  public record AccountNumberSetting(boolean keepFull, long accounts) {}

  /** Request of {@code PUT /api/book/account-numbers}. */
  public record AccountNumberSettingInput(boolean keepFull) {}

  /** One account's whole number, as Money shows it. */
  public record FullAccountNumber(String accountNumber) {
    @Override
    public String toString() {
      return "FullAccountNumber[]"; // never in a log or an error, even by accident
    }
  }

  @OpenApi(
      path = SETTING_PATH,
      methods = HttpMethod.GET,
      operationId = "getAccountNumberSetting",
      summary = "Whether the book keeps whole account numbers",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = AccountNumberSetting.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> read(tx.dsl())));
  }

  @OpenApi(
      path = SETTING_PATH,
      methods = HttpMethod.PUT,
      operationId = "updateAccountNumberSetting",
      summary = "Choose whether the book keeps whole account numbers",
      description =
          "On: the next Money import keeps the whole number of every account whose number it can"
              + " read. Off: the whole numbers the book has are removed; the last four stay."
              + " Errors: 400 BAD_REQUEST (field), 409 NO_BOOK (its setup is not finished), 415"
              + " UNSUPPORTED_MEDIA_TYPE.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = AccountNumberSettingInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = AccountNumberSetting.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void put(Context ctx) {
    Boolean keep = RequestBody.read(ctx, Set.of(KEEP_FULL)).optionalBoolean(KEEP_FULL);
    if (keep == null) {
      throw RequestBody.badRequest(KEEP_FULL);
    }
    Saved saved =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  DSLContext db = tx.dsl();
                  // A write comes first, so that the transaction waits for its turn.
                  String uid =
                      db.update(BOOK)
                          .set(BOOK.KEEP_FULL_ACCOUNT_NUMBERS, keep ? 1L : 0L)
                          .returning(BOOK.UID)
                          .fetchOne(BOOK.UID);
                  if (!keep) {
                    db.update(ACCOUNT)
                        .setNull(ACCOUNT.ACCOUNT_NUMBER_SECRET)
                        .where(ACCOUNT.ID.in(withNumber(db)))
                        .execute();
                  }
                  return new Saved(uid, read(db));
                });
    ServerApp.changed(ctx, ChangeMessage.BOOK, saved.bookUid(), ChangeMessage.UPDATED);
    ctx.json(saved.setting());
  }

  private record Saved(String bookUid, AccountNumberSetting setting) {}

  @OpenApi(
      path = NUMBER_PATH,
      methods = HttpMethod.GET,
      operationId = "revealAccountNumber",
      summary = "One account's whole number, for the user who asks to see it",
      description =
          "Sent Cache-Control: no-store. Errors: 403 SECRET_NEEDS_TLS, 404 NOT_FOUND (no such"
              + " account, or the book has no whole number for it).",
      tags = {"Accounts"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = FullAccountNumber.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void reveal(Context ctx) {
    BookHandler.noStore(ctx);
    BookHandler.requireSafeForSecrets(ctx);
    Record1<byte[]> r =
        ServerApp.dsl(ctx)
            .select(ACCOUNT.ACCOUNT_NUMBER_SECRET)
            .from(ACCOUNT)
            .where(ACCOUNT.UID.eq(ctx.pathParam("uid")))
            .fetchOne();
    if (r == null || r.value1() == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    ctx.json(new FullAccountNumber(AccountNumberEnvelope.open(r.value1())));
  }

  private static AccountNumberSetting read(DSLContext db) {
    Long keep =
        db.select(BOOK.KEEP_FULL_ACCOUNT_NUMBERS)
            .from(BOOK)
            .fetchOne(BOOK.KEEP_FULL_ACCOUNT_NUMBERS);
    if (keep == null) {
      throw new ApiException(409, ErrorCode.NO_BOOK, Map.of());
    }
    return new AccountNumberSetting(keep == 1, withNumber(db).size());
  }

  /** The accounts with a whole number, told in Java: the column is never in a predicate. */
  private static List<Long> withNumber(DSLContext db) {
    return db.select(ACCOUNT.ID, KEPT).from(ACCOUNT).fetch().stream()
        .filter(r -> r.value2())
        .map(r -> r.value1())
        .toList();
  }
}

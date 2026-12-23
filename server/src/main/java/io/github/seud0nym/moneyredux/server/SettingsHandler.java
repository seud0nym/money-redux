package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.APP_USER;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_SETTING;

import io.github.seud0nym.moneyredux.server.book.Users;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.time.Month;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IllformedLocaleException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Record4;

/**
 * {@code GET} and {@code PUT /api/settings}: the current user's locale, financial-year start and
 * first day of the week. The current user is the one signed in or, in standalone, which has no
 * sign-in, {@link Users#LOCAL} ({@link SignIn#subject}). A refused value is a {@code BAD_REQUEST}
 * naming the field, never the value.
 */
final class SettingsHandler {

  static final String PATH = "/api/settings";

  private static final Set<String> FIELDS =
      Set.of("locale", "fyStartMonth", "fyStartDay", "firstDayOfWeek");

  /** The languages and regions the JDK knows: ISO 639 and 3166 codes, and numeric regions. */
  private static final Set<String> LANGUAGES = known(true);

  private static final Set<String> REGIONS = known(false);

  /** The longest tag the {@code user_setting.locale} column accepts. */
  private static final int MAX_LOCALE = 35;

  private SettingsHandler() {}

  private static Set<String> known(boolean languages) {
    Set<String> out =
        new HashSet<>(
            Arrays.asList(languages ? Locale.getISOLanguages() : Locale.getISOCountries()));
    for (Locale l : Locale.getAvailableLocales()) {
      out.add(languages ? l.getLanguage() : l.getCountry());
    }
    out.remove("");
    out.remove("und");
    return Set.copyOf(out);
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getSettings",
      summary = "The current user's locale, financial-year start and first day of the week",
      tags = {"Settings"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = UserSettings.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    DSLContext dsl = ServerApp.dsl(ctx);
    ctx.json(read(dsl, SignIn.subject(ctx, dsl)));
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.PUT,
      operationId = "updateSettings",
      summary = "Change the current user's settings; every field is sent",
      tags = {"Settings"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = UserSettings.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = UserSettings.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void put(Context ctx) {
    DSLContext dsl = ServerApp.dsl(ctx);
    String subject = SignIn.subject(ctx, dsl);
    RequestBody body = RequestBody.read(ctx, FIELDS);
    String locale = locale(body.requiredString("locale"));
    int month = (int) inRange(body.requiredLong("fyStartMonth"), 1, 12, "fyStartMonth");
    // 2001 is not a leap year, so 29 February is refused.
    int day =
        (int)
            inRange(
                body.requiredLong("fyStartDay"), 1, Month.of(month).length(false), "fyStartDay");
    int firstDay = (int) inRange(body.requiredLong("firstDayOfWeek"), 1, 7, "firstDayOfWeek");

    // updated_at_ms and user_id are left alone: the table's trigger sets the first.
    int changed =
        dsl.update(USER_SETTING)
            .set(USER_SETTING.LOCALE, locale)
            .set(USER_SETTING.FY_START_MONTH, (long) month)
            .set(USER_SETTING.FY_START_DAY, (long) day)
            .set(USER_SETTING.FIRST_DAY_OF_WEEK, (long) firstDay)
            .where(
                USER_SETTING.USER_ID.eq(
                    dsl.select(APP_USER.ID).from(APP_USER).where(APP_USER.SUBJECT.eq(subject))))
            .execute();
    if (changed == 0) {
      throw notFound();
    }
    ctx.json(read(dsl, subject));
  }

  private static long inRange(long value, int min, int max, String field) {
    if (value < min || value > max) {
      throw RequestBody.badRequest(field);
    }
    return value;
  }

  /** The current user's locale tag, or null if the user has no settings. */
  static String currentLocale(Context ctx) {
    DSLContext dsl = ServerApp.dsl(ctx);
    String subject = SignIn.subject(ctx, dsl);
    return dsl.select(USER_SETTING.LOCALE)
        .from(USER_SETTING)
        .join(APP_USER)
        .on(APP_USER.ID.eq(USER_SETTING.USER_ID))
        .where(APP_USER.SUBJECT.eq(subject))
        .fetchOne(USER_SETTING.LOCALE);
  }

  private static UserSettings read(DSLContext dsl, String subject) {
    Record4<String, Long, Long, Long> r =
        dsl.select(
                USER_SETTING.LOCALE,
                USER_SETTING.FY_START_MONTH,
                USER_SETTING.FY_START_DAY,
                USER_SETTING.FIRST_DAY_OF_WEEK)
            .from(USER_SETTING)
            .join(APP_USER)
            .on(APP_USER.ID.eq(USER_SETTING.USER_ID))
            .where(APP_USER.SUBJECT.eq(subject))
            .fetchOne();
    if (r == null) {
      throw notFound();
    }
    return new UserSettings(
        r.value1(), r.value2().intValue(), r.value3().intValue(), r.value4().intValue());
  }

  /**
   * The tag in its canonical form ({@code en-au} becomes {@code en-AU}). It must be well formed and
   * name a language and, if it has one, a region. The parser's exception can quote the tag, so it
   * is dropped.
   */
  static String locale(String tag) {
    Locale parsed;
    try {
      parsed = new Locale.Builder().setLanguageTag(tag.strip()).build();
    } catch (IllformedLocaleException e) {
      throw RequestBody.badRequest("locale");
    }
    String language = parsed.getLanguage();
    String region = parsed.getCountry();
    boolean knownLanguage = LANGUAGES.contains(language);
    boolean knownRegion = region.isEmpty() || REGIONS.contains(region);
    String canonical = parsed.toLanguageTag();
    if (!knownLanguage || !knownRegion || canonical.length() > MAX_LOCALE) {
      throw RequestBody.badRequest("locale");
    }
    return canonical;
  }

  private static ApiException notFound() {
    return new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
  }
}

package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.APP_USER;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_FORECAST_ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_HOME_PANEL;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_SETTING;

import io.github.seud0nym.moneyredux.server.book.Users;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.time.Month;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IllformedLocaleException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.jooq.Record5;

/**
 * {@code GET} and {@code PUT /api/settings}: the current user's locale, financial-year start, first
 * day of the week, the accounts picked for the forecast and the Home page's panels. The current
 * user is the one signed in or, in standalone, which has no sign-in, {@link Users#LOCAL} ({@link
 * SignIn#subject}). A refused value is a {@code BAD_REQUEST} naming the field, never the value.
 *
 * <p>A change of the locale and dates sends the version read ({@link UserSettings#version()}) and a
 * different one is refused with {@code STALE}. The forecast choice and the panels have no version:
 * the last change wins, and it leaves the version as it is.
 */
final class SettingsHandler {

  static final String PATH = "/api/settings";

  private static final Set<String> FORMAT_FIELDS =
      Set.of("locale", "fyStartMonth", "fyStartDay", "firstDayOfWeek", "version");

  private static final String FORECAST_ACCOUNTS = "forecastAccountUids";

  private static final String HOME_PANELS = "homePanels";

  private static final Set<String> FIELDS =
      Set.of(
          "locale",
          "fyStartMonth",
          "fyStartDay",
          "firstDayOfWeek",
          "version",
          FORECAST_ACCOUNTS,
          HOME_PANELS);

  private static final Set<String> PANEL_FIELDS = Set.of("id", "collapsed", "hidden");

  /** What the {@code user_home_panel.panel} column accepts. */
  private static final Pattern PANEL_ID = Pattern.compile("[a-z][a-z0-9-]{0,39}");

  private static final int MAX_HOME_PANELS = 50;

  private static final int MAX_FORECAST_ACCOUNTS = 1_000;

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
      summary =
          "The current user's locale, financial-year start, first day of the week, forecast"
              + " accounts and Home page panels",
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
      summary =
          "Change the current user's settings: the locale and dates, sent together with the version"
              + " read, the forecast accounts, the Home page panels, or several; a part left out is"
              + " kept",
      tags = {"Settings"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = UserSettingsInput.class)}),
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
            status = "409",
            description = "The version sent is stale: refused with STALE, and nothing is written",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void put(Context ctx) {
    DSLContext dsl = ServerApp.dsl(ctx);
    String subject = SignIn.subject(ctx, dsl);
    RequestBody body = RequestBody.read(ctx, FIELDS);
    List<String> forecastUids = body.optionalStrings(FORECAST_ACCOUNTS, MAX_FORECAST_ACCOUNTS);
    List<HomePanel> panels = panels(body);
    // The formatting fields go together; without another part they are what the body is for.
    boolean formats =
        (forecastUids == null && panels == null) || FORMAT_FIELDS.stream().anyMatch(body::given);
    Formats in = formats ? formats(body) : null;
    ctx.json(
        dsl.transactionResult(
            tx -> {
              DSLContext db = tx.dsl();
              if (in != null) {
                save(db, subject, in);
              }
              if (forecastUids != null) {
                saveForecastAccounts(db, subject, forecastUids);
              }
              if (panels != null) {
                savePanels(db, subject, panels);
              }
              return read(db, subject);
            }));
  }

  /** The Home page panels in the body, checked, or null when the body has none. */
  private static List<HomePanel> panels(RequestBody body) {
    if (!body.given(HOME_PANELS)) {
      return null;
    }
    List<RequestBody> given = body.objects(HOME_PANELS, PANEL_FIELDS, MAX_HOME_PANELS);
    List<HomePanel> out = new ArrayList<>(given.size());
    Set<String> ids = new HashSet<>();
    for (int i = 0; i < given.size(); i++) {
      RequestBody p = given.get(i);
      String at = HOME_PANELS + "[" + i + "].";
      String id = p.requiredString("id");
      if (!PANEL_ID.matcher(id).matches() || !ids.add(id)) {
        throw RequestBody.badRequest(at + "id");
      }
      Boolean collapsed = p.optionalBoolean("collapsed");
      if (collapsed == null) {
        throw RequestBody.badRequest(at + "collapsed");
      }
      Boolean hidden = p.optionalBoolean("hidden");
      if (hidden == null) {
        throw RequestBody.badRequest(at + "hidden");
      }
      out.add(new HomePanel(id, collapsed, hidden));
    }
    return out;
  }

  /** The settings dates and amounts are shown with, checked. */
  private record Formats(
      String locale, int fyStartMonth, int fyStartDay, int firstDayOfWeek, long version) {}

  private static Formats formats(RequestBody body) {
    String locale = locale(body.requiredString("locale"));
    int month = (int) inRange(body.requiredLong("fyStartMonth"), 1, 12, "fyStartMonth");
    // 2001 is not a leap year, so 29 February is refused.
    int day =
        (int)
            inRange(
                body.requiredLong("fyStartDay"), 1, Month.of(month).length(false), "fyStartDay");
    int firstDay = (int) inRange(body.requiredLong("firstDayOfWeek"), 1, 7, "firstDayOfWeek");
    return new Formats(locale, month, day, firstDay, body.requiredLong("version"));
  }

  private static void save(DSLContext dsl, String subject, Formats in) {
    // updated_at_ms is the version: the table's trigger moves it on, and the update matches only
    // the
    // one read, so the check and the write are one statement.
    int changed =
        dsl.update(USER_SETTING)
            .set(USER_SETTING.LOCALE, in.locale())
            .set(USER_SETTING.FY_START_MONTH, (long) in.fyStartMonth())
            .set(USER_SETTING.FY_START_DAY, (long) in.fyStartDay())
            .set(USER_SETTING.FIRST_DAY_OF_WEEK, (long) in.firstDayOfWeek())
            .where(
                USER_SETTING.USER_ID.eq(
                    dsl.select(APP_USER.ID).from(APP_USER).where(APP_USER.SUBJECT.eq(subject))))
            .and(USER_SETTING.UPDATED_AT_MS.eq(in.version()))
            .execute();
    if (changed == 0) {
      // Throws NOT_FOUND if the user has no settings; otherwise they have changed since.
      read(dsl, subject);
      throw new ApiException(409, ErrorCode.STALE, Map.of());
    }
  }

  /**
   * Makes these the user's forecast accounts, leaving the rows that stay as they are. A uid that
   * names no account is dropped: the account may have gone since the page listed it.
   */
  private static void saveForecastAccounts(DSLContext dsl, String subject, List<String> uids) {
    // A write comes first, so that the transaction waits for its turn instead of failing.
    dsl.deleteFrom(USER_FORECAST_ACCOUNT)
        .where(
            USER_FORECAST_ACCOUNT.USER_ID.eq(
                dsl.select(APP_USER.ID).from(APP_USER).where(APP_USER.SUBJECT.eq(subject))))
        .and(
            USER_FORECAST_ACCOUNT.ACCOUNT_ID.notIn(
                dsl.select(ACCOUNT.ID).from(ACCOUNT).where(ACCOUNT.UID.in(uids))))
        .execute();
    dsl.insertInto(
            USER_FORECAST_ACCOUNT, USER_FORECAST_ACCOUNT.USER_ID, USER_FORECAST_ACCOUNT.ACCOUNT_ID)
        .select(
            dsl.select(APP_USER.ID, ACCOUNT.ID)
                .from(APP_USER)
                .crossJoin(ACCOUNT)
                .where(APP_USER.SUBJECT.eq(subject))
                .and(ACCOUNT.UID.in(uids)))
        .onConflictDoNothing()
        .execute();
  }

  /** Makes these the user's Home page panels, leaving the rows that do not change as they are. */
  private static void savePanels(DSLContext dsl, String subject, List<HomePanel> panels) {
    // A write comes first, so that the transaction waits for its turn instead of failing.
    dsl.deleteFrom(USER_HOME_PANEL)
        .where(
            USER_HOME_PANEL.USER_ID.eq(
                dsl.select(APP_USER.ID).from(APP_USER).where(APP_USER.SUBJECT.eq(subject))))
        .and(USER_HOME_PANEL.PANEL.notIn(panels.stream().map(HomePanel::id).toList()))
        .execute();
    Long user =
        dsl.select(APP_USER.ID)
            .from(APP_USER)
            .where(APP_USER.SUBJECT.eq(subject))
            .fetchOne(APP_USER.ID);
    for (int i = 0; i < panels.size(); i++) {
      HomePanel p = panels.get(i);
      long position = i;
      long collapsed = p.collapsed() ? 1 : 0;
      long hidden = p.hidden() ? 1 : 0;
      dsl.insertInto(USER_HOME_PANEL)
          .set(USER_HOME_PANEL.USER_ID, user)
          .set(USER_HOME_PANEL.PANEL, p.id())
          .set(USER_HOME_PANEL.SORT_ORDER, position)
          .set(USER_HOME_PANEL.IS_COLLAPSED, collapsed)
          .set(USER_HOME_PANEL.IS_HIDDEN, hidden)
          .onConflict(USER_HOME_PANEL.USER_ID, USER_HOME_PANEL.PANEL)
          .doUpdate()
          .set(USER_HOME_PANEL.SORT_ORDER, position)
          .set(USER_HOME_PANEL.IS_COLLAPSED, collapsed)
          .set(USER_HOME_PANEL.IS_HIDDEN, hidden)
          .where(
              USER_HOME_PANEL
                  .SORT_ORDER
                  .ne(position)
                  .or(USER_HOME_PANEL.IS_COLLAPSED.ne(collapsed))
                  .or(USER_HOME_PANEL.IS_HIDDEN.ne(hidden)))
          .execute();
    }
  }

  /** The user's Home page panels, in order. */
  private static List<HomePanel> homePanels(DSLContext dsl, String subject) {
    return dsl.select(
            USER_HOME_PANEL.PANEL, USER_HOME_PANEL.IS_COLLAPSED, USER_HOME_PANEL.IS_HIDDEN)
        .from(USER_HOME_PANEL)
        .join(APP_USER)
        .on(APP_USER.ID.eq(USER_HOME_PANEL.USER_ID))
        .where(APP_USER.SUBJECT.eq(subject))
        .orderBy(USER_HOME_PANEL.SORT_ORDER, USER_HOME_PANEL.PANEL)
        .fetch(r -> new HomePanel(r.value1(), r.value2() != 0, r.value3() != 0));
  }

  private static long inRange(long value, int min, int max, String field) {
    if (value < min || value > max) {
      throw RequestBody.badRequest(field);
    }
    return value;
  }

  /** The current user's locale tag, or null if the user has no settings. */
  static String currentLocale(Context ctx, DSLContext dsl) {
    String subject = SignIn.subject(ctx, dsl);
    return dsl.select(USER_SETTING.LOCALE)
        .from(USER_SETTING)
        .join(APP_USER)
        .on(APP_USER.ID.eq(USER_SETTING.USER_ID))
        .where(APP_USER.SUBJECT.eq(subject))
        .fetchOne(USER_SETTING.LOCALE);
  }

  private static UserSettings read(DSLContext dsl, String subject) {
    Record5<String, Long, Long, Long, Long> r =
        dsl.select(
                USER_SETTING.LOCALE,
                USER_SETTING.FY_START_MONTH,
                USER_SETTING.FY_START_DAY,
                USER_SETTING.FIRST_DAY_OF_WEEK,
                USER_SETTING.UPDATED_AT_MS)
            .from(USER_SETTING)
            .join(APP_USER)
            .on(APP_USER.ID.eq(USER_SETTING.USER_ID))
            .where(APP_USER.SUBJECT.eq(subject))
            .fetchOne();
    if (r == null) {
      throw notFound();
    }
    return new UserSettings(
        r.value1(),
        r.value2().intValue(),
        r.value3().intValue(),
        r.value4().intValue(),
        forecastAccounts(dsl, subject),
        homePanels(dsl, subject),
        r.value5());
  }

  /**
   * The accounts the user picked, in display order. Closed ones are among them, so that a choice
   * whose accounts have all closed is not taken for the default set.
   */
  private static List<String> forecastAccounts(DSLContext dsl, String subject) {
    return dsl.select(ACCOUNT.UID)
        .from(USER_FORECAST_ACCOUNT)
        .join(APP_USER)
        .on(APP_USER.ID.eq(USER_FORECAST_ACCOUNT.USER_ID))
        .join(ACCOUNT)
        .on(ACCOUNT.ID.eq(USER_FORECAST_ACCOUNT.ACCOUNT_ID))
        .where(APP_USER.SUBJECT.eq(subject))
        .orderBy(ACCOUNT.SORT_ORDER, ACCOUNT.NAME, ACCOUNT.ID)
        .fetch(ACCOUNT.UID);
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

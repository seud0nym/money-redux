package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.APP_USER;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_FORECAST_ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_HOME_PANEL;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_SETTING;

import java.time.temporal.WeekFields;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * The people who use a book and their settings (docs/schema-design.md, section 3.1 and decision
 * D17). A user and its {@code user_setting} row are made on first use, not with the book: the
 * server ensures the {@link #LOCAL} user whenever it opens a book, so a book made empty and a book
 * made by a Money import both get one; in server mode, each user is ensured at their first sign-in,
 * with a copy of that user's settings.
 */
public final class Users {

  /**
   * The subject of standalone's single user. In server mode nobody is this user: its settings are
   * the household's, which a new user starts with, and it is there for a book moved to standalone.
   */
  public static final String LOCAL = "local";

  /** Financial-year start by region, as month and day; any other region starts on 1 January. */
  private static final Map<String, int[]> FY_START =
      Map.of("AU", new int[] {7, 1}, "NZ", new int[] {4, 1}, "GB", new int[] {4, 6});

  private Users() {}

  /**
   * Makes sure the user with this subject exists and has its settings, all or nothing. An existing
   * user or settings row is never changed: the display name and locale are used only for rows this
   * call makes.
   *
   * @param subject {@link #LOCAL}, a local account's name in lower case, or an OIDC user's prefixed
   *     {@code sub}
   * @param displayName the name for a new user
   * @param locale a BCP 47 tag the new settings' defaults come from; null or not a language means
   *     {@code en}
   * @return the user's {@code app_user.id}
   * @throws IllegalArgumentException if the subject or display name is null or blank
   * @throws BookException {@code USER_SETUP_FAILED} on a database error; nothing is kept
   */
  public static long ensure(DSLContext dsl, String subject, String displayName, String locale) {
    if (subject == null || subject.isBlank()) {
      throw new IllegalArgumentException("subject");
    }
    if (displayName == null || displayName.isBlank()) {
      throw new IllegalArgumentException("displayName");
    }
    Locale settingsLocale = settingsLocale(locale);
    int[] fy = FY_START.getOrDefault(settingsLocale.getCountry(), new int[] {1, 1});
    try {
      Long ready = ready(dsl, subject);
      if (ready != null) {
        return ready;
      }
      return make(
          dsl,
          subject,
          displayName,
          settingsLocale.toLanguageTag(),
          fy[0],
          fy[1],
          WeekFields.of(settingsLocale).getFirstDayOfWeek().getValue(),
          null);
    } catch (DataAccessException e) {
      // The message can echo SQL with bound values (the subject and name), so only the reason is
      // kept.
      throw new BookException(BookException.Reason.USER_SETUP_FAILED, e);
    }
  }

  /**
   * Makes sure someone who signed in to server mode has a user and settings: at first a copy of the
   * {@link #LOCAL} user's settings, forecast accounts included, so that nobody's dates or language
   * change when a household starts to sign in, or the defaults if the book has no such user.
   * Existing rows are never changed, the {@link #LOCAL} user's included.
   *
   * @param subject the account's name in lower case, or an OIDC user's prefixed {@code sub}
   * @param displayName the account's name, or the provider's for the user
   * @throws BookException {@code USER_SETUP_FAILED} on a database error; nothing is kept
   */
  public static void ensureSignedIn(DSLContext dsl, String subject, String displayName) {
    try {
      if (ready(dsl, subject) != null) {
        return;
      }
      // Read before the transaction, so that it starts with a write and waits for its turn.
      var household =
          dsl.select(
                  USER_SETTING.LOCALE,
                  USER_SETTING.FY_START_MONTH,
                  USER_SETTING.FY_START_DAY,
                  USER_SETTING.FIRST_DAY_OF_WEEK)
              .from(USER_SETTING)
              .join(APP_USER)
              .on(APP_USER.ID.eq(USER_SETTING.USER_ID))
              .where(APP_USER.SUBJECT.eq(LOCAL))
              .fetchOne();
      if (household == null) {
        ensure(dsl, subject, displayName, null);
        return;
      }
      make(
          dsl,
          subject,
          displayName,
          household.value1(),
          household.value2(),
          household.value3(),
          household.value4(),
          LOCAL);
    } catch (DataAccessException e) {
      throw new BookException(BookException.Reason.USER_SETUP_FAILED, e);
    }
  }

  /**
   * The id of a user that already has its settings, else null. Such a user needs no write, so a
   * book that is ready opens without waiting for SQLite's write lock.
   */
  private static Long ready(DSLContext dsl, String subject) {
    return dsl.select(APP_USER.ID)
        .from(APP_USER)
        .join(USER_SETTING)
        .on(USER_SETTING.USER_ID.eq(APP_USER.ID))
        .where(APP_USER.SUBJECT.eq(subject))
        .fetchOne(APP_USER.ID);
  }

  /**
   * Makes the rows that are missing, in one transaction; returns the user's id. New settings start
   * with the forecast accounts of the user {@code settingsFrom}, or with none, the default set.
   */
  private static long make(
      DSLContext dsl,
      String subject,
      String displayName,
      String locale,
      long fyStartMonth,
      long fyStartDay,
      long firstDayOfWeek,
      String settingsFrom) {
    return dsl.transactionResult(
        cfg -> {
          DSLContext tx = cfg.dsl();
          tx.insertInto(APP_USER)
              .set(APP_USER.UID, Uid.next())
              .set(APP_USER.SUBJECT, subject)
              .set(APP_USER.DISPLAY_NAME, displayName)
              .onConflict(APP_USER.SUBJECT)
              .doNothing()
              .execute();
          long id = tx.fetchValue(APP_USER.ID, APP_USER.SUBJECT.eq(subject));
          int made =
              tx.insertInto(USER_SETTING)
                  .set(USER_SETTING.USER_ID, id)
                  .set(USER_SETTING.LOCALE, locale)
                  .set(USER_SETTING.FY_START_MONTH, fyStartMonth)
                  .set(USER_SETTING.FY_START_DAY, fyStartDay)
                  .set(USER_SETTING.FIRST_DAY_OF_WEEK, firstDayOfWeek)
                  .onConflict(USER_SETTING.USER_ID)
                  .doNothing()
                  .execute();
          if (made == 1 && settingsFrom != null) {
            tx.insertInto(
                    USER_FORECAST_ACCOUNT,
                    USER_FORECAST_ACCOUNT.USER_ID,
                    USER_FORECAST_ACCOUNT.ACCOUNT_ID)
                .select(
                    tx.select(DSL.val(id), USER_FORECAST_ACCOUNT.ACCOUNT_ID)
                        .from(USER_FORECAST_ACCOUNT)
                        .join(APP_USER)
                        .on(APP_USER.ID.eq(USER_FORECAST_ACCOUNT.USER_ID))
                        .where(APP_USER.SUBJECT.eq(settingsFrom)))
                .execute();
            tx.insertInto(
                    USER_HOME_PANEL,
                    USER_HOME_PANEL.USER_ID,
                    USER_HOME_PANEL.PANEL,
                    USER_HOME_PANEL.SORT_ORDER,
                    USER_HOME_PANEL.IS_COLLAPSED,
                    USER_HOME_PANEL.IS_HIDDEN)
                .select(
                    tx.select(
                            DSL.val(id),
                            USER_HOME_PANEL.PANEL,
                            USER_HOME_PANEL.SORT_ORDER,
                            USER_HOME_PANEL.IS_COLLAPSED,
                            USER_HOME_PANEL.IS_HIDDEN)
                        .from(USER_HOME_PANEL)
                        .join(APP_USER)
                        .on(APP_USER.ID.eq(USER_HOME_PANEL.USER_ID))
                        .where(APP_USER.SUBJECT.eq(settingsFrom)))
                .execute();
          }
          return id;
        });
  }

  /**
   * The names of the users whose subject starts with {@code prefix}, by subject, in the order made.
   */
  public static Map<String, String> withSubjectsLike(DSLContext dsl, String prefix) {
    Map<String, String> out = new LinkedHashMap<>();
    dsl.select(APP_USER.SUBJECT, APP_USER.DISPLAY_NAME)
        .from(APP_USER)
        // Not LIKE, which ignores case.
        .where(DSL.substring(APP_USER.SUBJECT, 1, prefix.length()).eq(prefix))
        .orderBy(APP_USER.ID)
        .forEach(r -> out.put(r.value1(), r.value2()));
    return out;
  }

  /** The tag's language, script and region only; {@code en} when it names no language. */
  static Locale settingsLocale(String tag) {
    Locale parsed = tag == null ? Locale.ROOT : Locale.forLanguageTag(tag.strip());
    if (parsed.getLanguage().isEmpty()) {
      return Locale.ENGLISH;
    }
    return new Locale.Builder()
        .setLanguage(parsed.getLanguage())
        .setScript(parsed.getScript())
        .setRegion(parsed.getCountry())
        .build();
  }
}

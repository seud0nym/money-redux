package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.APP_USER;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_SETTING;

import java.time.temporal.WeekFields;
import java.util.Locale;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/**
 * The people who use a book and their settings (docs/schema-design.md, section 3.1 and decision
 * D17). A user and its {@code user_setting} row are made on first use, not with the book: in v0.1,
 * which has no login, the server ensures the {@link #LOCAL} user whenever it opens a book, so a
 * book made empty and a book made by a Money import both get one; with login, a user is ensured at
 * their first sign-in.
 */
public final class Users {

  /** The subject of the single user in v0.1, in both modes, until login exists. */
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
   * @param subject {@link #LOCAL}, or later a local account name or OIDC {@code sub}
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
    try {
      // A user that already has its settings needs no write, so a book that is ready opens
      // without waiting for SQLite's write lock.
      Long ready =
          dsl.select(APP_USER.ID)
              .from(APP_USER)
              .join(USER_SETTING)
              .on(USER_SETTING.USER_ID.eq(APP_USER.ID))
              .where(APP_USER.SUBJECT.eq(subject))
              .fetchOne(APP_USER.ID);
      if (ready != null) {
        return ready;
      }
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
            int[] fy = FY_START.getOrDefault(settingsLocale.getCountry(), new int[] {1, 1});
            tx.insertInto(USER_SETTING)
                .set(USER_SETTING.USER_ID, id)
                .set(USER_SETTING.LOCALE, settingsLocale.toLanguageTag())
                .set(USER_SETTING.FY_START_MONTH, (long) fy[0])
                .set(USER_SETTING.FY_START_DAY, (long) fy[1])
                .set(
                    USER_SETTING.FIRST_DAY_OF_WEEK,
                    (long) WeekFields.of(settingsLocale).getFirstDayOfWeek().getValue())
                .onConflict(USER_SETTING.USER_ID)
                .doNothing()
                .execute();
            return id;
          });
    } catch (DataAccessException e) {
      // The message can echo SQL with bound values (the subject and name), so only the reason is
      // kept.
      throw new BookException(BookException.Reason.USER_SETUP_FAILED, e);
    }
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

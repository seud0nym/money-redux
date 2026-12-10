package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.APP_USER;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_SETTING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.BookException.Reason;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** Making sure the user and their settings exist. Synthetic names only. */
class UsersTest {

  @TempDir Path tmp;
  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private Book book;

  @BeforeEach
  void setUp() {
    Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("users.sqlite"), log);
  }

  @AfterEach
  void tearDown() {
    book.close();
  }

  private void assertNothingKept() {
    assertEquals(0, book.dsl().fetchCount(APP_USER));
    assertEquals(0, book.dsl().fetchCount(USER_SETTING));
  }

  @Test
  void localSubjectIsLocal() {
    assertEquals("local", Users.LOCAL);
  }

  @Test
  void happyPathInsertsTheUserAndSettingsAndReturnsTheId() {
    long id = Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_DISPLAY", "en-AU");
    assertEquals(1, book.dsl().fetchCount(APP_USER));
    assertEquals(1, book.dsl().fetchCount(USER_SETTING));
    var user = book.dsl().selectFrom(APP_USER).fetchOne();
    assertEquals(id, user.getId());
    assertEquals("CANARY_SUBJECT", user.getSubject());
    assertEquals("CANARY_DISPLAY", user.getDisplayName());
    assertTrue(
        user.getUid()
            .matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
    var s = book.dsl().selectFrom(USER_SETTING).fetchOne();
    assertEquals(id, s.getUserId());
    assertEquals("en-AU", s.getLocale());
    assertEquals(7L, s.getFyStartMonth());
    assertEquals(1L, s.getFyStartDay());
    assertEquals(1L, s.getFirstDayOfWeek());
  }

  @Test
  void aUserThatHasItsSettingsNeedsNoWrite() {
    long first = Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_DISPLAY", "en-AU");
    // Any insert now fails, so a second call succeeds only if it writes nothing.
    book.dsl()
        .execute(
            "create trigger t_no_user before insert on app_user"
                + " begin select raise(abort, 'CANARY_FAIL'); end");
    book.dsl()
        .execute(
            "create trigger t_no_setting before insert on user_setting"
                + " begin select raise(abort, 'CANARY_FAIL'); end");
    assertEquals(first, Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_DISPLAY", "en-AU"));
  }

  @Test
  void secondCallReturnsTheSameIdAndChangesNothing() {
    long first = Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_FIRST", "en-AU");
    var userBefore = book.dsl().selectFrom(APP_USER).fetchOne();
    var settingBefore = book.dsl().selectFrom(USER_SETTING).fetchOne();
    long second = Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_SECOND", "en-US");
    assertEquals(first, second);
    assertEquals(1, book.dsl().fetchCount(APP_USER));
    assertEquals(1, book.dsl().fetchCount(USER_SETTING));
    assertEquals(userBefore, book.dsl().selectFrom(APP_USER).fetchOne());
    assertEquals(settingBefore, book.dsl().selectFrom(USER_SETTING).fetchOne());
    assertEquals("CANARY_FIRST", book.dsl().fetchValue(APP_USER.DISPLAY_NAME));
    assertEquals("en-AU", book.dsl().fetchValue(USER_SETTING.LOCALE));
  }

  @Test
  void aDifferentSubjectMakesAnotherUser() {
    long a = Users.ensure(book.dsl(), "CANARY_SUBJECT_A", "A", "en");
    long b = Users.ensure(book.dsl(), "CANARY_SUBJECT_B", "B", "en");
    assertTrue(a != b);
    assertEquals(2, book.dsl().fetchCount(APP_USER));
    assertEquals(2, book.dsl().fetchCount(USER_SETTING));
  }

  @Test
  void aMissingSettingsRowIsAddedForAnExistingUserAndTheUserIsUntouched() {
    String uid = Uid.next();
    long id =
        book.dsl()
            .insertInto(APP_USER)
            .set(APP_USER.UID, uid)
            .set(APP_USER.SUBJECT, "CANARY_SUBJECT")
            .set(APP_USER.DISPLAY_NAME, "CANARY_EXISTING")
            .returning(APP_USER.ID)
            .fetchOne()
            .getId();
    long returned = Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_OTHER", "en-NZ");
    assertEquals(id, returned);
    assertEquals(1, book.dsl().fetchCount(APP_USER));
    assertEquals(uid, book.dsl().fetchValue(APP_USER.UID));
    assertEquals("CANARY_EXISTING", book.dsl().fetchValue(APP_USER.DISPLAY_NAME));
    var s = book.dsl().selectFrom(USER_SETTING).fetchOne();
    assertEquals(id, s.getUserId());
    assertEquals("en-NZ", s.getLocale());
    assertEquals(4L, s.getFyStartMonth());
    assertEquals(1L, s.getFyStartDay());
  }

  @ParameterizedTest
  @CsvSource({
    "en-AU,en-AU,7,1,1",
    "en-NZ,en-NZ,4,1,1",
    "en-GB,en-GB,4,6,1",
    "en-US,en-US,1,1,7",
    "en,en,1,1,7", // CLDR reads a bare "en" as en-US, whose week starts on Sunday
    "fr-FR,fr-FR,1,1,1",
    "zh-Hant-TW,zh-Hant-TW,1,1,7",
    "en-AU-u-ca-gregory,en-AU,7,1,1"
  })
  void settingsDefaultsComeFromTheLocale(
      String tag, String stored, long month, long day, long firstDay) {
    Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_DISPLAY", tag);
    var s = book.dsl().selectFrom(USER_SETTING).fetchOne();
    assertEquals(stored, s.getLocale());
    assertEquals(month, s.getFyStartMonth());
    assertEquals(day, s.getFyStartDay());
    assertEquals(
        java.time.temporal.WeekFields.of(java.util.Locale.forLanguageTag(tag))
            .getFirstDayOfWeek()
            .getValue(),
        s.getFirstDayOfWeek());
    if (!tag.equals("en-AU-u-ca-gregory")) {
      assertEquals(firstDay, s.getFirstDayOfWeek());
    }
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"   ", "und", "!!not a tag!!", "xx_$$"})
  void aMissingOrUnusableLocaleFallsBackToEnglish(String tag) {
    Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_DISPLAY", tag);
    var s = book.dsl().selectFrom(USER_SETTING).fetchOne();
    assertEquals("en", s.getLocale());
    assertEquals(1L, s.getFyStartMonth());
    assertEquals(1L, s.getFyStartDay());
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"  ", "\t"})
  void blankOrNullSubjectIsRefusedAndLeavesNothing(String subject) {
    assertThrows(
        IllegalArgumentException.class,
        () -> Users.ensure(book.dsl(), subject, "CANARY_DISPLAY", "en"));
    assertNothingKept();
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"  ", "\t"})
  void blankOrNullDisplayNameIsRefusedAndLeavesNothing(String displayName) {
    assertThrows(
        IllegalArgumentException.class,
        () -> Users.ensure(book.dsl(), "CANARY_SUBJECT", displayName, "en"));
    assertNothingKept();
  }

  @Test
  void aFailingSettingsInsertRollsTheUserBackWithATypedReasonAndNoMessage() {
    book.dsl()
        .execute(
            "create trigger t_fail before insert on user_setting begin"
                + " select raise(abort, 'CANARY_FAIL'); end");
    BookException e =
        assertThrows(
            BookException.class,
            () -> Users.ensure(book.dsl(), "CANARY_SUBJECT", "CANARY_DISPLAY", "en"));
    assertEquals(Reason.USER_SETUP_FAILED, e.reason());
    assertNull(e.getMessage());
    assertNothingKept();
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY_FAIL"));
  }

  @Test
  void subjectAndDisplayNameNeverAppearInTheLog() {
    Users.ensure(book.dsl(), "CANARY_SUBJECT_LOG", "CANARY_DISPLAY_LOG", "en-AU");
    Users.ensure(book.dsl(), "CANARY_SUBJECT_LOG", "CANARY_DISPLAY_LOG", "en-AU");
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.contains("CANARY_SUBJECT_LOG"));
    assertFalse(logged.contains("CANARY_DISPLAY_LOG"));
  }
}

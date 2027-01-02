package io.github.seud0nym.moneyredux.server.standalone;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class FailureNoticeTest {

  private static final String CANARY = "CANARY_NOTICE_FAILURE_217";

  private final ByteArrayOutputStream logged = new ByteArrayOutputStream();
  private final List<String> shown = new ArrayList<>();

  private void show(
      boolean openWindow, StandaloneException.Reason reason, String os, boolean headless) {
    try (Log log = Log.consoleOnly(new PrintStream(logged, true, UTF_8))) {
      FailureNotice.show(
          openWindow,
          reason,
          log,
          os,
          () -> headless,
          (title, message) -> shown.add(title + "\n" + message));
    }
  }

  @ParameterizedTest
  @EnumSource(StandaloneException.Reason.class)
  void everyReasonShowsAMessageWithoutAPath(StandaloneException.Reason reason) {
    show(true, reason, "Linux", false);

    assertEquals(1, shown.size());
    String message = shown.get(0);
    assertFalse(message.contains("/"), message);
    assertFalse(message.contains("\\"), message);
    assertFalse(message.contains("Exception"), message);
    if (reason == StandaloneException.Reason.NO_BROWSER) {
      assertTrue(message.contains("Google Chrome or Chromium"), message);
    } else {
      assertTrue(message.contains("log folder"), message);
    }
  }

  @Test
  void withoutABrowserTheMessageNamesTheOneTheSystemUses() {
    show(true, StandaloneException.Reason.NO_BROWSER, "Windows 11", false);
    show(true, StandaloneException.Reason.NO_BROWSER, "Mac OS X", false);

    assertTrue(shown.get(0).contains("Microsoft Edge"), shown.get(0));
    assertTrue(shown.get(1).contains("Google Chrome or Chromium"), shown.get(1));
  }

  @Test
  void nothingIsShownWithOpenWindowFalseOrWithoutAScreen() {
    show(false, StandaloneException.Reason.NO_BROWSER, "Linux", false);
    show(true, StandaloneException.Reason.NO_BROWSER, "Linux", true);

    assertTrue(shown.isEmpty());
    assertEquals("", logged.toString(UTF_8));
  }

  @Test
  void aWindowThatCannotBeShownIsLoggedWithoutItsMessage() {
    try (Log log = Log.consoleOnly(new PrintStream(logged, true, UTF_8))) {
      FailureNotice.show(
          true,
          StandaloneException.Reason.START_FAILED,
          log,
          "Linux",
          () -> false,
          (title, message) -> {
            throw new IllegalStateException(CANARY);
          });
    }

    String output = logged.toString(UTF_8);
    assertTrue(output.contains("event=standalone.notice_failed"), output);
    assertFalse(output.contains(CANARY), output);
  }

  @Test
  void theBundleHasEveryMessageThatCanBeChosen() {
    ResourceBundle text = ResourceBundle.getBundle(FailureNotice.BUNDLE);
    for (StandaloneException.Reason reason : StandaloneException.Reason.values()) {
      for (String os : new String[] {"Windows 11", "Linux"}) {
        assertFalse(text.getString(FailureNotice.key(reason, os)).isBlank());
      }
    }
  }
}

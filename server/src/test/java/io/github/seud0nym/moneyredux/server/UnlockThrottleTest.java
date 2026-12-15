package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The unlock throttle's rules, with a fake clock. Synthetic client names. */
class UnlockThrottleTest {

  private static final long SECOND = Duration.ofSeconds(1).toNanos();

  private final AtomicLong now = new AtomicLong(1_000_000L * SECOND);
  private final UnlockThrottle throttle = new UnlockThrottle(now::get);

  private void advanceMillis(long ms) {
    now.addAndGet(Duration.ofMillis(ms).toNanos());
  }

  private void fail(String client, int times) {
    for (int i = 0; i < times; i++) {
      throttle.failed(client, false);
    }
  }

  private void assertWait(String client, boolean exempt, int seconds) {
    ApiException e = assertThrows(ApiException.class, () -> throttle.check(client, exempt));
    assertEquals(429, e.status());
    assertEquals(ErrorCode.UNLOCK_THROTTLED, e.code());
    assertEquals(Map.of("retryAfterSeconds", Integer.toString(seconds)), e.params());
  }

  @Test
  void aClientWithNoFailuresIsNotHeld() {
    assertDoesNotThrow(() -> throttle.check("client-a", false));
  }

  @Test
  void failedReturnsTheClientsConsecutiveFailures() {
    assertEquals(1, throttle.failed("client-a", false));
    assertEquals(2, throttle.failed("client-a", false));
    assertEquals(1, throttle.failed("client-b", false));
    assertEquals(3, throttle.failed("client-a", false));
  }

  @Test
  void theFirstFourFailuresCostNothing() {
    for (int i = 0; i < 4; i++) {
      throttle.failed("client-a", false);
      assertDoesNotThrow(() -> throttle.check("client-a", false));
    }
  }

  @Test
  void theFifthFailureCostsOneSecondCountedFromThatFailure() {
    fail("client-a", 5);
    assertWait("client-a", false, 1);
    advanceMillis(999);
    assertWait("client-a", false, 1);
    advanceMillis(1);
    assertDoesNotThrow(() -> throttle.check("client-a", false));
  }

  @Test
  void theRetryAfterIsRoundedUpToWholeSeconds() {
    fail("client-a", 6);
    advanceMillis(500);
    assertWait("client-a", false, 2);
    advanceMillis(500);
    assertWait("client-a", false, 1);
    advanceMillis(1);
    assertWait("client-a", false, 1);
    advanceMillis(999);
    assertDoesNotThrow(() -> throttle.check("client-a", false));
  }

  @Test
  void theWaitAfterFailureNIsTwoToTheNMinusFiveSeconds() {
    int[] expected = {1, 2, 4, 8, 16, 32, 64, 128, 256};
    // Exempt clients, so that the global ceiling (30 failures a minute) does not join in.
    for (int i = 0; i < expected.length; i++) {
      String client = "client-n" + i;
      for (int f = 0; f < 5 + i; f++) {
        throttle.failed(client, true);
      }
      assertWait(client, true, expected[i]);
    }
  }

  @Test
  void theWaitIsCappedAtThreeHundredSeconds() {
    fail("client-a", 14);
    assertWait("client-a", false, 300);
    fail("client-b", 40);
    assertWait("client-b", false, 300);
    advanceMillis(300_000);
    assertDoesNotThrow(() -> throttle.check("client-b", false));
  }

  @Test
  void aSuccessResetsThatClientsCount() {
    fail("client-a", 6);
    fail("client-b", 6);
    throttle.succeeded("client-a");
    assertDoesNotThrow(() -> throttle.check("client-a", false));
    assertEquals(1, throttle.failed("client-a", false));
    assertWait("client-b", false, 2);
  }

  @Test
  void clientsAreHeldIndependently() {
    fail("client-a", 5);
    assertWait("client-a", false, 1);
    assertDoesNotThrow(() -> throttle.check("client-b", false));
  }

  @Test
  void theRulePerClientAppliesToExemptClientsToo() {
    for (int i = 0; i < 5; i++) {
      throttle.failed("loopback", true);
    }
    assertWait("loopback", true, 1);
    advanceMillis(1000);
    assertDoesNotThrow(() -> throttle.check("loopback", true));
  }

  @Test
  void thirtyFailuresFromNonExemptClientsInAMinuteHoldAnotherNonExemptClient() {
    for (int i = 0; i < 30; i++) {
      throttle.failed("client-" + i, false);
    }
    assertWait("fresh-client", false, 60);
    advanceMillis(10_000);
    assertWait("fresh-client", false, 50);
    advanceMillis(49_500);
    assertWait("fresh-client", false, 1);
    advanceMillis(500);
    assertDoesNotThrow(() -> throttle.check("fresh-client", false));
  }

  @Test
  void twentyNineFailuresFromNonExemptClientsHoldNobody() {
    for (int i = 0; i < 29; i++) {
      throttle.failed("client-" + i, false);
    }
    assertDoesNotThrow(() -> throttle.check("fresh-client", false));
  }

  @Test
  void failuresOlderThanAMinuteLeaveTheCeilingCount() {
    for (int i = 0; i < 15; i++) {
      throttle.failed("old-" + i, false);
    }
    advanceMillis(30_000);
    for (int i = 0; i < 15; i++) {
      throttle.failed("new-" + i, false);
    }
    assertWait("fresh-client", false, 30);
    advanceMillis(30_000);
    assertDoesNotThrow(() -> throttle.check("fresh-client", false));
  }

  @Test
  void exemptClientsAreNotHeldByTheCeiling() {
    for (int i = 0; i < 30; i++) {
      throttle.failed("client-" + i, false);
    }
    assertDoesNotThrow(() -> throttle.check("loopback", true));
  }

  @Test
  void failuresFromExemptClientsDoNotCountTowardTheCeiling() {
    for (int i = 0; i < 100; i++) {
      throttle.failed("loopback-" + i, true);
    }
    assertDoesNotThrow(() -> throttle.check("fresh-client", false));
    for (int i = 0; i < 29; i++) {
      throttle.failed("client-" + i, false);
    }
    assertDoesNotThrow(() -> throttle.check("fresh-client", false));
  }

  @Test
  void aHeldByCeilingClientIsReleasedByTheClockAlone() {
    for (int i = 0; i < 30; i++) {
      throttle.failed("client-" + i, false);
    }
    advanceMillis(60_000);
    assertDoesNotThrow(() -> throttle.check("client-0", false));
  }
}

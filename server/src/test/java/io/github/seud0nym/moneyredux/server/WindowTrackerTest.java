package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.seud0nym.moneyredux.server.standalone.OpenWindows;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class WindowTrackerTest {

  private static final Duration LONG = Duration.ofSeconds(30);

  private final AtomicInteger idle = new AtomicInteger();
  private WindowTracker tracker;

  @AfterEach
  void close() {
    if (tracker != null) {
      tracker.close();
    }
  }

  private WindowTracker standalone(Duration grace, Duration firstConnect) {
    tracker = WindowTracker.withIdleShutdown(grace, firstConnect, idle::incrementAndGet);
    tracker.awaitFirstWindow();
    return tracker;
  }

  private static void sleep(long ms) throws InterruptedException {
    Thread.sleep(ms);
  }

  private static void awaitAtLeast(IntSupplier value, int expected) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (value.getAsInt() < expected) {
      if (System.nanoTime() > deadline) {
        fail("timed out waiting for " + expected + ", have " + value.getAsInt());
      }
      Thread.sleep(10);
    }
  }

  @Test
  void expectWindowNeverShortensTheFirstConnectAllowance() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(100), Duration.ofMillis(800));
    t.expectWindow();
    sleep(400);
    assertEquals(0, idle.get(), "the first window's allowance was cut to the grace");
    awaitAtLeast(idle::get, 1);
  }

  @Test
  void expectWindowReportsFalseOnceTheIdleActionHasStarted() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(100), Duration.ofMillis(100));
    assertTrue(t.expectWindow());
    awaitAtLeast(idle::get, 1);
    assertFalse(t.expectWindow());
    sleep(300);
    assertEquals(1, idle.get());
  }

  @Test
  void aWindowAnnouncedAheadIsExpectedButNotTimedUntilItsLaunchCode() throws Exception {
    // Not the helper, which starts the first window's allowance.
    tracker = WindowTracker.withIdleShutdown(LONG, Duration.ofMillis(200), idle::incrementAndGet);
    WindowTracker t = tracker;
    t.announceWindow();
    sleep(500);
    assertEquals(new OpenWindows(0, true), t.openWindows());
    assertEquals(0, idle.get(), "nothing is timed yet");
    assertTrue(t.expectWindow());
    awaitAtLeast(idle::get, 1);
    assertEquals(new OpenWindows(0, false), t.openWindows());
  }

  @Test
  void anAnnouncedWindowIsExpectedUntilItConnectsOrItsAllowanceEnds() throws Exception {
    WindowTracker t = standalone(LONG, Duration.ofMillis(300));
    assertEquals(new OpenWindows(0, false), t.openWindows(), "none announced");
    t.expectWindow();
    assertEquals(new OpenWindows(0, true), t.openWindows());
    t.opened();
    assertEquals(new OpenWindows(1, false), t.openWindows(), "it connected");
    t.expectWindow();
    assertEquals(new OpenWindows(1, true), t.openWindows(), "another one");
    sleep(400);
    assertEquals(new OpenWindows(1, false), t.openWindows(), "it never came");
  }

  @Test
  void onIdleRunsOnceAfterTheLastWindowClosesAndTheGracePasses() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(200), LONG);
    t.opened();
    t.closed();
    assertEquals(0, idle.get(), "must not run before the grace has passed");
    awaitAtLeast(idle::get, 1);
    sleep(500);
    assertEquals(1, idle.get(), "must run once only");
  }

  @Test
  void aWindowOpeningInsideTheGraceCancelsTheShutdown() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(300), LONG);
    t.opened();
    t.closed();
    sleep(100);
    t.opened();
    sleep(600);
    assertEquals(0, idle.get());
    assertEquals(1, t.open());
  }

  @Test
  void aSecondCloseAfterAReopenStartsAFreshGrace() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(200), LONG);
    t.opened();
    t.closed();
    t.opened();
    t.closed();
    awaitAtLeast(idle::get, 1);
  }

  @Test
  void expectWindowWhileIdleGivesTheComingWindowTheFirstConnectAllowance() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(300), Duration.ofMillis(900));
    t.opened();
    t.closed();
    sleep(150);
    t.expectWindow();
    sleep(450); // 600 ms after the close: the grace is long over, the window's allowance is not
    assertEquals(0, idle.get());
    awaitAtLeast(idle::get, 1);
  }

  @Test
  void aWindowAnnouncedWhileAnotherIsOpenKeepsItsAllowanceWhenThatOneCloses() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(100), Duration.ofMillis(900));
    t.opened();
    t.expectWindow(); // a second launch's code, while the first window is still open
    t.closed(); // the first window closes before the second connects
    sleep(400);
    assertEquals(0, idle.get(), "the announced window lost its allowance to the grace");
    t.opened();
    t.closed(); // once it has connected, a close waits the ordinary grace
    awaitAtLeast(idle::get, 1);
  }

  @Test
  void withNoWindowEverItRunsAfterTheFirstConnectAllowance() throws Exception {
    standalone(Duration.ofSeconds(30), Duration.ofMillis(200));
    awaitAtLeast(idle::get, 1);
  }

  @Test
  void theFirstConnectAllowanceDoesNotApplyOnceAWindowHasConnected() throws Exception {
    WindowTracker t = standalone(Duration.ofSeconds(30), Duration.ofMillis(200));
    t.opened();
    sleep(600);
    assertEquals(0, idle.get());
  }

  @Test
  void itNeverRunsWhileAWindowIsOpen() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(100), Duration.ofMillis(100));
    t.opened();
    sleep(600);
    assertEquals(0, idle.get());
    assertEquals(1, t.open());
  }

  @Test
  void itWaitsForEveryWindowToClose() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(150), LONG);
    t.opened();
    t.opened();
    assertEquals(2, t.open());
    t.closed();
    assertEquals(1, t.open());
    sleep(500);
    assertEquals(0, idle.get());
    t.closed();
    assertEquals(0, t.open());
    awaitAtLeast(idle::get, 1);
  }

  @Test
  void closingTheTrackerCancelsAPendingIdleAction() throws Exception {
    WindowTracker t = standalone(Duration.ofMillis(150), LONG);
    t.opened();
    t.closed();
    t.close();
    sleep(500);
    assertEquals(0, idle.get());
  }

  @Test
  void countingTrackerCountsOpenWindows() {
    tracker = WindowTracker.counting();
    assertEquals(0, tracker.open());
    tracker.opened();
    tracker.opened();
    assertEquals(2, tracker.open());
    tracker.closed();
    assertEquals(1, tracker.open());
    tracker.closed();
    assertEquals(0, tracker.open());
  }

  @Test
  void countingTrackerNeverRunsAnything() throws Exception {
    tracker = WindowTracker.counting();
    tracker.opened();
    tracker.closed();
    tracker.expectWindow();
    sleep(300);
    assertEquals(0, tracker.open());
    assertEquals(0, idle.get());
  }
}

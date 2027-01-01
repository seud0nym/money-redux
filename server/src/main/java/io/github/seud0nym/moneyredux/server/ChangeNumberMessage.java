package io.github.seud0nym.moneyredux.server;

import java.time.LocalDate;

/**
 * Where the count of changes to a book's data stands: {@code
 * {"type":"changeNumber","number":n,"day":"2025-01-31"}}. Sent to a window as it connects, when the
 * book opens, and after each change. Messages are not replayed, so a window that reconnects
 * compares this with the number it had when it last read everything, and reads the data again only
 * if they differ. The day is the server's, by the clock that decides what is due: a new one counts
 * as a change too. The number starts at the time the server first served the book, so a restart
 * gives none a window already knows. It says how often something was written, and nothing of what.
 */
public record ChangeNumberMessage(String type, long number, String day) {

  /** The WebSocket message type. */
  static final String WS_TYPE = "changeNumber";

  static ChangeNumberMessage of(long number, LocalDate day) {
    return new ChangeNumberMessage(WS_TYPE, number, day.toString());
  }
}

package io.github.seud0nym.moneyredux.server;

/**
 * Where the count of changes to a book's data stands: {@code {"type":"changeNumber","number":n}}.
 * Sent to a window as it connects, when the book opens, and after each change. Messages are not
 * replayed, so a window that reconnects compares this with the last number it heard, and reads the
 * data again only if they differ. The number starts at the time the server first served the book,
 * so a restart gives none a window already knows. It says how often something was written, and
 * nothing of what.
 */
public record ChangeNumberMessage(String type, long number) {

  /** The WebSocket message type. */
  static final String WS_TYPE = "changeNumber";

  static ChangeNumberMessage of(long number) {
    return new ChangeNumberMessage(WS_TYPE, number);
  }
}

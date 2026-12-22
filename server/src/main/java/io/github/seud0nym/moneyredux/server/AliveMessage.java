package io.github.seud0nym.moneyredux.server;

/**
 * Sent to every window at a fixed interval, whatever the book's state, with nothing in it: {@code
 * {"type":"alive"}}. The server's pings do not reach a page's script, so this is how a window tells
 * a quiet connection from a dead one, over which it would not hear that the book was locked
 * (docs/schema-design.md D18.4).
 */
public record AliveMessage(String type) {

  /** The WebSocket message type. */
  static final String WS_TYPE = "alive";

  static final AliveMessage ALIVE = new AliveMessage(WS_TYPE);
}

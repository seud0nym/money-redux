package io.github.seud0nym.moneyredux.server;

/** How the server runs. Same code and data file in both. */
public enum Mode {
  /** One PC: binds 127.0.0.1 only. */
  STANDALONE,
  /** A household server: binds the LAN. */
  SERVER
}

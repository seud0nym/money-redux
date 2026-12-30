package io.github.seud0nym.moneyredux.server.standalone;

/** Why a folder may be a bad place for a book in use. */
public enum PlaceRisk {
  /** It is on another machine: locks and a write-ahead log are not safe there. */
  NETWORK,
  /** A cloud service copies it as it changes, one file at a time. */
  SYNCED
}

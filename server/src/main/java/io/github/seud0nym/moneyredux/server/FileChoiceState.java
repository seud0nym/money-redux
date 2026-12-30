package io.github.seud0nym.moneyredux.server;

/** What became of the system's file dialog that the app showed ({@link FileChoice}). */
public enum FileChoiceState {
  /** It is open. */
  ASKING,
  /** The user chose. */
  CHOSEN,
  /** The user, or the app as it stopped, closed it without a choice. */
  CANCELLED,
  /** It could not be shown, or it failed; the log says why. */
  FAILED
}

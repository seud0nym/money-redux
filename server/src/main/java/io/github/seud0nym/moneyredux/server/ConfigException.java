package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * Configuration could not be used. Carries a reason and the setting involved, never the value, a
 * file name or any message text: values and paths can be personal.
 */
public final class ConfigException extends Exception implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  public enum Reason {
    UNKNOWN_FLAG,
    INVALID_VALUE,
    CONFIG_FILE_UNREADABLE,
    /** Group or others can write to the configured data folder. */
    DATA_DIR_NOT_PRIVATE,
    /** The data folder could not be created, restricted or checked. */
    DATA_DIR_UNUSABLE,
    /** The book file is one of the app's own files in the data folder. */
    BOOK_FILE_RESERVED,
    /**
     * The machine key file ({@code book-key-file}) is inside the data folder or the book's folder,
     * where a backup of one would carry both.
     */
    BOOK_KEY_FILE_IN_DATA_DIR,
    /** Group or others can write to the machine key file. */
    BOOK_KEY_FILE_NOT_PRIVATE,
    /** The machine key file is missing, is not a regular file, or cannot be checked. */
    BOOK_KEY_FILE_UNUSABLE,
    /** Some of the OIDC settings are given, but not this one: all are needed, or none. */
    OIDC_INCOMPLETE,
    /** Group or others can read or write the file with the OIDC client secret. */
    OIDC_SECRET_FILE_NOT_PRIVATE,
    /** The file with the OIDC client secret is missing, not a regular file, empty or too large. */
    OIDC_SECRET_FILE_UNUSABLE
  }

  private final Reason reason;
  private final ConfigKey key;

  public ConfigException(Reason reason, ConfigKey key) {
    super(null, null, false, false);
    this.reason = reason;
    this.key = key;
  }

  public Reason reason() {
    return reason;
  }

  /** The setting at fault; null for {@link Reason#UNKNOWN_FLAG}. */
  public ConfigKey key() {
    return key;
  }

  @Override
  public Throwable original() {
    return null;
  }
}

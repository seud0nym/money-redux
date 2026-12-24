package io.github.seud0nym.moneyredux.server.imports;

/**
 * The extract step of an import ended without a staging file. Carries a kind only: the importer's
 * own log has the step and reason, and nothing here may echo a path or a value.
 */
public final class ExtractFailed extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public enum Kind {
    /** The importer failed or was refused. */
    FAILED,
    /** The importer built staging, but its own verification failed. */
    VERIFY_FAILED,
    /** The importer needed more memory than the app has. */
    OUT_OF_MEMORY
  }

  private final Kind kind;

  public ExtractFailed(Kind kind) {
    super(null, null, false, false);
    this.kind = kind;
  }

  public Kind kind() {
    return kind;
  }
}

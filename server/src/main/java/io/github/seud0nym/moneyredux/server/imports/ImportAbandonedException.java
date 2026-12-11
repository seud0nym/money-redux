package io.github.seud0nym.moneyredux.server.imports;

/**
 * An import run was still going when {@link ImportService#close} gave up waiting for it. Carries
 * nothing: no message, path or value.
 */
public final class ImportAbandonedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  ImportAbandonedException() {
    super(null, null, false, false);
  }
}

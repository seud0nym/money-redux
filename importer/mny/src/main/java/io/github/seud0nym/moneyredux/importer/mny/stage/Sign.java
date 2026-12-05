package io.github.seud0nym.moneyredux.importer.mny.stage;

/**
 * Sign of a difference (staging minus Money), the only thing logged about a balance mismatch
 * besides its size.
 */
public enum Sign {
  NEGATIVE,
  ZERO,
  POSITIVE;

  public static Sign of(long v) {
    return v < 0 ? NEGATIVE : v == 0 ? ZERO : POSITIVE;
  }
}

package io.github.seud0nym.moneyredux.importer.mny;

/**
 * Test hook for triggering failures at chosen points, so the canary test can prove that every
 * failure path stays silent about data. Production code always uses {@link #NONE}.
 */
public interface Faults {

  enum Point {
    AFTER_COPY,
    AFTER_OPEN,
    READ_ROW,
    WRITE_ROW,
    BEFORE_VERIFY,
    BEFORE_PUBLISH
  }

  Faults NONE = new Faults() {};

  /**
   * May throw anything at the given point. {@code tableNo} is 0 outside a table, {@code row} is -1
   * outside a row.
   */
  default void at(Point point, int tableNo, long row) throws Exception {}

  /** If true, the row is read but not written, to simulate a lost row. */
  default boolean dropRow(int tableNo, long row) {
    return false;
  }
}

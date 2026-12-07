package io.github.seud0nym.moneyredux.server.schedule;

/** A schedule's base frequency, as the {@code schedule.frequency} column holds it. */
public enum Frequency {
  ONCE("once"),
  DAILY("daily"),
  WEEKLY("weekly"),
  SEMI_MONTHLY("semi_monthly"),
  MONTHLY("monthly"),
  YEARLY("yearly");

  private final String dbValue;

  Frequency(String dbValue) {
    this.dbValue = dbValue;
  }

  /** The column value. */
  public String dbValue() {
    return dbValue;
  }

  /**
   * The frequency for a column value.
   *
   * @throws IllegalArgumentException for a value the schema's {@code CHECK} does not allow
   */
  public static Frequency of(String dbValue) {
    for (Frequency f : values()) {
      if (f.dbValue.equals(dbValue)) {
        return f;
      }
    }
    throw new IllegalArgumentException("unknown frequency");
  }
}

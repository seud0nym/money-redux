package io.github.seud0nym.moneyredux.common.log;

/**
 * A field that may appear in a log line. Each module declares its fields as an enum implementing
 * this interface; declaration order is the order fields appear in a line.
 */
public interface LogField {

  /** The key as written in the log line. */
  String key();

  FieldKind kind();

  /**
   * For {@link FieldKind#ENUM} fields, the one enum type its values must belong to; otherwise null.
   */
  Class<? extends Enum<?>> enumType();

  /** Position used to order fields within a line. */
  int order();
}

package io.github.seud0nym.moneyredux.common.log;

import java.util.Set;

/**
 * An event that may be logged, with the fields it requires and the fields it may also carry. Each
 * module declares its events as an enum implementing this interface.
 */
public interface LogCode {

  enum Level {
    INFO,
    WARN,
    ERROR
  }

  /** The event name as written in the log line, for example {@code raw.table_copied}. */
  String id();

  Level level();

  Set<? extends LogField> required();

  Set<? extends LogField> allowed();
}

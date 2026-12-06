package io.github.seud0nym.moneyredux.server.log;

import io.github.seud0nym.moneyredux.common.log.FieldKind;
import io.github.seud0nym.moneyredux.common.log.LogField;
import io.github.seud0nym.moneyredux.server.ConfigException;
import io.github.seud0nym.moneyredux.server.ConfigKey;
import io.github.seud0nym.moneyredux.server.ErrorCode;
import io.github.seud0nym.moneyredux.server.Mode;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.standalone.AppWindow;
import io.github.seud0nym.moneyredux.server.standalone.StandaloneException;
import java.util.Locale;

/**
 * Every field that may appear in a server log line: a number, a constant of one declared enum, or
 * an exception (logged as its class names only).
 */
public enum Field implements LogField {
  MODE(Mode.class),
  PORT(FieldKind.NUM),
  STATUS(FieldKind.NUM),
  ERROR_CODE(ErrorCode.class),
  CONFIG_KEY(ConfigKey.class),
  CONFIG_REASON(ConfigException.Reason.class),
  BOOK_REASON(BookException.Reason.class),
  MIGRATIONS(FieldKind.NUM),
  BROWSER(AppWindow.Browser.class),
  STANDALONE_REASON(StandaloneException.Reason.class),
  EXCEPTION(FieldKind.EXCEPTION);

  private final FieldKind kind;
  private final Class<? extends Enum<?>> enumType;

  Field(FieldKind kind) {
    this.kind = kind;
    this.enumType = null;
  }

  Field(Class<? extends Enum<?>> enumType) {
    this.kind = FieldKind.ENUM;
    this.enumType = enumType;
  }

  @Override
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }

  @Override
  public FieldKind kind() {
    return kind;
  }

  @Override
  public Class<? extends Enum<?>> enumType() {
    return enumType;
  }

  @Override
  public int order() {
    return ordinal();
  }
}

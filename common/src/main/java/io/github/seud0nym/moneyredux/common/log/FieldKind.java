package io.github.seud0nym.moneyredux.common.log;

/** The kinds of value a log field can hold. There is no free-text kind. */
public enum FieldKind {
  NUM,
  BOOL,
  ENUM,
  IDENT,
  EXCEPTION
}

package io.github.seud0nym.moneyredux.server.log;

import io.github.seud0nym.moneyredux.common.log.FieldKind;
import io.github.seud0nym.moneyredux.common.log.LogField;
import io.github.seud0nym.moneyredux.server.BookListException;
import io.github.seud0nym.moneyredux.server.ConfigException;
import io.github.seud0nym.moneyredux.server.ConfigKey;
import io.github.seud0nym.moneyredux.server.ErrorCode;
import io.github.seud0nym.moneyredux.server.Mode;
import io.github.seud0nym.moneyredux.server.OidcException;
import io.github.seud0nym.moneyredux.server.book.Argon2Timing;
import io.github.seud0nym.moneyredux.server.book.BackupException;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookKeyException;
import io.github.seud0nym.moneyredux.server.book.Rekey;
import io.github.seud0nym.moneyredux.server.book.RekeyException;
import io.github.seud0nym.moneyredux.server.imports.ExtractFailed;
import io.github.seud0nym.moneyredux.server.imports.ImportCount;
import io.github.seud0nym.moneyredux.server.imports.ImportException;
import io.github.seud0nym.moneyredux.server.imports.SyncAction;
import io.github.seud0nym.moneyredux.server.standalone.AppWindow;
import io.github.seud0nym.moneyredux.server.standalone.StandaloneException;
import java.util.Locale;

/**
 * Every field that may appear in a server log line: a number, a constant of one declared enum, or
 * an exception (logged as its class names only).
 */
public enum Field implements LogField {
  MODE(Mode.class),
  VERSION(FieldKind.IDENT),
  COMMIT_SHORT(FieldKind.IDENT),
  PORT(FieldKind.NUM),
  STATUS(FieldKind.NUM),
  ERROR_CODE(ErrorCode.class),
  CONFIG_KEY(ConfigKey.class),
  CONFIG_REASON(ConfigException.Reason.class),
  /** Why an OIDC sign-in failed. */
  OIDC_REASON(OidcException.Reason.class),
  BOOK_REASON(BookException.Reason.class),
  /** Why the list of books could not be read or written. */
  BOOK_LIST_REASON(BookListException.Reason.class),
  BOOK_KEY_REASON(BookKeyException.Reason.class),
  REKEY_REASON(RekeyException.Reason.class),
  REKEY_RECOVERY(Rekey.Recovery.class),
  BACKUP_REASON(BackupException.Reason.class),
  MIGRATIONS(FieldKind.NUM),
  BROWSER(AppWindow.Browser.class),
  STANDALONE_REASON(StandaloneException.Reason.class),
  IMPORT_REASON(ImportException.Reason.class),
  IMPORT_COUNT(ImportCount.class),
  /** What a re-import did to a table's rows. */
  SYNC_ACTION(SyncAction.class),
  /** A table of the app schema. */
  TABLE(FieldKind.IDENT),
  /** A number of rows. */
  COUNT(FieldKind.NUM),
  /** The app's id of an import run. */
  IMPORT_RUN(FieldKind.NUM),
  /** A Money id (hacct, htrn...), to find a row in the user's own file. */
  MNY_ID(FieldKind.NUM),
  /** The name of a check view of the app schema. */
  CHECK(FieldKind.IDENT),
  MS(FieldKind.NUM),
  /** Consecutive failed unlocks from one client. */
  FAILURES(FieldKind.NUM),
  /** How long a throttled unlock must wait, in seconds. */
  SECONDS(FieldKind.NUM),
  /** Argon2Timing: which derivation, from 1 (the first in a fresh JVM). */
  RUN(FieldKind.NUM),
  /** Argon2Timing: the derivation's parameters. */
  MEMORY_KIB(FieldKind.NUM),
  ITERATIONS(FieldKind.NUM),
  PARALLELISM(FieldKind.NUM),
  /** Argon2Timing: the processors and maximum heap this JVM sees. */
  CORES(FieldKind.NUM),
  HEAP_MIB(FieldKind.NUM),
  /** Argon2Timing: the first derivation, and the median of the rest. */
  COLD_MS(FieldKind.NUM),
  WARM_MS(FieldKind.NUM),
  TIMING_VERDICT(Argon2Timing.Verdict.class),
  /** Why the extract step gave no staging file. */
  EXTRACT_KIND(ExtractFailed.Kind.class),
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

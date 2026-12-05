package io.github.seud0nym.moneyredux.common.log;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * The typed event logger. The only way to write to the console or the log file.
 *
 * <pre>
 * log.event(Code.RAW_TABLE_COPIED).with(Field.TABLE, ident).with(Field.ROWS_READ, 45)...emit();
 * </pre>
 *
 * <p>Each line is {@code ts=... level=... event=... key=value ...}. Values come only from the typed
 * {@code with} overloads, so a line can never contain free text. A wrong field, a field of the
 * wrong kind or a missing required field is a programming error and throws.
 */
public final class Log implements AutoCloseable {

  private static final DateTimeFormatter FILE_TS =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

  private final PrintStream console;
  private final BufferedWriter file;
  private final Clock clock;
  private boolean fileFailed;

  private Log(PrintStream console, BufferedWriter file, Clock clock) {
    this.console = console;
    this.file = file;
    this.clock = clock;
  }

  /** Console only. For tests and for failures before the log directory is known. */
  public static Log consoleOnly(PrintStream console) {
    return new Log(console, null, Clock.systemUTC());
  }

  /**
   * Console plus a new file {@code <prefix>-<utc timestamp>.log} in {@code logDir} (created if
   * missing).
   *
   * @throws IOException if the directory or file cannot be created; the caller must not log the
   *     message
   */
  public static Log toConsoleAndDir(PrintStream console, Path logDir, String prefix)
      throws IOException {
    Clock clock = Clock.systemUTC();
    Files.createDirectories(logDir);
    String name = prefix + "-" + FILE_TS.format(clock.instant()) + ".log";
    BufferedWriter w =
        Files.newBufferedWriter(
            logDir.resolve(name),
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
    return new Log(console, w, clock);
  }

  /**
   * Turns off java.util.logging, which Jackcess and sqlite-jdbc fall back to. Library log messages
   * can contain values, so they must never reach the console.
   */
  public static void silenceLibraryLogging() {
    LogManager.getLogManager().reset();
    Logger.getLogger("").setLevel(Level.OFF);
  }

  public Event event(LogCode code) {
    return new Event(code);
  }

  @Override
  public void close() {
    if (file != null) {
      try {
        file.close();
      } catch (IOException ignored) {
        // Nothing safe to report and nowhere left to report it.
      }
    }
  }

  private synchronized void write(String line) {
    console.println(line); // lint-allow-console: the logger is the only console writer
    console.flush();
    if (file != null && !fileFailed) {
      try {
        file.write(line);
        file.newLine();
        file.flush();
      } catch (IOException e) {
        fileFailed = true;
        console.println(
            "level=ERROR event=log.file_failed exception=" // lint-allow-console
                + Exceptions.classChain(e));
      }
    }
  }

  /** One event being built. Not reusable. */
  public final class Event {
    private final LogCode code;
    private final Map<LogField, String> values =
        new TreeMap<>(Comparator.comparingInt(LogField::order).thenComparing(LogField::key));

    private Event(LogCode code) {
      this.code = code;
    }

    public Event with(LogField field, long value) {
      return put(field, FieldKind.NUM, Long.toString(value));
    }

    public Event with(LogField field, boolean value) {
      return put(field, FieldKind.BOOL, Boolean.toString(value));
    }

    public Event with(LogField field, Enum<?> value) {
      if (value == null || field.enumType() == null || !field.enumType().isInstance(value)) {
        throw new IllegalArgumentException("enum value does not match field " + field);
      }
      return put(field, FieldKind.ENUM, value.name());
    }

    public Event with(LogField field, Ident value) {
      if (value == null) {
        throw new IllegalArgumentException("null ident for field " + field);
      }
      return put(field, FieldKind.IDENT, value.logForm());
    }

    public Event with(LogField field, Throwable value) {
      return put(field, FieldKind.EXCEPTION, Exceptions.classChain(value));
    }

    private Event put(LogField field, FieldKind kind, String rendered) {
      if (field.kind() != kind) {
        throw new IllegalArgumentException("field " + field + " is not of kind " + kind);
      }
      if (!code.allowed().contains(field)) {
        throw new IllegalArgumentException("field " + field + " not declared for " + code);
      }
      if (values.putIfAbsent(field, rendered) != null) {
        throw new IllegalArgumentException("field " + field + " set twice");
      }
      return this;
    }

    public void emit() {
      for (LogField f : code.required()) {
        if (!values.containsKey(f)) {
          throw new IllegalStateException("missing field " + f + " for " + code);
        }
      }
      Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
      StringBuilder sb = new StringBuilder(96);
      sb.append("ts=")
          .append(now)
          .append(" level=")
          .append(code.level())
          .append(" event=")
          .append(code.id());
      for (Map.Entry<LogField, String> e : values.entrySet()) {
        sb.append(' ').append(e.getKey().key()).append('=').append(e.getValue());
      }
      write(sb.toString());
    }
  }
}

package io.github.seud0nym.moneyredux.importer.mny;

import io.github.seud0nym.moneyredux.common.log.Exceptions;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.log.Code;
import io.github.seud0nym.moneyredux.importer.mny.log.Field;
import io.github.seud0nym.moneyredux.importer.mny.raw.RawArchiver;
import io.github.seud0nym.moneyredux.importer.mny.source.MoneySource;
import io.github.seud0nym.moneyredux.importer.mny.stage.RawReader;
import io.github.seud0nym.moneyredux.importer.mny.stage.Stager;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Command line entry point.
 *
 * <pre>
 * java -jar importer-mny.jar raw     --money &lt;file&gt; --out &lt;dir&gt; [--work &lt;dir&gt;] [--logs &lt;dir&gt;]
 * java -jar importer-mny.jar stage   --out &lt;dir&gt; [--raw &lt;file&gt;] [--private &lt;dir&gt; | --no-report] [--logs &lt;dir&gt;]
 * java -jar importer-mny.jar extract --money &lt;file&gt; --out &lt;dir&gt; [--work &lt;dir&gt;] [--private &lt;dir&gt; | --no-report] [--logs &lt;dir&gt;]
 * java -jar importer-mny.jar columns --raw &lt;raw.sqlite&gt; --tables CT,PGM,AWD [--logs &lt;dir&gt;]
 * </pre>
 *
 * {@code raw} writes {@code <out>/raw.sqlite}; {@code stage} reads it (or {@code --raw}) and writes
 * {@code <out>/staging.sqlite} plus {@code <private>/report.txt}; {@code extract} does both.
 * Defaults: {@code --logs logs}, {@code --private private}, relative to the working directory (both
 * git-ignored at the repo root). With {@code --no-report} the private directory is not used at all:
 * no report is written and no check input is read. The working copy of the Money file is made in
 * the system temp folder, or with {@code --work} in that folder, which must exist.
 *
 * <p>Run from the command line, the files are plain. The server passes a key in-process ({@link
 * #run(String[], Map, PrintStream, byte[])}) and gets them encrypted; there is no option for a key,
 * since arguments and the environment can be read by others.
 *
 * <p>The Money password, if any, comes from the {@code MONEY_PASSWORD} environment variable, never
 * from an argument. Arguments are never echoed: they contain paths, and paths contain personal
 * names.
 *
 * <p>Exit codes: 0 pass, 1 verification failed (nothing published), 2 usage, 3 failure, 4 out of
 * memory.
 */
public final class Main {

  public static final String PASSWORD_ENV = "MONEY_PASSWORD";
  static final int EXIT_PASS = 0;
  public static final int EXIT_VERIFY_FAILED = 1;
  static final int EXIT_USAGE = 2;
  static final int EXIT_FAILURE = 3;
  public static final int EXIT_OUT_OF_MEMORY = 4;

  private static final String NO_REPORT = "--no-report";

  /**
   * Stages whole account numbers too, which are otherwise left out (docs/schema-design.md, D11).
   */
  public static final String FULL_ACCOUNT_NUMBERS = "--full-account-numbers";

  /** Options that take no value. */
  private static final Set<String> FLAGS = Set.of(NO_REPORT, FULL_ACCOUNT_NUMBERS);

  private static final Map<Command, Set<String>> OPTIONS =
      Map.of(
          Command.RAW, Set.of("--money", "--out", "--work", "--logs"),
          Command.STAGE,
              Set.of("--raw", "--out", "--private", NO_REPORT, FULL_ACCOUNT_NUMBERS, "--logs"),
          Command.EXTRACT,
              Set.of(
                  "--money",
                  "--out",
                  "--work",
                  "--private",
                  NO_REPORT,
                  FULL_ACCOUNT_NUMBERS,
                  "--logs"),
          Command.COLUMNS, Set.of("--raw", "--tables", "--logs"));
  private static final Map<Command, Set<String>> REQUIRED =
      Map.of(
          Command.RAW, Set.of("--money", "--out"),
          Command.STAGE, Set.of("--out"),
          Command.EXTRACT, Set.of("--money", "--out"),
          Command.COLUMNS, Set.of("--raw", "--tables"));

  private Main() {}

  public static void main(String[] args) {
    Log.silenceLibraryLogging();
    PrintStream console =
        System.out; // lint-allow-console: handed to the logger, the only console writer
    Thread.setDefaultUncaughtExceptionHandler(
        (thread, t) -> StepFailure.wrap(Step.UNKNOWN, t).log(Log.consoleOnly(console)));
    System.exit(run(args, System.getenv(), console, Faults.NONE, null));
  }

  /**
   * Runs one command as the CLI would, without exiting: for callers in this build (the server's
   * import tests). Its files are plain. Returns the exit code.
   */
  public static int run(String[] args, Map<String, String> env, PrintStream console) {
    return run(args, env, console, (byte[]) null);
  }

  /**
   * As {@link #run(String[], Map, PrintStream)}, with every SQLite file of the run (the raw archive
   * and staging, written or read) encrypted: the server's imports.
   *
   * @param fileKey the key, {@link SqliteFiles#KEY_BYTES} random bytes, or null for plain files; it
   *     is only read and no copy is kept, so the caller zeroes it when it has read staging
   * @throws IllegalArgumentException if the key has another length
   */
  public static int run(
      String[] args, Map<String, String> env, PrintStream console, byte[] fileKey) {
    // As main does: library log messages can echo values.
    Log.silenceLibraryLogging();
    return run(args, env, console, Faults.NONE, fileKey);
  }

  static int run(String[] args, Map<String, String> env, PrintStream console, Faults faults) {
    return run(args, env, console, faults, null);
  }

  static int run(
      String[] args, Map<String, String> env, PrintStream console, Faults faults, byte[] fileKey) {
    SqliteFiles files = fileKey == null ? SqliteFiles.PLAIN : SqliteFiles.keyed(fileKey);
    Log early = Log.consoleOnly(console);
    if (args.length == 0) {
      return usage(early, Reason.NO_COMMAND);
    }
    Command command;
    try {
      command = Command.valueOf(args[0].toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      return usage(early, Reason.UNKNOWN_COMMAND);
    }
    Map<String, String> opts = new HashMap<>();
    for (int i = 1; i < args.length; i++) {
      String key = args[i];
      if (!OPTIONS.get(command).contains(key)) {
        return usage(early, Reason.UNKNOWN_OPTION);
      }
      String value = "";
      if (!FLAGS.contains(key)) {
        i++;
        if (i >= args.length || args[i].isEmpty()) {
          return usage(early, Reason.MISSING_VALUE);
        }
        value = args[i];
      }
      if (opts.putIfAbsent(key, value) != null) {
        return usage(early, Reason.DUPLICATE_OPTION);
      }
    }
    if (!opts.keySet().containsAll(REQUIRED.get(command))) {
      return usage(early, Reason.MISSING_OPTION);
    }
    if (opts.containsKey(NO_REPORT) && opts.containsKey("--private")) {
      return usage(early, Reason.CONFLICTING_OPTIONS);
    }

    Log log;
    try {
      log = Log.toConsoleAndDir(console, Path.of(opts.getOrDefault("--logs", "logs")), "extract");
    } catch (Throwable t) {
      StepFailure.wrap(Step.LOG_SETUP, t).log(early);
      return EXIT_FAILURE;
    }
    try (log) {
      return execute(command, opts, env.get(PASSWORD_ENV), files, log, faults);
    }
  }

  private static int execute(
      Command command,
      Map<String, String> opts,
      String password,
      SqliteFiles files,
      Log log,
      Faults faults) {
    long started = System.nanoTime();
    log.event(Code.RUN_START)
        .with(Field.COMMAND, command)
        .with(Field.PASSWORD_SET, password != null && !password.isEmpty())
        .with(Field.ENCRYPTED, files.encrypted())
        .emit();
    int exit;
    try {
      if (command == Command.COLUMNS) {
        try (RawReader raw = RawReader.open(Path.of(opts.get("--raw")), files, log)) {
          raw.describe(
              Arrays.stream(opts.get("--tables").split(","))
                  .map(String::strip)
                  .filter(x -> !x.isEmpty())
                  .toList());
        }
        exit = EXIT_PASS;
        log.event(Code.RUN_DONE)
            .with(Field.RESULT, Result.PASS)
            .with(Field.MS, (System.nanoTime() - started) / 1_000_000)
            .emit();
        return exit;
      }
      Path outDir = Path.of(opts.get("--out"));
      if (!Files.isDirectory(outDir)) {
        throw StepFailure.of(Step.ARGS, Reason.OUT_DIR_NOT_A_DIRECTORY);
      }
      Path workParent = opts.containsKey("--work") ? Path.of(opts.get("--work")) : null;
      if (workParent != null && !Files.isDirectory(workParent)) {
        throw StepFailure.of(Step.ARGS, Reason.WORK_DIR_NOT_A_DIRECTORY);
      }
      Path privateDir =
          command == Command.RAW || opts.containsKey(NO_REPORT)
              ? null
              : Path.of(opts.getOrDefault("--private", "private"));
      if (privateDir != null) {
        // Before raw.sqlite is replaced: a run that cannot write its report publishes nothing.
        StepFailure.guard(
            Step.REPORT,
            () -> {
              PrivateOutput.directory(Step.REPORT, privateDir);
              return null;
            });
      }
      exit = EXIT_PASS;
      if (command == Command.RAW || command == Command.EXTRACT) {
        exit = raw(Path.of(opts.get("--money")), outDir, workParent, password, files, log, faults);
      }
      if (exit == EXIT_PASS && (command == Command.STAGE || command == Command.EXTRACT)) {
        Path rawFile =
            Path.of(opts.getOrDefault("--raw", outDir.resolve(RawArchiver.FILE_NAME).toString()));
        Stager.Summary s =
            new Stager(files, opts.containsKey(FULL_ACCOUNT_NUMBERS), log)
                .stage(rawFile, outDir, privateDir, LocalDate.now());
        exit = s.result() == Result.PASS ? EXIT_PASS : EXIT_VERIFY_FAILED;
      }
    } catch (Throwable t) {
      StepFailure failure = StepFailure.wrap(Step.UNKNOWN, t);
      failure.log(log);
      exit = Exceptions.outOfMemory(failure) ? EXIT_OUT_OF_MEMORY : EXIT_FAILURE;
    }
    log.event(Code.RUN_DONE)
        .with(Field.RESULT, exit == EXIT_PASS ? Result.PASS : Result.FAIL)
        .with(Field.MS, (System.nanoTime() - started) / 1_000_000)
        .emit();
    return exit;
  }

  private static int raw(
      Path money,
      Path outDir,
      Path workParent,
      String password,
      SqliteFiles files,
      Log log,
      Faults faults) {
    try (MoneySource source = MoneySource.open(money, password, workParent, log, faults)) {
      RawArchiver.SourceFacts facts =
          new RawArchiver.SourceFacts(
              source.sizeBytes(), source.mtime(), Instant.now(), source.identity());
      RawArchiver.Summary summary =
          new RawArchiver(files, log, faults).archive(source.database(), facts, outDir);
      return summary.result() == Result.PASS ? EXIT_PASS : EXIT_VERIFY_FAILED;
    }
  }

  private static int usage(Log log, Reason reason) {
    log.event(Code.CLI_USAGE).with(Field.REASON, reason).emit();
    return EXIT_USAGE;
  }
}

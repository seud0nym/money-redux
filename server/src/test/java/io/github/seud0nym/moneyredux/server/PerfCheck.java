package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.PerfBooks;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.Extraction;
import io.github.seud0nym.moneyredux.server.imports.MnyExtractor;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import io.javalin.Javalin;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

/**
 * The performance check of docs/schema-design.md D18.11: not a test, so {@code mvn verify} never
 * runs it. {@code server/perf/run.sh} runs it in a fresh JVM for each measurement. Synthetic data
 * only (canary names), and it prints only timings: never a row of the book.
 *
 * <pre>
 * PerfCheck generate &lt;book&gt; plain|cipher        make the large synthetic book
 * PerfCheck measure &lt;book&gt; plain|cipher &lt;cacheKiB&gt; &lt;label&gt; &lt;sample.mny&gt;   one run; prints RESULT
 * PerfCheck summarize &lt;results&gt;                  median and 95th percentile per label, as Markdown
 * </pre>
 */
public final class PerfCheck {

  /** The synthetic data key of an encrypted perf book (perf only, never a user's). */
  private static final byte[] KEY = new byte[32];

  static {
    for (int i = 0; i < KEY.length; i++) {
      KEY[i] = (byte) (0x5A ^ (i * 7));
    }
  }

  private static final LocalDate FIRST = LocalDate.parse("1996-01-01");
  private static final LocalDate LAST = LocalDate.parse("2025-12-31");
  private static final String TODAY = "2025-12-31";
  private static final String MAIN = "CANARY_PERF_MAIN";
  private static final String INVESTMENT_PREFIX = "CANARY_PERF_INVESTMENT_";
  private static final String INVESTMENT = INVESTMENT_PREFIX + 1;

  private static final int ACCOUNTS = 25;
  private static final int PAYEES = 2_000;
  private static final int SECURITIES = 50;
  private static final int SCHEDULES = 200;

  /**
   * Investment accounts, after the {@link #ACCOUNTS} others, each with one of those as its cash.
   */
  private static final int INVESTMENT_ACCOUNTS = 5;

  /** Each investment account buys each of this many securities once a month. */
  private static final int HELD_SECURITIES = 10;

  private static final int MAIN_NORMAL = 95_000;
  private static final int OTHER_NORMAL = 185_000;
  private static final int TRANSFER_PAIRS = 10_000;

  static final List<String> METRICS =
      List.of(
          "open",
          "accounts",
          "registerFirst",
          "registerFrom",
          "registerDeep",
          "forecast1y",
          "forecast5y",
          "spending30d",
          "spending1y",
          "investments",
          "investmentTxns",
          "checkpoint",
          "vacuumInto",
          "fileCopy",
          "import");

  private PerfCheck() {}

  public static void main(String[] args) {
    Log.silenceLibraryLogging();
    try {
      switch (args[0]) {
        case "generate" -> generate(Path.of(args[1]), key(args[2]));
        case "measure" ->
            measure(
                Path.of(args[1]),
                key(args[2]),
                Integer.parseInt(args[3]),
                args[4],
                Path.of(args[5]));
        case "summarize" -> summarize(Path.of(args[1]));
        default -> throw new IllegalArgumentException("unknown command");
      }
    } catch (Exception e) {
      // Class names only: a library's message can quote a path or a value.
      System.err.println(
          "FAILED " + io.github.seud0nym.moneyredux.common.log.Exceptions.classChain(e));
      System.exit(1);
    }
  }

  private static byte[] key(String format) {
    return switch (format) {
      case "plain" -> null;
      case "cipher" -> KEY.clone();
      default -> throw new IllegalArgumentException("plain or cipher");
    };
  }

  private static Log quietLog() {
    return Log.consoleOnly(new PrintStream(OutputStream.nullOutputStream()));
  }

  // ---- generate --------------------------------------------------------------------------------

  /**
   * 30 years, 25 accounts, 300,000 transactions (one account with 100,000), 400,000 splits, 50
   * securities with daily prices, 200 schedules; and 5 investment accounts with 18,000 activities.
   */
  private static void generate(Path file, byte[] key) throws SQLException {
    Random rnd = new Random(18_11);
    try (Book book = Book.create(file, key, quietLog())) {
      BookSetup.create(book.dsl(), "CANARY_PERF_BOOK", "AUD", "en-AU");
      try (Connection c = book.connection()) {
        c.setAutoCommit(false);
        List<Long> expense = ids(c, "select id from category where kind = 'expense'");
        List<Long> income = ids(c, "select id from category where kind = 'income'");
        long[] accounts = accounts(c);
        long[] payees = payees(c);
        transactions(c, rnd, accounts, payees, expense, income);
        securities(c, rnd);
        investments(c);
        schedules(c, rnd, accounts, payees, expense);
        c.commit();
      }
      book.checkpoint();
    }
  }

  private static List<Long> ids(Connection c, String sql) throws SQLException {
    List<Long> out = new ArrayList<>();
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        out.add(rs.getLong(1));
      }
    }
    if (out.isEmpty()) {
      throw new IllegalStateException("no rows");
    }
    return out;
  }

  private static long[] accounts(Connection c) throws SQLException {
    long[] ids = new long[ACCOUNTS];
    try (PreparedStatement ps =
        c.prepareStatement(
            "insert into account(id, uid, name, kind, currency_code, opened_on, is_value_only,"
                + " is_favourite, include_in_forecast, sort_order)"
                + " values (?, ?, ?, ?, 'AUD', '1996-01-01', 0, 0, 1, ?)")) {
      for (int i = 0; i < ACCOUNTS; i++) {
        ids[i] = i + 1;
        ps.setLong(1, ids[i]);
        ps.setString(2, Uid.next());
        ps.setString(3, i == 0 ? MAIN : "CANARY_PERF_ACCOUNT_" + i);
        ps.setString(4, i % 5 == 4 ? "credit_card" : i % 7 == 6 ? "cash" : "bank");
        ps.setInt(5, i);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    return ids;
  }

  private static long[] payees(Connection c) throws SQLException {
    long[] ids = new long[PAYEES];
    try (PreparedStatement ps =
        c.prepareStatement("insert into payee(id, uid, name) values (?, ?, ?)")) {
      for (int i = 0; i < PAYEES; i++) {
        ids[i] = i + 1;
        ps.setLong(1, ids[i]);
        ps.setString(2, Uid.next());
        ps.setString(3, "CANARY_PERF_PAYEE_" + i);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    return ids;
  }

  /** A transaction to write: a normal one (one or two category splits) or a transfer pair. */
  private record Event(LocalDate on, int account, int toAccount, long cents, int splits) {}

  private static void transactions(
      Connection c,
      Random rnd,
      long[] accounts,
      long[] payees,
      List<Long> expense,
      List<Long> income)
      throws SQLException {
    long days = LAST.toEpochDay() - FIRST.toEpochDay();
    List<Event> events = new ArrayList<>(MAIN_NORMAL + OTHER_NORMAL + TRANSFER_PAIRS);
    int normal = 0;
    for (int i = 0; i < MAIN_NORMAL + OTHER_NORMAL; i++, normal++) {
      int account = i < MAIN_NORMAL ? 0 : 1 + (i % (ACCOUNTS - 1));
      long cents =
          rnd.nextInt(10) == 0 ? 50_000 + rnd.nextInt(500_000) : -(100 + rnd.nextInt(50_000));
      // 100,000 of the 280,000 have two splits: 5 in every 14.
      events.add(new Event(day(rnd, days), account, -1, cents, normal % 14 < 5 ? 2 : 1));
    }
    for (int i = 0; i < TRANSFER_PAIRS; i++) {
      int from = i < TRANSFER_PAIRS / 2 ? 0 : 1 + rnd.nextInt(ACCOUNTS - 1);
      int to = 1 + rnd.nextInt(ACCOUNTS - 1);
      if (to == from) {
        to = 1 + (to % (ACCOUNTS - 1));
      }
      events.add(new Event(day(rnd, days), from, to, -(1_000 + rnd.nextInt(200_000)), 1));
    }
    // Written in date order, as a history grows.
    events.sort(Comparator.comparing(Event::on));

    try (PreparedStatement txn =
            c.prepareStatement(
                "insert into txn(id, uid, account_id, posted_on, kind, payee_id, memo,"
                    + " amount_cents, cleared_state) values (?, ?, ?, ?, 'standard', ?, ?, ?, ?)");
        PreparedStatement split =
            c.prepareStatement(
                "insert into txn_split(id, uid, txn_id, line_no, amount_cents, category_id,"
                    + " transfer_split_id) values (?, ?, ?, ?, ?, ?, ?)")) {
      long txnId = 0;
      long splitId = 0;
      int n = 0;
      for (Event e : events) {
        String on = e.on().toString();
        String cleared = e.on().getYear() < 2025 ? "reconciled" : "cleared";
        String memo = rnd.nextInt(5) == 0 ? "CANARY_PERF_MEMO_" + n : null;
        long payee = payees[rnd.nextInt(payees.length)];
        if (e.toAccount() < 0) {
          addTxn(txn, ++txnId, accounts[e.account()], on, payee, memo, e.cents(), cleared);
          List<Long> cats = e.cents() < 0 ? expense : income;
          if (e.splits() == 1) {
            addSplit(split, ++splitId, txnId, 0, e.cents(), pick(rnd, cats), null);
          } else {
            long first = e.cents() / 3;
            addSplit(split, ++splitId, txnId, 0, first, pick(rnd, cats), null);
            addSplit(split, ++splitId, txnId, 1, e.cents() - first, pick(rnd, cats), null);
          }
        } else {
          long a = ++txnId;
          long b = ++txnId;
          long sa = ++splitId;
          long sb = ++splitId;
          addTxn(txn, a, accounts[e.account()], on, null, memo, e.cents(), cleared);
          addTxn(txn, b, accounts[e.toAccount()], on, null, memo, -e.cents(), cleared);
          addSplit(split, sa, a, 0, e.cents(), null, sb);
          addSplit(split, sb, b, 0, -e.cents(), null, sa);
        }
        if (++n % 5_000 == 0) {
          txn.executeBatch();
          split.executeBatch();
        }
      }
      txn.executeBatch();
      split.executeBatch();
    }
  }

  private static LocalDate day(Random rnd, long days) {
    return FIRST.plusDays((long) (rnd.nextDouble() * (days + 1)));
  }

  private static long pick(Random rnd, List<Long> ids) {
    return ids.get(rnd.nextInt(ids.size()));
  }

  private static void addTxn(
      PreparedStatement ps,
      long id,
      long account,
      String on,
      Long payee,
      String memo,
      long cents,
      String cleared)
      throws SQLException {
    ps.setLong(1, id);
    ps.setString(2, Uid.next());
    ps.setLong(3, account);
    ps.setString(4, on);
    ps.setObject(5, payee);
    ps.setString(6, memo);
    ps.setLong(7, cents);
    ps.setString(8, cleared);
    ps.addBatch();
  }

  private static void addSplit(
      PreparedStatement ps, long id, long txn, int line, long cents, Long category, Long transfer)
      throws SQLException {
    ps.setLong(1, id);
    ps.setString(2, Uid.next());
    ps.setLong(3, txn);
    ps.setInt(4, line);
    ps.setLong(5, cents);
    ps.setObject(6, category);
    ps.setObject(7, transfer);
    ps.addBatch();
  }

  private static void securities(Connection c, Random rnd) throws SQLException {
    try (PreparedStatement sec =
            c.prepareStatement(
                "insert into security(id, uid, name, symbol, kind, currency_code)"
                    + " values (?, ?, ?, ?, 'share', 'AUD')");
        PreparedStatement price =
            c.prepareStatement(
                "insert into security_price(security_id, as_of, price_e10, source)"
                    + " values (?, ?, ?, 'download')")) {
      for (int s = 1; s <= SECURITIES; s++) {
        sec.setLong(1, s);
        sec.setString(2, Uid.next());
        sec.setString(3, "CANARY_PERF_SECURITY_" + s);
        sec.setString(4, "CPS" + s);
        sec.addBatch();
      }
      sec.executeBatch();
      for (int s = 1; s <= SECURITIES; s++) {
        long p = 10_000_000_000L + rnd.nextInt(1_000_000_000);
        int n = 0;
        for (LocalDate d = FIRST; !d.isAfter(LAST); d = d.plusDays(1)) {
          // A random walk of at most 1% a day, in exact integers.
          p = Math.max(1, p + p / 100 * (rnd.nextInt(201) - 100) / 100);
          price.setLong(1, s);
          price.setString(2, d.toString());
          price.setLong(3, p);
          price.addBatch();
          if (++n % 5_000 == 0) {
            price.executeBatch();
          }
        }
        price.executeBatch();
      }
    }
  }

  /** Investment accounts that buy a unit of each of their securities every month. */
  private static void investments(Connection c) throws SQLException {
    try (PreparedStatement account =
            c.prepareStatement(
                "insert into account(id, uid, name, kind, currency_code, opened_on, is_value_only,"
                    + " is_favourite, include_in_forecast, sort_order, related_account_id)"
                    + " values (?, ?, ?, 'investment', 'AUD', '1996-01-01', 0, 0, 0, ?, ?)");
        PreparedStatement txn =
            c.prepareStatement(
                "insert into txn(id, uid, account_id, posted_on, kind, amount_cents,"
                    + " cleared_state) values (?, ?, ?, ?, 'investment', 0, 'reconciled')");
        PreparedStatement activity =
            c.prepareStatement(
                "insert into investment_txn(txn_id, security_id, activity, quantity_e8,"
                    + " total_cents) values (?, ?, 'buy', 100000000, 10000)")) {
      for (int a = 1; a <= INVESTMENT_ACCOUNTS; a++) {
        account.setLong(1, ACCOUNTS + a);
        account.setString(2, Uid.next());
        account.setString(3, INVESTMENT_PREFIX + a);
        account.setInt(4, ACCOUNTS + a);
        account.setLong(5, 1 + a);
        account.addBatch();
      }
      account.executeBatch();
      long id = ids(c, "select max(id) from txn").getFirst();
      for (LocalDate d = FIRST; !d.isAfter(LAST); d = d.plusMonths(1)) {
        for (int h = 0; h < INVESTMENT_ACCOUNTS * HELD_SECURITIES; h++) {
          txn.setLong(1, ++id);
          txn.setString(2, Uid.next());
          txn.setLong(3, ACCOUNTS + 1 + h / HELD_SECURITIES);
          txn.setString(4, d.toString());
          txn.addBatch();
          activity.setLong(1, id);
          activity.setLong(2, 1 + h % SECURITIES);
          activity.addBatch();
        }
        txn.executeBatch();
        activity.executeBatch();
      }
    }
  }

  private static void schedules(
      Connection c, Random rnd, long[] accounts, long[] payees, List<Long> expense)
      throws SQLException {
    String[] frequencies = {"monthly", "weekly", "yearly", "semi_monthly"};
    try (PreparedStatement sch =
            c.prepareStatement(
                "insert into schedule(id, uid, account_id, payee_id, amount_cents, amount_method,"
                    + " frequency, interval_count, month_day, month_day_2, start_on, next_due_on)"
                    + " values (?, ?, ?, ?, ?, 'fixed', ?, ?, ?, ?, '2020-01-01', ?)");
        PreparedStatement line =
            c.prepareStatement(
                "insert into schedule_split(uid, schedule_id, line_no, amount_cents, category_id,"
                    + " transfer_account_id) values (?, ?, 0, ?, ?, ?)")) {
      for (int i = 1; i <= SCHEDULES; i++) {
        int account = i <= 20 ? 0 : rnd.nextInt(ACCOUNTS);
        String frequency = frequencies[i % frequencies.length];
        long cents = -(1_000 + rnd.nextInt(300_000));
        sch.setLong(1, i);
        sch.setString(2, Uid.next());
        sch.setLong(3, accounts[account]);
        sch.setLong(4, payees[rnd.nextInt(payees.length)]);
        sch.setLong(5, cents);
        sch.setString(6, frequency);
        sch.setInt(7, frequency.equals("weekly") && i % 2 == 0 ? 2 : 1);
        sch.setObject(8, frequency.equals("semi_monthly") ? 1 : null);
        sch.setObject(9, frequency.equals("semi_monthly") ? 15 : null);
        sch.setString(10, LocalDate.of(2026, 1, 1 + rnd.nextInt(28)).toString());
        sch.addBatch();
        boolean transfer = i % 10 == 0;
        int other = (account + 1 + rnd.nextInt(ACCOUNTS - 1)) % ACCOUNTS;
        line.setString(1, Uid.next());
        line.setLong(2, i);
        line.setLong(3, cents);
        line.setObject(4, transfer ? null : pick(rnd, expense));
        line.setObject(5, transfer ? accounts[other] : null);
        line.addBatch();
      }
      sch.executeBatch();
      line.executeBatch();
    }
  }

  // ---- measure ---------------------------------------------------------------------------------

  private static void measure(Path file, byte[] key, int cacheKib, String label, Path sample)
      throws Exception {
    Map<String, Double> ms = new LinkedHashMap<>();
    Log log = quietLog();

    long t = System.nanoTime();
    Book book = PerfBooks.open(file, key, cacheKib, log);
    Object accountCount = book.dsl().fetchValue("select count(*) from account");
    ms.put("open", since(t));
    if (!(accountCount instanceof Number n) || n.intValue() != ACCOUNTS + INVESTMENT_ACCOUNTS) {
      throw new IllegalStateException("not the perf book, or one made before this version");
    }

    Config config =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            Path.of("perf-data-dir"),
            true,
            Path.of("perf-data-dir").resolve("logs"),
            Duration.ofSeconds(15));
    Clock clock = Clock.fixed(Instant.parse(TODAY + "T12:00:00Z"), ZoneOffset.UTC);
    WindowTracker tracker = WindowTracker.counting();
    Javalin app = SignedInServer.create(config, log, tracker, null, book, clock, null);
    app.start(config.host(), config.port());
    try {
      String main = accountUid(book, MAIN);
      HttpClient http = HttpClient.newHttpClient();
      String base = "http://127.0.0.1:" + app.port();
      // Untimed: the cold JVM's first request warms the HTTP client, Javalin and JSON, which
      // would otherwise land on the first timed screen action.
      get(http, base + "/api/health");
      ms.put("accounts", get(http, base + "/api/accounts"));
      String register = base + "/api/accounts/" + main + "/register";
      ms.put("registerFirst", get(http, register + "?direction=backward&limit=100"));
      ms.put("registerFrom", get(http, register + "?from=2010-07-01&limit=100"));
      // A page reached by a cursor in the middle of the account: unlike a page that starts at
      // `from`, it counts the rows before it for its position. The cursor is read untimed.
      String cursor =
          new ObjectMapper()
              .readTree(body(http, register + "?from=2010-07-01&limit=1"))
              .path("nextCursor")
              .asText(null);
      if (cursor == null) {
        throw new IllegalStateException("no cursor for the deep page");
      }
      ms.put("registerDeep", get(http, register + "?cursor=" + cursor + "&limit=100"));
      String forecast = base + "/api/forecast?account=" + main;
      ms.put("forecast1y", get(http, forecast + "&until=2026-12-31"));
      ms.put("forecast5y", get(http, forecast + "&until=2030-12-31"));
      // The Home page's default 30 days, then a year.
      ms.put("spending30d", get(http, base + "/api/spending"));
      ms.put("spending1y", get(http, base + "/api/spending?from=2025-01-01&to=2025-12-31"));
      ms.put("investments", get(http, base + "/api/investments"));
      ms.put(
          "investmentTxns",
          get(
              http,
              base
                  + "/api/accounts/"
                  + accountUid(book, INVESTMENT)
                  + "/investment-transactions?direction=backward&limit=100"));
    } finally {
      app.stop();
      tracker.close();
    }

    // A WAL checkpoint of 2,000 rows of about 200 bytes each, written in one transaction. A second
    // connection stays open throughout: when the last connection closes, SQLite checkpoints by
    // itself, and the timed checkpoint would then find nothing to do.
    Connection holder = book.connection();
    try {
      try (Connection c = book.connection();
          Statement st = c.createStatement()) {
        st.execute("create table if not exists perf_scratch (x text not null) strict");
        st.execute("delete from perf_scratch");
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement("insert into perf_scratch values (?)")) {
          for (int i = 0; i < 2_000; i++) {
            ps.setString(1, "CANARY_PERF_SCRATCH_" + i + "_" + "x".repeat(180));
            ps.addBatch();
          }
          ps.executeBatch();
        }
        c.commit();
      }
      Path wal = file.resolveSibling(file.getFileName() + "-wal");
      if (!Files.exists(wal) || Files.size(wal) == 0) {
        throw new IllegalStateException("nothing in the WAL to checkpoint");
      }
      t = System.nanoTime();
      book.checkpoint();
      ms.put("checkpoint", since(t));
    } finally {
      holder.close();
    }

    // A directory of this run's own, so a file left by another run is never overwritten or deleted.
    Path copyDir = Files.createTempDirectory(file.toAbsolutePath().getParent(), "perf-copy-");
    Path copy = copyDir.resolve("copy.book");
    try {
      t = System.nanoTime();
      try (Connection c = book.connection();
          Statement st = c.createStatement()) {
        st.execute("vacuum into '" + copy.toAbsolutePath().toString().replace("'", "''") + "'");
      }
      ms.put("vacuumInto", since(t));
      Files.delete(copy);
      // The full backup's copy since issue #280: the file, byte for byte, under the write lock.
      t = System.nanoTime();
      book.copyTo(copy);
      ms.put("fileCopy", since(t));
    } finally {
      Files.deleteIfExists(copy);
      Files.delete(copyDir);
    }
    book.close();

    // An import's files are always encrypted (D18.7), so there is none on xerial's driver.
    if (Cipher.AVAILABLE) {
      ms.put(
          "import",
          importSample(
              Files.createTempDirectory(file.toAbsolutePath().getParent(), "perf-import-"),
              key,
              sample,
              log));
    }

    StringBuilder line = new StringBuilder("RESULT ").append(label);
    for (Map.Entry<String, Double> e : ms.entrySet()) {
      line.append(' ')
          .append(e.getKey())
          .append('=')
          .append(String.format(Locale.ROOT, "%.1f", e.getValue()));
    }
    System.out.println(line);
  }

  private static String accountUid(Book book, String name) throws SQLException {
    try (Connection c = book.connection();
        PreparedStatement ps = c.prepareStatement("select uid from account where name = ?")) {
      ps.setString(1, name);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getString(1);
      }
    }
  }

  /**
   * Extract the synthetic sample and import it into a new book, encrypted or not. {@code dir} is a
   * new directory of this run's own, deleted at the end.
   */
  private static double importSample(Path dir, byte[] key, Path sample, Log log)
      throws IOException {
    try {
      long t = System.nanoTime();
      Path work = Files.createDirectory(dir.resolve("work"));
      try (Extraction extracted =
              new MnyExtractor(dir.resolve("logs")).extract(sample, null, false, work);
          Book book = Book.create(dir.resolve("book.sqlite"), key, log)) {
        MnyImport.run(
            book,
            extracted.staging(),
            extracted.key(),
            MnyImport.Confirmed.NONE,
            new MnyImport.NewBook("CANARY_PERF_IMPORT", "AUD", "en-AU"),
            log);
      }
      return since(t);
    } finally {
      try (Stream<Path> walk = Files.walk(dir)) {
        for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }

  /** An untimed GET's body, for this check's own use: it is never printed. */
  private static String body(HttpClient http, String url) throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    if (r.statusCode() != 200) {
      throw new IllegalStateException("status " + r.statusCode());
    }
    return r.body();
  }

  private static double get(HttpClient http, String url) throws Exception {
    long t = System.nanoTime();
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    double ms = since(t);
    if (r.statusCode() != 200) {
      // The status only: a body can hold the book's data.
      throw new IllegalStateException("status " + r.statusCode());
    }
    return ms;
  }

  private static double since(long t) {
    return (System.nanoTime() - t) / 1_000_000.0;
  }

  // ---- summarize -------------------------------------------------------------------------------

  private static void summarize(Path results) throws IOException {
    Map<String, Map<String, List<Double>>> byLabel = new LinkedHashMap<>();
    for (String line : Files.readAllLines(results, StandardCharsets.UTF_8)) {
      if (!line.startsWith("RESULT ")) {
        continue;
      }
      String[] parts = line.split(" ");
      Map<String, List<Double>> m = byLabel.computeIfAbsent(parts[1], k -> new LinkedHashMap<>());
      for (int i = 2; i < parts.length; i++) {
        String[] kv = parts[i].split("=");
        m.computeIfAbsent(kv[0], k -> new ArrayList<>()).add(Double.parseDouble(kv[1]));
      }
    }
    StringBuilder head = new StringBuilder("| ms, median / p95 (runs) |");
    StringBuilder rule = new StringBuilder("|---|");
    for (String label : byLabel.keySet()) {
      head.append(' ').append(label).append(" |");
      rule.append("---|");
    }
    System.out.println(head);
    System.out.println(rule);
    for (String metric : METRICS) {
      StringBuilder row = new StringBuilder("| ").append(metric).append(" |");
      for (Map<String, List<Double>> m : byLabel.values()) {
        List<Double> v = m.get(metric);
        row.append(' ');
        if (v == null) {
          row.append('-');
        } else {
          double[] a = v.stream().mapToDouble(Double::doubleValue).sorted().toArray();
          row.append(String.format(Locale.ROOT, "%.0f / %.0f (%d)", median(a), p95(a), a.length));
        }
        row.append(" |");
      }
      System.out.println(row);
    }
  }

  private static double median(double[] sorted) {
    int n = sorted.length;
    return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
  }

  /** Nearest rank. */
  private static double p95(double[] sorted) {
    int rank = (int) Math.ceil(0.95 * sorted.length);
    return sorted[Math.max(0, rank - 1)];
  }
}

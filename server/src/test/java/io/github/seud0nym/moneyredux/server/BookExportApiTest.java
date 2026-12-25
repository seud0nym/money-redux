package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.exceptionfactory.jagged.framework.stream.StandardDecryptingChannelFactory;
import com.exceptionfactory.jagged.framework.stream.StandardEncryptingChannelFactory;
import com.exceptionfactory.jagged.scrypt.ScryptRecipientStanzaReaderFactory;
import com.exceptionfactory.jagged.scrypt.ScryptRecipientStanzaWriterFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.RecoveryKey;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.Javalin;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The portable encrypted JSON export of a book and its restore, over HTTP (issue #374;
 * docs/schema-design.md D13). Written from the acceptance criteria before the feature. Synthetic
 * data, canary strings: no password, recovery key, row text, folder or file name may reach a log or
 * an error body.
 */
class BookExportApiTest {

  private static final String PASSWORD = "CANARY_PASSWORD_4e1b";
  private static final String WRONG_PASSWORD = "CANARY_WRONG_PASSWORD_c7d2";
  private static final String USER_PASSWORD = "CANARY_USER_PASSWORD_81aa";
  private static final String EXPORT_PASSWORD = "CANARY_EXPORT_PASSWORD_9b30";
  private static final String WRONG_EXPORT_PASSWORD = "CANARY_WRONG_EXPORT_PASSWORD_2c6f";
  private static final String BOOK_TITLE = "CANARY_BOOK_TITLE_5a7d";
  private static final String BANK = "CANARY_ACCOUNT_BANK_11fe";
  private static final String SAVINGS = "CANARY_ACCOUNT_SAVINGS_22fe";
  private static final String BROKER = "CANARY_ACCOUNT_BROKER_33fe";
  private static final String PAYEE = "CANARY_PAYEE_EXPORT_6d0c";
  private static final String DELETED_PAYEE = "CANARY_PAYEE_DELETED_70be";
  private static final String LATER_PAYEE = "CANARY_PAYEE_LATER_f482";
  private static final String MEMO = "CANARY_MEMO_a913";
  private static final String COUNTS = "CANARY_COUNTS_JSON_3b55";
  private static final String CANARY_DIR = "CANARY_EXPORT_API_DIR_d004";
  private static final String FRESH_DIR = "CANARY_FRESH_MACHINE_DIR_e771";
  private static final String BOOK_NAME = "CANARY_BOOK_NAME_88c1.sqlite";
  private static final String UPLOAD_NAME = "CANARY_UPLOAD_NAME_19d4.age";
  private static final String BOUNDARY = "moneyredux-test-boundary-77aa";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;
  private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(UTF_8);
  private static final ObjectMapper JSON = new ObjectMapper();

  /** More cents than a double holds exactly, so a float anywhere on the way shows. */
  private static final long HUGE_CENTS = 9_007_199_254_740_993L;

  /** Every byte value, so that nothing that treats the secret as text gets it back whole. */
  private static final byte[] SECRET = everyByte();

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<String> secrets = new ArrayList<>();
  private Path dataDir;
  private Path bookFile;
  private BookHolder holder;
  private Javalin app;
  private WindowTracker tracker;
  private String deletedPayeeUid;

  private record Resp(int status, byte[] bytes, HttpHeaders headers) {
    String body() {
      return new String(bytes, UTF_8);
    }

    JsonNode json() throws Exception {
      return JSON.readTree(bytes);
    }
  }

  @AfterEach
  void stop() {
    stopServer();
  }

  private void stopServer() {
    if (app != null) {
      app.stop();
      app = null;
    }
    if (tracker != null) {
      tracker.close();
      tracker = null;
    }
    if (holder != null) {
      holder.close();
      holder = null;
    }
  }

  /** Serves {@code file}, with the data folder beside it. */
  private void start(Path file) {
    bookFile = file;
    dataDir = file.getParent().resolve("data");
    restart();
  }

  private void restart() {
    stopServer();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            dataDir,
            true,
            tmp.resolve("logs"),
            bookFile,
            Duration.ofSeconds(15));
    holder = BookStarter.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> FROZEN_NANOS));
    tracker = WindowTracker.counting();
    app =
        SignedInServer.create(c, log, tracker, null, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  // ---- fixtures ----

  private static byte[] everyByte() {
    byte[] bytes = new byte[256];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) i;
    }
    return bytes;
  }

  private Path bookPath() {
    return tmp.resolve(CANARY_DIR).resolve(BOOK_NAME);
  }

  /** A path for another machine: its own folder, with no book yet. */
  private Path freshPath() {
    return tmp.resolve(FRESH_DIR).resolve(BOOK_NAME);
  }

  private static void exec(Connection c, String sql, Object... values) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        ps.setObject(i + 1, values[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long number(Connection c, String sql, Object... values) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        ps.setObject(i + 1, values[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "a fixture row is there");
        return rs.getLong(1);
      }
    }
  }

  private static long account(Connection c, String name, String kind, Long related, byte[] secret)
      throws Exception {
    String uid = Uid.next();
    exec(
        c,
        "insert into account (uid, name, kind, account_group_id, currency_code, opened_on,"
            + " related_account_id, include_in_forecast, account_number_secret) values"
            + " (?, ?, ?, (select min(id) from account_group), 'AUD', '2023-12-31', ?, 0, ?)",
        uid,
        name,
        kind,
        related,
        secret);
    return number(c, "select id from account where uid = ?", uid);
  }

  private static long txn(
      Connection c, long account, String postedOn, long cents, Long payee, Long run)
      throws Exception {
    String uid = Uid.next();
    exec(
        c,
        "insert into txn (uid, account_id, posted_on, kind, payee_id, memo, amount_cents,"
            + " import_run_id) values (?, ?, ?, 'standard', ?, ?, ?, ?)",
        uid,
        account,
        postedOn,
        payee,
        MEMO,
        cents,
        run);
    return number(c, "select id from txn where uid = ?", uid);
  }

  private static long split(Connection c, long txn, int line, long cents, Long category)
      throws Exception {
    String uid = Uid.next();
    exec(
        c,
        "insert into txn_split (uid, txn_id, line_no, amount_cents, category_id)"
            + " values (?, ?, ?, ?, ?)",
        uid,
        txn,
        line,
        cents,
        category);
    return number(c, "select id from txn_split where uid = ?", uid);
  }

  /**
   * Accounts (one linked to another, one with a secret), a payee, a deleted payee, an import run
   * with counts, a split transaction that sums to its parent, a transfer seen on both sides, and
   * amounts that are zero, negative and very large, at month and year ends.
   */
  private void fill(Book book) throws Exception {
    BookSetup.create(book.dsl(), BOOK_TITLE, "AUD", "en");
    deletedPayeeUid = Uid.next();
    try (Connection c = book.connection()) {
      long category = number(c, "select min(id) from category");
      long bank = account(c, BANK, "bank", null, SECRET);
      long savings = account(c, SAVINGS, "bank", null, null);
      account(c, BROKER, "investment", bank, null);
      String payeeUid = Uid.next();
      exec(
          c,
          "insert into payee (uid, name, default_category_id) values (?, ?, ?)",
          payeeUid,
          PAYEE,
          category);
      long payee = number(c, "select id from payee where uid = ?", payeeUid);
      exec(c, "insert into payee (uid, name) values (?, ?)", deletedPayeeUid, DELETED_PAYEE);
      exec(c, "delete from payee where uid = ?", deletedPayeeUid);
      String runUid = Uid.next();
      exec(
          c,
          "insert into import_run (uid, source, started_at_ms, finished_at_ms, status, counts_json)"
              + " values (?, 'mny', 1000, 2000, 'done', ?)",
          runUid,
          "{\"" + COUNTS + "\":1}");
      long run = number(c, "select id from import_run where uid = ?", runUid);

      long parent = txn(c, bank, "2024-12-31", -12_345, payee, run);
      split(c, parent, 0, -10_000, category);
      split(c, parent, 1, -2_345, category);
      long from = txn(c, bank, "2024-02-29", -501, null, null);
      long to = txn(c, savings, "2025-01-01", 501, null, null);
      long fromSplit = split(c, from, 0, -501, null);
      long toSplit = split(c, to, 0, 501, null);
      exec(c, "update txn_split set transfer_split_id = ? where id = ?", toSplit, fromSplit);
      exec(c, "update txn_split set transfer_split_id = ? where id = ?", fromSplit, toSplit);
      txn(c, savings, "2025-01-31", 0, null, null);
      txn(c, savings, "2025-02-28", HUGE_CENTS, null, null);
    }
  }

  /** A closed, filled plain book. */
  private Path plainBook(Path file) throws Exception {
    Files.createDirectories(file.getParent());
    try (Book b = Book.create(file, log)) {
      fill(b);
    }
    return file;
  }

  /** A closed, filled encrypted book and its key file (PASSWORD); returns the data key. */
  private byte[] encryptedBook(Path file) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Files.createDirectories(file.getParent());
    byte[] key = BookUnlock.newDataKey();
    try (Book b = Book.create(file, key, log)) {
      fill(b);
    }
    KeyFile.create(key, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    secrets.add(recoveryOf(key));
    secrets.add(recoveryOf(key).replace("-", ""));
    secrets.add(HexFormat.of().formatHex(key));
    return key;
  }

  private static String recoveryOf(byte[] key) {
    return new String(RecoveryKey.format(key));
  }

  /**
   * What the closed book holds, by uid: the rows of every table that is exported, and the values
   * and links of the seeded rows. Integer ids are local, so none is compared.
   */
  private List<String> contents(Path file, byte[] key) throws Exception {
    List<String> out = new ArrayList<>();
    try (Book b = key == null ? Book.open(file, log) : Book.open(file, key, log);
        Connection c = b.connection()) {
      for (String table : tables(c)) {
        out.add(table + "=" + number(c, "select count(*) from \"" + table + "\""));
      }
      rows(
          c,
          out,
          "select a.uid, a.name, a.kind, g.uid, r.uid, a.opened_on, hex(a.account_number_secret),"
              + " a.created_at_ms, a.updated_at_ms from account a"
              + " left join account_group g on g.id = a.account_group_id"
              + " left join account r on r.id = a.related_account_id order by a.uid");
      rows(
          c,
          out,
          "select p.uid, p.name, k.uid, p.created_at_ms, p.updated_at_ms from payee p"
              + " left join category k on k.id = p.default_category_id order by p.uid");
      rows(
          c,
          out,
          "select k.uid, k.name, p.uid from category k"
              + " left join category p on p.id = k.parent_id order by k.uid");
      rows(
          c,
          out,
          "select t.uid, a.uid, t.posted_on, t.amount_cents, p.uid, t.memo, i.uid,"
              + " t.created_at_ms, t.updated_at_ms from txn t join account a on a.id = t.account_id"
              + " left join payee p on p.id = t.payee_id"
              + " left join import_run i on i.id = t.import_run_id order by t.uid");
      rows(
          c,
          out,
          "select s.uid, t.uid, s.line_no, s.amount_cents, k.uid, o.uid from txn_split s"
              + " join txn t on t.id = s.txn_id left join category k on k.id = s.category_id"
              + " left join txn_split o on o.id = s.transfer_split_id order by s.uid");
      rows(c, out, "select uid, name, base_currency_code from book");
      rows(c, out, "select uid, source, status, started_at_ms from import_run order by uid");
    }
    return out;
  }

  /** The tables an export has a file for. */
  private static List<String> tables(Connection c) throws Exception {
    List<String> names = new ArrayList<>();
    rows(
        c,
        names,
        "select name from sqlite_master where type = 'table' and name not glob 'sqlite_*'"
            + " and name not in ('deleted_row', 'flyway_schema_history') order by name");
    return names;
  }

  private static void rows(Connection c, List<String> out, String sql) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      int columns = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        List<String> values = new ArrayList<>();
        for (int i = 1; i <= columns; i++) {
          values.add(String.valueOf(rs.getString(i)));
        }
        out.add(String.join("|", values));
      }
    }
  }

  private static boolean startsLikePlainSqlite(Path file) throws Exception {
    try (var in = Files.newInputStream(file)) {
      return java.util.Arrays.equals(in.readNBytes(SQLITE_HEADER.length), SQLITE_HEADER);
    }
  }

  // ---- the container ----

  /** The entries inside an export, in order. */
  private static Map<String, byte[]> open(byte[] container) throws Exception {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    var reader =
        ScryptRecipientStanzaReaderFactory.newRecipientStanzaReader(
            EXPORT_PASSWORD.getBytes(UTF_8));
    try (var age =
            new StandardDecryptingChannelFactory()
                .newDecryptingChannel(
                    Channels.newChannel(new ByteArrayInputStream(container)), List.of(reader));
        var zip = new ZipInputStream(Channels.newInputStream(age), UTF_8)) {
      for (ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
        entries.put(e.getName(), zip.readAllBytes());
      }
    }
    return entries;
  }

  /** A container of these entries, sealed with the export password at a small cost. */
  private static byte[] seal(Map<String, byte[]> entries) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    var writer =
        ScryptRecipientStanzaWriterFactory.newRecipientStanzaWriter(
            EXPORT_PASSWORD.getBytes(UTF_8), 2);
    try (var age =
            new StandardEncryptingChannelFactory()
                .newEncryptingChannel(Channels.newChannel(bytes), List.of(writer));
        var zip = new ZipOutputStream(Channels.newOutputStream(age), UTF_8)) {
      for (var e : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(e.getKey()));
        zip.write(e.getValue());
      }
    }
    return bytes.toByteArray();
  }

  private static ObjectNode manifestOf(Map<String, byte[]> entries) throws Exception {
    return (ObjectNode) JSON.readTree(entries.get("manifest.json"));
  }

  private static ObjectNode fileEntry(ObjectNode manifest, String name) {
    for (JsonNode f : manifest.get("files")) {
      if (f.get("name").asText().equals(name)) {
        return (ObjectNode) f;
      }
    }
    throw new AssertionError("the manifest has no entry " + name);
  }

  private static ArrayNode table(Map<String, byte[]> entries, String table) throws Exception {
    byte[] json = entries.get("tables/" + table + ".json");
    assertNotNull(json, "a file for table " + table);
    return (ArrayNode) JSON.readTree(json);
  }

  private static JsonNode row(ArrayNode rows, String field, String value) {
    for (JsonNode r : rows) {
      if (value.equals(r.path(field).asText())) {
        return r;
      }
    }
    throw new AssertionError("no row with that " + field);
  }

  private static String sha256(byte[] content) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
  }

  // ---- http ----

  private Resp send(HttpRequest.Builder b) throws Exception {
    HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
  }

  private Resp post(String path, String body) throws Exception {
    return send(
        request(path)
            .header("Content-Type", "application/json")
            .POST(
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)));
  }

  private Resp get(String path) throws Exception {
    return send(request(path).GET());
  }

  private static String q(String s) {
    return "\"" + s + "\"";
  }

  private Resp unlock(String password) throws Exception {
    return post("/api/book/unlock", "{\"password\":" + q(password) + "}");
  }

  private Resp exportRequest(String json) throws Exception {
    return post("/api/book/export", json);
  }

  private static String exportJson(String bookPassword) {
    return "{\"exportPassword\":" + q(EXPORT_PASSWORD) + ",\"password\":" + q(bookPassword) + "}";
  }

  /** A successful export's bytes, of a book whose password, if it has one, is PASSWORD. */
  private byte[] export() throws Exception {
    Resp r = exportRequest(exportJson(PASSWORD));
    assertEquals(200, r.status(), r.body());
    return r.bytes();
  }

  private static Map<String, String> fields(String... namesAndValues) {
    Map<String, String> m = new LinkedHashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      m.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return m;
  }

  /** POSTs a restore; the file goes last. */
  private Resp restore(byte[] file, String... namesAndValues) throws Exception {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    for (var f : fields(namesAndValues).entrySet()) {
      body.write(
          ("--"
                  + BOUNDARY
                  + "\r\nContent-Disposition: form-data; name=\""
                  + f.getKey()
                  + "\"\r\n\r\n"
                  + f.getValue()
                  + "\r\n")
              .getBytes(UTF_8));
    }
    body.write(
        ("--"
                + BOUNDARY
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + UPLOAD_NAME
                + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
            .getBytes(UTF_8));
    body.write(file);
    body.write(("\r\n--" + BOUNDARY + "--\r\n").getBytes(UTF_8));
    return send(
        request("/api/book/restore")
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .header("X-MoneyRedux-Request", "test")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())));
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
    assertNoCanary(r.body(), "an error body");
  }

  private void assertState(Resp r, String state, boolean encrypted) throws Exception {
    assertEquals(200, r.status(), r.body());
    assertEquals(state, r.json().get("state").asText());
    assertEquals(encrypted, r.json().get("encrypted").asBoolean());
  }

  private void assertNoCanary(String text, String where) {
    for (String s :
        List.of(
            PASSWORD,
            WRONG_PASSWORD,
            USER_PASSWORD,
            EXPORT_PASSWORD,
            WRONG_EXPORT_PASSWORD,
            BOOK_TITLE,
            BANK,
            SAVINGS,
            BROKER,
            PAYEE,
            DELETED_PAYEE,
            LATER_PAYEE,
            MEMO,
            COUNTS,
            CANARY_DIR,
            FRESH_DIR,
            BOOK_NAME,
            UPLOAD_NAME,
            Long.toString(HUGE_CENTS))) {
      assertFalse(text.contains(s), where + " holds a canary of length " + s.length());
    }
    for (String s : secrets) {
      assertFalse(text.contains(s), where + " holds a key of length " + s.length());
    }
  }

  private void assertNothingLogged() {
    assertNoCanary(logBuffer.toString(UTF_8), "the log");
  }

  private String servedPayees() throws Exception {
    Resp payees = get("/api/payees");
    assertEquals(200, payees.status(), payees.body());
    return payees.body();
  }

  private void addLaterPayee() throws Exception {
    Resp r = post("/api/payees", "{\"name\":" + q(LATER_PAYEE) + "}");
    assertEquals(201, r.status(), r.body());
  }

  /** Every entry under the data folder's import-tmp, relative to it. */
  private List<String> tempEntries() throws IOException {
    Path root = dataDir.resolve("import-tmp");
    if (!Files.exists(root)) {
      return List.of();
    }
    try (Stream<Path> walk = Files.walk(root)) {
      return walk.filter(p -> !p.equals(root))
          .map(p -> root.relativize(p).toString())
          .sorted()
          .toList();
    }
  }

  /** The server may delete a file just after it has answered, so wait a little. */
  private void assertNoTempLeft(List<String> before) throws Exception {
    for (int i = 0; i < 100 && !tempEntries().equals(before); i++) {
      Thread.sleep(20);
    }
    assertEquals(before, tempEntries(), "a temporary file was left in import-tmp");
  }

  private static void assertNoRekeyFiles(Path file) {
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".rekey")));
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".keys.new")));
  }

  private static List<Path> replaced(Path file) throws IOException {
    String prefix = file.getFileName() + ".replaced-";
    try (Stream<Path> all = Files.list(file.getParent())) {
      return all.filter(p -> p.getFileName().toString().startsWith(prefix))
          .filter(p -> !p.getFileName().toString().matches(".*(\\.keys|-wal|-shm|-journal)"))
          .toList();
    }
  }

  // ---- the export ----

  @Test
  void anExportIsAnAgeAttachmentWithNothingReadableAndLeavesNoTemporaryFile() throws Exception {
    start(plainBook(bookPath()));
    List<String> temp = tempEntries();

    // A plain book has no password of its own, so whatever is sent for it is ignored.
    Resp r = exportRequest(exportJson(WRONG_PASSWORD));

    assertEquals(200, r.status(), r.body());
    assertEquals("application/octet-stream", r.headers().firstValue("Content-Type").orElse(""));
    assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
    String disposition = r.headers().firstValue("Content-Disposition").orElse("");
    assertTrue(disposition.startsWith("attachment"), disposition);
    assertTrue(disposition.contains("money-redux-export.age"), disposition);
    assertFalse(disposition.contains("CANARY"), "the book's name is not used");
    String text = new String(r.bytes(), ISO_8859_1);
    assertTrue(text.startsWith("age-encryption.org/v1\n-> scrypt "), "an age v1 scrypt file");
    assertFalse(text.contains("CANARY"), "no row text in clear");
    assertFalse(text.contains("manifest.json"), "no entry name in clear");
    assertNoTempLeft(temp);
    assertNothingLogged();
  }

  @Test
  void theManifestNamesEveryTableFileWithItsSizeHashAndRowCount() throws Exception {
    Path file = plainBook(bookPath());
    start(file);
    long before = System.currentTimeMillis();
    Map<String, byte[]> entries = open(export());
    long after = System.currentTimeMillis();
    stopServer();

    List<String> names = new ArrayList<>(entries.keySet());
    assertEquals("manifest.json", names.remove(0), "the manifest comes first");
    ObjectNode manifest = manifestOf(entries);
    assertEquals(1, manifest.required("format").intValue());
    assertEquals("export", manifest.required("kind").textValue());
    assertFalse(manifest.required("encrypted").booleanValue());
    assertFalse(manifest.has("keyCheck"), "a plain book has no key to check");
    long createdAt = manifest.required("createdAtMs").longValue();
    assertTrue(createdAt >= before && createdAt <= after);

    try (Book b = Book.open(file, log);
        Connection c = b.connection()) {
      List<String> book = new ArrayList<>();
      rows(c, book, "select uid from book");
      assertEquals(book.get(0), manifest.required("bookUid").textValue());
      assertEquals(
          number(
              c,
              "select max(cast(version as integer)) from flyway_schema_history where success = 1"),
          manifest.required("schemaVersion").longValue());
      List<String> views = new ArrayList<>();
      rows(c, views, "select name from sqlite_master where type = 'view' and name glob 'v_chk_*'");
      assertEquals(views.size(), manifest.required("checks").size());
      for (String view : views) {
        assertEquals(
            number(c, "select count(*) from " + view),
            manifest.get("checks").required(view).longValue());
      }
      assertEquals(
          tables(c).stream().map(t -> "tables/" + t + ".json").sorted().toList(),
          names.stream().sorted().toList(),
          "one file per exported table, and no other");
      for (String t : tables(c)) {
        ObjectNode entry = fileEntry(manifest, "tables/" + t + ".json");
        assertEquals(
            number(c, "select count(*) from \"" + t + "\""), entry.get("rows").asLong(), t);
        assertEquals(entry.get("rows").asInt(), table(entries, t).size(), t);
      }
    }

    List<String> listed = new ArrayList<>();
    for (JsonNode f : manifest.required("files")) {
      String name = f.required("name").textValue();
      listed.add(name);
      assertEquals(entries.get(name).length, f.required("size").longValue(), name);
      assertEquals(sha256(entries.get(name)), f.required("sha256").textValue(), name);
    }
    assertEquals(names, listed, "in the zip's order");
    assertNothingLogged();
  }

  @Test
  void rowsReferToEachOtherByUidAndHoldNoIntegerId() throws Exception {
    start(plainBook(bookPath()));
    Map<String, byte[]> entries = open(export());

    for (var e : entries.entrySet()) {
      if (!e.getKey().startsWith("tables/")) {
        continue;
      }
      for (JsonNode r : JSON.readTree(e.getValue())) {
        assertFalse(r.has("id"), e.getKey());
        for (var field : r.properties()) {
          String name = field.getKey();
          if (name.endsWith("_id") && !name.equals("mny_id") && !name.equals("external_id")) {
            assertTrue(
                field.getValue().isNull() || field.getValue().isTextual(), e.getKey() + " " + name);
          }
        }
      }
    }

    ArrayNode accounts = table(entries, "account");
    JsonNode bank = row(accounts, "name", BANK);
    JsonNode broker = row(accounts, "name", BROKER);
    assertEquals(bank.required("uid").textValue(), broker.get("related_account_id").textValue());
    assertTrue(bank.required("related_account_id").isNull(), "null is explicit");
    assertEquals("AUD", bank.required("currency_code").textValue());
    assertArrayEquals(
        SECRET, Base64.getDecoder().decode(bank.required("account_number_secret").textValue()));
    assertTrue(broker.required("account_number_secret").isNull());

    ArrayNode txns = table(entries, "txn");
    JsonNode parent = row(txns, "posted_on", "2024-12-31");
    assertEquals(bank.get("uid").textValue(), parent.required("account_id").textValue());
    assertEquals(
        row(table(entries, "payee"), "name", PAYEE).get("uid").textValue(),
        parent.required("payee_id").textValue());
    assertTrue(parent.required("amount_cents").isIntegralNumber());
    assertEquals(-12_345, parent.get("amount_cents").longValue());
    assertEquals(HUGE_CENTS, row(txns, "posted_on", "2025-02-28").get("amount_cents").longValue());
    assertEquals(0, row(txns, "posted_on", "2025-01-31").required("amount_cents").intValue());

    ArrayNode splits = table(entries, "txn_split");
    long sum = 0;
    for (JsonNode s : splits) {
      if (parent.get("uid").textValue().equals(s.required("txn_id").textValue())) {
        sum += s.required("amount_cents").longValue();
      }
    }
    assertEquals(-12_345, sum, "the splits sum to their parent");
    JsonNode out = row(splits, "amount_cents", "-501");
    JsonNode in = row(splits, "amount_cents", "501");
    assertEquals(in.get("uid").textValue(), out.required("transfer_split_id").textValue());
    assertEquals(out.get("uid").textValue(), in.required("transfer_split_id").textValue());
    assertNothingLogged();
  }

  @Test
  void whatD13LeavesOutIsNotInTheExport() throws Exception {
    start(plainBook(bookPath()));
    Map<String, byte[]> entries = open(export());

    assertFalse(entries.containsKey("tables/deleted_row.json"));
    assertFalse(entries.containsKey("tables/flyway_schema_history.json"));
    assertFalse(entries.containsKey("book.keys"), "a plain book has none");
    assertEquals(1, table(entries, "import_run").size());
    assertFalse(table(entries, "import_run").get(0).has("counts_json"));
    for (var e : entries.entrySet()) {
      String text = new String(e.getValue(), UTF_8);
      assertFalse(text.contains(COUNTS), e.getKey());
      assertFalse(text.contains(DELETED_PAYEE), e.getKey());
      assertFalse(text.contains(deletedPayeeUid), e.getKey());
    }
    assertNothingLogged();
  }

  @Test
  void anExportRefusesAMissingOrEmptyExportPasswordAndUnknownFields() throws Exception {
    start(plainBook(bookPath()));
    List<String> temp = tempEntries();

    assertError(exportRequest("{}"), 400, "INVALID_REQUEST");
    assertError(exportRequest("{\"exportPassword\":\"\"}"), 400, "INVALID_REQUEST");
    assertError(
        exportRequest("{\"exportPassword\":" + q(EXPORT_PASSWORD) + ",\"extra\":true}"),
        400,
        "INVALID_REQUEST");
    assertError(
        exportRequest("{\"backupPassword\":" + q(EXPORT_PASSWORD) + "}"), 400, "INVALID_REQUEST");

    assertNoTempLeft(temp);
    assertNothingLogged();
  }

  @Test
  void anExportNeedsAnOpenBook() throws Exception {
    Files.createDirectories(freshPath().getParent());
    start(freshPath());
    String json = "{\"exportPassword\":" + q(EXPORT_PASSWORD) + "}";
    assertError(exportRequest(json), 409, "NO_BOOK");

    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertError(exportRequest(json), 423, "BOOK_LOCKED");
    assertNothingLogged();
  }

  @Test
  void serverModeExportsAnEncryptedBookOnlyWithItsPassword() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    List<String> temp = tempEntries();

    assertError(
        exportRequest("{\"exportPassword\":" + q(EXPORT_PASSWORD) + "}"),
        400,
        "BOOK_PASSWORD_NEEDED");
    assertError(exportRequest(exportJson(WRONG_PASSWORD)), 401, "UNLOCK_FAILED");

    assertNoTempLeft(temp);
    assertNothingLogged();
  }

  // ---- restore ----

  @Test
  void aPlainBooksExportRestoresEveryRowAndLinkOnAFreshMachine() throws Exception {
    Path source = plainBook(bookPath());
    start(source);
    byte[] export = export();
    stopServer();
    List<String> expected = contents(source, null);

    Path file = freshPath();
    start(file);
    List<String> temp = tempEntries();

    assertState(restore(export, "backupPassword", EXPORT_PASSWORD), "UNLOCKED", false);

    assertTrue(servedPayees().contains(PAYEE));
    assertTrue(startsLikePlainSqlite(file));
    assertFalse(Files.exists(KeyFile.pathFor(file)));
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    stopServer();
    assertEquals(expected, contents(file, null));
    try (Book b = Book.open(file, log);
        Connection c = b.connection()) {
      assertEquals(
          0, number(c, "select count(*) from deleted_row where row_key = ?", deletedPayeeUid));
      assertEquals(
          1, number(c, "select count(*) from import_run where counts_json is null"), "not carried");
    }
    assertNothingLogged();
  }

  @Test
  void aBookWithNoBookRowExportsANullUidAndRestores() throws Exception {
    Path source = bookPath();
    Files.createDirectories(source.getParent());
    try (Book b = Book.create(source, log);
        Connection c = b.connection()) {
      exec(c, "insert into payee (uid, name) values (?, ?)", Uid.next(), PAYEE);
    }
    start(source);
    byte[] export = export();

    assertTrue(manifestOf(open(export)).required("bookUid").isNull());
    start(freshPath());
    assertState(restore(export, "backupPassword", EXPORT_PASSWORD), "UNLOCKED", false);
    assertTrue(servedPayees().contains(PAYEE));
    assertNothingLogged();
  }

  @Test
  void anExportRestoresOverTheOpenBookWhichIsKept() throws Exception {
    Path file = plainBook(bookPath());
    start(file);
    byte[] export = export();
    addLaterPayee();
    List<String> temp = tempEntries();

    assertError(restore(export, "backupPassword", EXPORT_PASSWORD), 409, "BOOK_EXISTS");
    assertTrue(servedPayees().contains(LATER_PAYEE));
    assertState(
        restore(export, "backupPassword", EXPORT_PASSWORD, "confirmReplace", "true"),
        "UNLOCKED",
        false);

    String payees = servedPayees();
    assertTrue(payees.contains(PAYEE));
    assertFalse(payees.contains(LATER_PAYEE), "what was added after the export is gone");
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    stopServer();
    List<Path> kept = replaced(file);
    assertEquals(1, kept.size());
    assertTrue(String.join("\n", contents(kept.get(0), null)).contains(LATER_PAYEE));
    assertNothingLogged();
  }

  @Test
  void anEncryptedBooksExportHoldsTheKeyFileWithoutAnyUsersWrap() throws Exception {
    Path file = bookPath();
    byte[] key = encryptedBook(file);
    String user = KeyFile.userHolder(Uid.next());
    KeyFile keys = KeyFile.read(file, log);
    keys.withPasswordWrap(user, PasswordKey.utf8Nfc(USER_PASSWORD), key)
        .replace(file, keys.fileKeyId(), log);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    byte[] export = export();

    String clear = new String(export, ISO_8859_1);
    assertFalse(clear.contains("fileKeyId"), "no key file text in clear");
    Map<String, byte[]> entries = open(export);
    List<String> names = new ArrayList<>(entries.keySet());
    assertEquals(List.of("manifest.json", "book.keys"), names.subList(0, 2));
    ObjectNode manifest = manifestOf(entries);
    assertTrue(manifest.required("encrypted").booleanValue());
    assertTrue(manifest.required("keyCheck").textValue().matches("[0-9a-fA-F]+"));
    assertEquals("book.keys", manifest.get("files").get(0).get("name").textValue());
    assertEquals(
        sha256(entries.get("book.keys")), manifest.get("files").get(0).get("sha256").textValue());
    JsonNode wraps = JSON.readTree(entries.get("book.keys")).required("wraps");
    assertEquals(1, wraps.size());
    assertEquals("password", wraps.get(0).get("holder").textValue());
    for (byte[] content : entries.values()) {
      String text = new String(content, UTF_8);
      assertFalse(text.contains(user), "no user's wrap");
      assertFalse(text.contains(HexFormat.of().formatHex(key)), "no data key");
    }
    assertNothingLogged();
  }

  @Test
  void anEncryptedExportRestoresEncryptedWithTheBookPasswordOrTheRecoveryKey() throws Exception {
    Path source = bookPath();
    byte[] key = encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] export = export();
    stopServer();
    List<String> expected = contents(source, key);
    String recovery = recoveryOf(key);

    for (String[] secret :
        new String[][] {
          {"password", PASSWORD, FRESH_DIR}, {"recoveryKey", recovery, FRESH_DIR + "_2"}
        }) {
      Path file = tmp.resolve(secret[2]).resolve(BOOK_NAME);
      start(file);
      List<String> temp = tempEntries();

      assertState(
          restore(export, "backupPassword", EXPORT_PASSWORD, secret[0], secret[1]),
          "UNLOCKED",
          true);

      assertFalse(startsLikePlainSqlite(file), "the restored book is encrypted");
      assertTrue(Files.isRegularFile(KeyFile.pathFor(file)));
      assertNoRekeyFiles(file);
      assertNoTempLeft(temp);
      stopServer();
      // The same data key, and with it account_number_secret byte for byte.
      assertEquals(expected, contents(file, key));
      restart();
      assertState(get("/api/book/state"), "LOCKED", true);
      assertState(unlock(PASSWORD), "UNLOCKED", true);
      assertState(post("/api/book/lock", null), "LOCKED", true);
      assertState(
          post("/api/book/unlock", "{\"recoveryKey\":" + q(recovery) + "}"), "UNLOCKED", true);
    }
    assertNothingLogged();
  }

  @Test
  void anEncryptedExportIsNotRestoredWithoutTheRightSecrets() throws Exception {
    Path source = bookPath();
    encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] export = export();

    Path file = freshPath();
    Files.createDirectories(file.getParent());
    start(file);
    List<String> temp = tempEntries();
    String otherRecovery = recoveryOf(BookUnlock.newDataKey());
    secrets.add(otherRecovery);
    String b = "backupPassword";

    assertError(
        restore(export, b, WRONG_EXPORT_PASSWORD, "password", PASSWORD),
        401,
        "BACKUP_PASSWORD_WRONG");
    assertError(restore(export, b, EXPORT_PASSWORD), 400, "BACKUP_BOOK_SECRET_NEEDED");
    assertError(
        restore(export, b, EXPORT_PASSWORD, "password", WRONG_PASSWORD), 401, "UNLOCK_FAILED");
    assertError(
        restore(export, b, EXPORT_PASSWORD, "recoveryKey", otherRecovery), 401, "UNLOCK_FAILED");

    assertState(get("/api/book/state"), "NO_BOOK", false);
    assertFalse(Files.exists(file), "no book was made");
    assertFalse(Files.exists(KeyFile.pathFor(file)), "no key file was made");
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    assertNothingLogged();
  }

  @Test
  void aDamagedOrTamperedExportIsInvalidAndTheLiveBookIsUnchanged() throws Exception {
    Path file = plainBook(bookPath());
    start(file);
    byte[] export = export();
    addLaterPayee();
    List<String> temp = tempEntries();

    byte[] flipped = export.clone();
    flipped[flipped.length / 2] ^= 0x01;

    Map<String, byte[]> wrongCount = open(export);
    ObjectNode manifest = manifestOf(wrongCount);
    ObjectNode payees = fileEntry(manifest, "tables/payee.json");
    payees.put("rows", payees.get("rows").asLong() + 1);
    wrongCount.put("manifest.json", JSON.writeValueAsBytes(manifest));

    Map<String, byte[]> wrongHash = open(export);
    manifest = manifestOf(wrongHash);
    fileEntry(manifest, "tables/payee.json").put("sha256", "0".repeat(64));
    wrongHash.put("manifest.json", JSON.writeValueAsBytes(manifest));

    // The manifest agrees with the file, but a transaction's account is not there.
    Map<String, byte[]> brokenLink = open(export);
    ArrayNode txns = table(brokenLink, "txn");
    ((ObjectNode) txns.get(0)).put("account_id", Uid.next());
    byte[] changed = JSON.writeValueAsBytes(txns);
    brokenLink.put("tables/txn.json", changed);
    manifest = manifestOf(brokenLink);
    ObjectNode entry = fileEntry(manifest, "tables/txn.json");
    entry.put("size", changed.length);
    entry.put("sha256", sha256(changed));
    brokenLink.put("manifest.json", JSON.writeValueAsBytes(manifest));

    // The control for the changed ones: opening and sealing again is accepted, below.
    byte[] resealed = seal(open(export));
    for (byte[] bad : List.of(flipped, seal(wrongCount), seal(wrongHash), seal(brokenLink))) {
      assertError(
          restore(bad, "backupPassword", EXPORT_PASSWORD, "confirmReplace", "true"),
          400,
          "BACKUP_INVALID");
      assertTrue(servedPayees().contains(LATER_PAYEE), "the live book is unchanged");
      assertNoRekeyFiles(file);
    }
    assertEquals(List.of(), replaced(file));
    assertNoTempLeft(temp);

    assertState(
        restore(resealed, "backupPassword", EXPORT_PASSWORD, "confirmReplace", "true"),
        "UNLOCKED",
        false);
    assertNothingLogged();
  }

  @Test
  void anExportOfANewerFormatOrSchemaIsTooNew() throws Exception {
    Path file = plainBook(bookPath());
    start(file);
    byte[] export = export();
    addLaterPayee();
    List<String> temp = tempEntries();

    for (String field : new String[] {"format", "schemaVersion"}) {
      Map<String, byte[]> entries = open(export);
      ObjectNode manifest = manifestOf(entries);
      manifest.put(field, manifest.get(field).intValue() + 1);
      entries.put("manifest.json", JSON.writeValueAsBytes(manifest));
      assertError(
          restore(seal(entries), "backupPassword", EXPORT_PASSWORD, "confirmReplace", "true"),
          400,
          "BACKUP_TOO_NEW");
    }

    assertTrue(servedPayees().contains(LATER_PAYEE), "the live book is unchanged");
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    assertNothingLogged();
  }
}

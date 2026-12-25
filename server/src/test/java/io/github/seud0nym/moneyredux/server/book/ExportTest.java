package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import io.github.seud0nym.moneyredux.server.book.BackupException.Reason;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A portable export and its restore, from the inside (docs/schema-design.md D13; issue #374): that
 * no table, column or reference is lost, whatever schema version the export is of, and what a
 * restore refuses. Synthetic data, canary strings.
 */
class ExportTest {

  private static final byte[] EXPORT_PASSWORD = "CANARY_EXPORT_PASSWORD_90c2".getBytes(UTF_8);
  private static final byte[] PASSWORD = "CANARY_BOOK_PASSWORD_90c2".getBytes(UTF_8);
  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final long BIG = Long.MAX_VALUE - 7;

  @TempDir Path tmp;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(out, true, UTF_8));

  // ---- fixtures --------------------------------------------------------------------------------

  private Path folder(String name) throws IOException {
    return Files.createDirectories(tmp.resolve("CANARY_PERSON_EXPORT_90c2").resolve(name));
  }

  /** An empty book of an earlier schema version. */
  private Book bookAt(int version, byte[] key) throws IOException {
    Path file = folder("from").resolve("book-" + Uid.next() + ".db");
    Files.createFile(file);
    return Book.createAt(file, key, version, log);
  }

  /** Adds a row, leaving out the columns this schema version does not have yet. */
  private static void add(DSLContext dsl, String table, Object... namesAndValues) {
    List<String> columns =
        dsl.fetch("select name from pragma_table_info(?)", table).getValues(0, String.class);
    if (columns.isEmpty()) {
      return;
    }
    Map<Field<Object>, Object> row = new LinkedHashMap<>();
    if (columns.contains("uid")) {
      row.put(DSL.field(DSL.name("uid")), Uid.next());
    }
    for (int i = 0; i < namesAndValues.length; i += 2) {
      if (columns.contains((String) namesAndValues[i])) {
        row.put(DSL.field(DSL.name((String) namesAndValues[i])), namesAndValues[i + 1]);
      }
    }
    dsl.insertInto(DSL.table(DSL.name(table))).set(row).execute();
  }

  /** A row or more in every table, with references both ways between tables and within them. */
  private static void fill(Book book) {
    book.dsl()
        .transaction(
            t -> {
              DSLContext d = t.dsl();
              d.execute("pragma defer_foreign_keys = on");
              add(d, "currency", "code", "AUD", "minor_units", 2, "is_enabled", 1);
              add(d, "currency", "code", "USD", "minor_units", 2, "is_enabled", 1);
              add(d, "book", "id", 1, "name", "CANARY_BOOK", "base_currency_code", "AUD");
              add(d, "app_user", "id", 7, "subject", "CANARY_SUBJECT", "display_name", "CANARY");
              add(
                  d,
                  "user_setting",
                  "user_id",
                  7,
                  "locale",
                  "en-AU",
                  "fy_start_month",
                  7,
                  "fy_start_day",
                  1,
                  "first_day_of_week",
                  1);
              add(
                  d,
                  "exchange_rate",
                  "from_code",
                  "AUD",
                  "to_code",
                  "USD",
                  "as_of",
                  "2026-01-31",
                  "rate_e12",
                  BIG,
                  "source",
                  "manual");
              add(
                  d,
                  "import_run",
                  "id",
                  3,
                  "source",
                  "mny",
                  "started_at_ms",
                  5,
                  "finished_at_ms",
                  6,
                  "status",
                  "done",
                  "counts_json",
                  "{\"CANARY_COUNT\":1}");
              add(d, "account_group", "id", 9, "name", "CANARY_GROUP");
              add(d, "institution", "id", 4, "name", "CANARY_BANK", "notes", "a \"b\"\n\\ é 日本 🏦");
              account(d, 12, "CANARY_CARD", "credit_card", 11);
              account(d, 11, "CANARY_LOAN", "loan", null);
              account(d, 15, "CANARY_SHARES", "investment", 16);
              account(d, 16, "CANARY_CASH", "bank", null);
              // Moved under a category made after it, so its id comes before its parent's.
              category(d, 22, null, 0, "CANARY_TOP");
              category(d, 21, 22L, 1, "CANARY_CHILD");
              category(d, 23, 21L, 2, "CANARY_GRANDCHILD");
              add(d, "payee", "id", 31, "name", "CANARY_PAYEE", "default_category_id", 23);
              add(
                  d,
                  "payee_alias",
                  "payee_id",
                  31,
                  "match_type",
                  "exact",
                  "pattern",
                  "CANARY_ALIAS");
              add(d, "classification", "id", 41, "name", "CANARY_CLASS");
              value(d, 51, 52L);
              value(d, 52, null);
              ledger(d);
              loan(d);
              investments(d);
              planning(d);
              add(d, "account_kind_default", "kind", "bank", "account_group_id", 9);
              add(d, "user_forecast_account", "user_id", 7, "account_id", 16);
              add(d, "statement_cleared_before", "statement_id", 71, "txn_id", 62);
              add(
                  d,
                  "user_home_panel",
                  "user_id",
                  7,
                  "panel",
                  "bills",
                  "sort_order",
                  0,
                  "is_collapsed",
                  0,
                  "is_hidden",
                  1);
            });
  }

  private static void account(DSLContext d, long id, String name, String kind, Integer related) {
    add(
        d,
        "account",
        "id",
        id,
        "name",
        name,
        "kind",
        kind,
        "account_group_id",
        9,
        "institution_id",
        4,
        "currency_code",
        "AUD",
        "opened_on",
        "2020-02-29",
        "related_account_id",
        related,
        "include_in_forecast",
        0,
        "account_number_secret",
        kind.equals("bank") ? new byte[] {1, 0, -1, 127} : null,
        "loyalty_program_id",
        kind.equals("credit_card") ? 81 : null);
  }

  private static void category(DSLContext d, long id, Long parent, int depth, String name) {
    // The trigger wants the parent first, so the ids are given out of order.
    add(
        d,
        "category",
        "id",
        id,
        "parent_id",
        parent,
        "depth",
        depth,
        "kind",
        "expense",
        "name",
        name);
  }

  private static void value(DSLContext d, long id, Long parent) {
    add(
        d,
        "classification_value",
        "id",
        id,
        "classification_id",
        41,
        "parent_id",
        parent,
        "name",
        "CANARY_VALUE_" + id);
  }

  private static void txn(DSLContext d, long id, long account, String kind, long cents, String on) {
    add(
        d,
        "txn",
        "id",
        id,
        "account_id",
        account,
        "posted_on",
        on,
        "kind",
        kind,
        "payee_id",
        31,
        "memo",
        "CANARY_MEMO_" + id,
        "amount_cents",
        cents,
        "cleared_state",
        id == 62 ? "cleared" : "uncleared",
        "statement_id",
        id == 62 ? 71 : null,
        "import_run_id",
        3,
        "mny_id",
        id * 10,
        "schedule_id",
        id == 61 ? 91 : null,
        "schedule_occurrence_on",
        id == 61 ? on : null,
        "revision",
        id);
  }

  private static void ledger(DSLContext d) {
    txn(d, 61, 16, "standard", -500, "2026-03-31");
    txn(d, 62, 12, "standard", 500, "2026-03-31");
    // The same day as the first, and made after it.
    txn(d, 63, 16, "standard", 0, "2026-03-31");
    add(
        d,
        "txn_split",
        "id",
        101,
        "txn_id",
        61,
        "line_no",
        0,
        "amount_cents",
        -500,
        "transfer_split_id",
        102);
    add(
        d,
        "txn_split",
        "id",
        102,
        "txn_id",
        62,
        "line_no",
        0,
        "amount_cents",
        500,
        "transfer_split_id",
        101);
    add(
        d,
        "txn_split",
        "id",
        103,
        "txn_id",
        63,
        "line_no",
        0,
        "amount_cents",
        0,
        "category_id",
        23);
    add(
        d,
        "statement",
        "id",
        71,
        "account_id",
        12,
        "statement_on",
        "2026-04-30",
        "opening_balance_cents",
        -500,
        "closing_balance_cents",
        0,
        "status",
        "open",
        "adjustment_txn_id",
        62);
    add(d, "txn_classification", "txn_id", 61, "classification_id", 41, "value_id", 51);
    add(d, "split_classification", "split_id", 103, "classification_id", 41, "value_id", 52);
  }

  private static void loan(DSLContext d) {
    add(d, "loan", "account_id", 11, "interest_rule", "monthly_rate", "interest_category_id", 23);
    add(d, "loan_rate", "account_id", 11, "effective_on", "2026-01-01", "annual_rate_e6", 62_500);
  }

  private static void investments(DSLContext d) {
    add(d, "security", "id", 111, "name", "CANARY_SHARE", "kind", "share", "currency_code", "AUD");
    add(
        d,
        "security_price",
        "security_id",
        111,
        "as_of",
        "2026-02-28",
        "price_e10",
        BIG,
        "source",
        "manual");
    add(
        d,
        "security_split",
        "security_id",
        111,
        "effective_on",
        "2026-02-28",
        "new_units",
        2,
        "old_units",
        1);
    txn(d, 64, 15, "investment", 0, "2026-02-01");
    txn(d, 65, 15, "investment", 0, "2026-02-02");
    for (long id = 64; id <= 65; id++) {
      add(
          d,
          "investment_txn",
          "txn_id",
          id,
          "security_id",
          111,
          "activity",
          id == 64 ? "transfer_out" : "transfer_in",
          "quantity_e8",
          100_000_000,
          "total_cents",
          0,
          "transfer_txn_id",
          129 - id);
    }
    txn(d, 66, 16, "standard", 0, "2026-02-01");
    add(
        d,
        "txn_split",
        "id",
        104,
        "txn_id",
        66,
        "line_no",
        0,
        "amount_cents",
        0,
        "investment_txn_id",
        64);
    add(
        d,
        "investment_lot",
        "id",
        121,
        "account_id",
        15,
        "security_id",
        111,
        "open_txn_id",
        65,
        "opened_on",
        "2026-02-02",
        "quantity_e8",
        100_000_000);
    add(
        d,
        "lot_disposal",
        "lot_id",
        121,
        "close_txn_id",
        64,
        "closed_on",
        "2026-02-03",
        "quantity_e8",
        1);
  }

  private static void planning(DSLContext d) {
    add(d, "loyalty_program", "id", 81, "name", "CANARY_POINTS", "unit", "points");
    add(
        d,
        "loyalty_program_payee",
        "program_id",
        81,
        "payee_id",
        31,
        "units_e6",
        1,
        "spend_cents",
        1);
    add(
        d,
        "loyalty_award",
        "program_id",
        81,
        "account_id",
        12,
        "txn_id",
        62,
        "awarded_on",
        "2026-04-01",
        "units_e6",
        -1);
    add(
        d,
        "schedule",
        "id",
        91,
        "account_id",
        16,
        "payee_id",
        31,
        "amount_cents",
        -500,
        "amount_method",
        "fixed",
        "frequency",
        "monthly",
        "start_on",
        "2026-01-31");
    add(
        d,
        "schedule_split",
        "schedule_id",
        91,
        "line_no",
        0,
        "amount_cents",
        -500,
        "transfer_account_id",
        12);
    add(
        d,
        "schedule_exception",
        "schedule_id",
        91,
        "occurrence_on",
        "2026-02-28",
        "action",
        "skip");
    add(d, "budget_group", "id", 131, "kind", "expense", "name", "CANARY_BUDGET");
    add(d, "budget_line", "id", 141, "group_id", 131, "category_id", 23, "is_custom", 1);
    add(d, "budget_line_month", "line_id", 141, "month", 12, "amount_cents", 100);
    add(d, "savings_goal", "name", "CANARY_GOAL", "account_id", 16);
  }

  private byte[] export(Book book, KeyFile keys) throws IOException {
    Path made = Backup.export(book, keys, EXPORT_PASSWORD, Long.MAX_VALUE, folder("spool"), log);
    try (Stream<Path> left = Files.list(made.getParent())) {
      assertEquals(List.of(made), left.toList(), "only the export is left");
    }
    byte[] bytes = Files.readAllBytes(made);
    Files.delete(made);
    return bytes;
  }

  private static Map<String, byte[]> open(byte[] container) throws Exception {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    var reader = ScryptRecipientStanzaReaderFactory.newRecipientStanzaReader(EXPORT_PASSWORD);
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

  /** The files of the tables only. */
  private static Map<String, String> tables(byte[] container) throws Exception {
    Map<String, String> tables = new LinkedHashMap<>();
    open(container)
        .forEach(
            (name, bytes) -> {
              if (name.startsWith("tables/")) {
                tables.put(name, new String(bytes, UTF_8));
              }
            });
    return tables;
  }

  /** The same export with an entry replaced, and the manifest then made to name what is there. */
  private static byte[] with(byte[] container, String name, byte[] content, Consumer<JsonNode> more)
      throws Exception {
    Map<String, byte[]> entries = open(container);
    entries.put(name, content);
    ObjectNode manifest = (ObjectNode) JSON.readTree(entries.get(Backup.MANIFEST_ENTRY));
    for (JsonNode f : manifest.get("files")) {
      if (f.get("name").asText().equals(name)) {
        ((ObjectNode) f)
            .put("size", content.length)
            .put(
                "sha256",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)));
      }
    }
    more.accept(manifest);
    entries.put(Backup.MANIFEST_ENTRY, JSON.writeValueAsBytes(manifest));
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    var writer = ScryptRecipientStanzaWriterFactory.newRecipientStanzaWriter(EXPORT_PASSWORD, 2);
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

  private byte[] withTable(byte[] container, String table, String from, String to)
      throws Exception {
    String name = "tables/" + table + ".json";
    String was = new String(open(container).get(name), UTF_8);
    assertTrue(was.contains(from), "the fixture has what is to be changed");
    return with(container, name, was.replace(from, to).getBytes(UTF_8), m -> {});
  }

  private Backup.Staged stage(byte[] container, byte[] password, char[] recoveryKey, Path book) {
    return Backup.stage(
        () -> new ByteArrayInputStream(container),
        EXPORT_PASSWORD,
        password,
        recoveryKey,
        book,
        log);
  }

  private void assertRefused(Reason reason, byte[] container, byte[] password, char[] recoveryKey)
      throws IOException {
    Path folder = folder("to-" + Uid.next());
    BackupException e =
        assertThrows(
            BackupException.class,
            () -> stage(container, password, recoveryKey, folder.resolve("book.db")));
    assertEquals(reason, e.reason());
    try (Stream<Path> left = Files.list(folder)) {
      assertEquals(List.of(), left.toList());
    }
    assertNothingSecret();
  }

  private void assertNothingSecret() {
    assertFalse(out.toString(UTF_8).contains("CANARY_"), "a canary is in the log");
  }

  // ---- nothing is lost -------------------------------------------------------------------------

  @Test
  void everyTableComesBackAsItWas() throws Exception {
    byte[] export;
    try (Book book = bookAt(Book.latestSchemaVersion(), null)) {
      fill(book);
      for (var table : ExportTables.of(book.dsl())) {
        assertTrue(
            book.dsl().fetchCount(DSL.table(DSL.name(table.name()))) > 0,
            "the fixture needs a row of " + table.name());
      }
      export = export(book, null);
    }
    Path to = folder("to").resolve("book.db");

    stage(export, null, null, to);

    assertFalse(Files.exists(Rekey.idsPathFor(Rekey.copyPathFor(to))));
    try (Book book = Book.open(Rekey.copyPathFor(to), log)) {
      // Every row, time and revision, and in the same order, or the files would differ.
      assertEquals(tables(export), tables(export(book, null)));
      assertEquals(
          List.of("CANARY_MEMO_61", "CANARY_MEMO_63"),
          book.dsl()
              .fetch(
                  "select memo from txn where posted_on = '2026-03-31' and account_id ="
                      + " (select id from account where name = 'CANARY_CASH') order by id")
              .getValues(0));
      assertEquals(0, book.dsl().fetchCount(DSL.table("deleted_row")));
    }
    assertNothingSecret();
  }

  /** A new table or column that breaks this would be exported with an id that means nothing. */
  @Test
  void everyIdInTheSchemaIsLeftOutOrIsAReference() throws Exception {
    try (Book book = bookAt(Book.latestSchemaVersion(), null)) {
      for (var table : ExportTables.of(book.dsl())) {
        for (var column : table.columns()) {
          String name = column.name();
          if (name.endsWith("_id") && !name.equals("mny_id") && !name.equals("external_id")) {
            assertNotNull(column.refersTo(), table.name() + "." + name);
          }
        }
      }
    }
  }

  static IntStream versions() {
    return IntStream.range(1, Book.latestSchemaVersion());
  }

  @ParameterizedTest
  @MethodSource("versions")
  void anExportOfAnOlderSchemaIsRestoredAndBroughtUpToDate(int version) throws Exception {
    byte[] export;
    int txns;
    try (Book book = bookAt(version, null)) {
      fill(book);
      txns = book.dsl().fetchCount(DSL.table("txn"));
      export = export(book, null);
    }
    assertEquals(
        version,
        JSON.readTree(open(export).get(Backup.MANIFEST_ENTRY)).get("schemaVersion").asInt());
    Path to = folder("to").resolve("book.db");

    stage(export, null, null, to);

    try (Book book = Book.open(Rekey.copyPathFor(to), log)) {
      assertEquals(txns, book.dsl().fetchCount(DSL.table("txn")));
      assertEquals(
          Book.latestSchemaVersion(),
          JSON.readTree(open(export(book, null)).get(Backup.MANIFEST_ENTRY))
              .get("schemaVersion")
              .asInt());
    }
  }

  // ---- what is refused -------------------------------------------------------------------------

  @Test
  void rowsThatAreNotWhatTheSchemaWantsAreRefused() throws Exception {
    byte[] export;
    try (Book book = bookAt(Book.latestSchemaVersion(), null)) {
      fill(book);
      export = export(book, null);
    }
    // The control: opening and sealing it again is harmless.
    stage(
        withTable(export, "payee", "CANARY_PAYEE", "CANARY"),
        null,
        null,
        folder("ok").resolve("b"));

    // Another type, a column too few, one too many, one twice, and a nested value.
    assertRefused(Reason.INVALID, withTable(export, "payee", "\"CANARY_PAYEE\"", "5"), null, null);
    assertRefused(
        Reason.INVALID, withTable(export, "payee", "\"name\":\"CANARY_PAYEE\",", ""), null, null);
    assertRefused(
        Reason.INVALID, withTable(export, "payee", "\"name\":", "\"id\":1,\"name\":"), null, null);
    assertRefused(
        Reason.INVALID,
        withTable(export, "payee", "\"name\":", "\"name\":\"x\",\"name\":"),
        null,
        null);
    assertRefused(Reason.INVALID, withTable(export, "payee", "\"CANARY_PAYEE\"", "[]"), null, null);
    // A row that is in no file, though it is a uid; and what only the schema's checks refuse.
    String uid = JSON.readTree(open(export).get("tables/payee.json")).get(0).get("uid").asText();
    assertRefused(Reason.CHECK_FAILED, withTable(export, "payee", uid, Uid.next()), null, null);
    assertRefused(
        Reason.CHECK_FAILED, withTable(export, "txn", "2026-03-31", "2026-03-32"), null, null);
    assertRefused(
        Reason.CHECK_FAILED,
        withTable(export, "loan", "monthly_rate", "CANARY_NO_RULE"),
        null,
        null);
    // Rows the checks accept, but whose sums are not the manifest's.
    assertRefused(
        Reason.CHECK_FAILED,
        withTable(export, "txn", "\"amount_cents\":-500", "\"amount_cents\":-501"),
        null,
        null);
  }

  @ParameterizedTest
  @ValueSource(strings = {"book.db", "tables/../payee.json", "CANARY_FILE"})
  void aFileThatAnExportDoesNotHoldIsRefused(String name) throws Exception {
    byte[] export;
    try (Book book = bookAt(Book.latestSchemaVersion(), null)) {
      export = export(book, null);
    }
    assertRefused(
        Reason.INVALID,
        with(
            export,
            name,
            new byte[] {1},
            m ->
                ((ArrayNode) m.get("files"))
                    .addObject()
                    .put("name", name)
                    .put("size", 1)
                    .put("rows", 0)
                    .put("sha256", "00")),
        null,
        null);
  }

  @Test
  void aTableThatIsMissingOrUnknownIsRefused() throws Exception {
    byte[] export;
    try (Book book = bookAt(Book.latestSchemaVersion(), null)) {
      export = export(book, null);
    }
    Map<String, byte[]> entries = open(export);
    List<String> names = new ArrayList<>(entries.keySet());
    String last = names.get(names.size() - 1);
    // The last file under another name, in the zip and in the manifest.
    byte[] renamed =
        with(
            export,
            last,
            entries.get(last),
            m -> {
              JsonNode files = m.get("files");
              ((ObjectNode) files.get(files.size() - 1)).put("name", "tables/unknown.json");
            });
    assertRefused(Reason.INVALID, renamed, null, null);
    byte[] oneFewer =
        with(
            export,
            last,
            entries.get(last),
            m -> ((ArrayNode) m.get("files")).remove(m.get("files").size() - 1));
    assertRefused(Reason.INVALID, oneFewer, null, null);
  }

  // ---- a large book ----------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aLoadStopsBeforeItTakesTheRoomLeftForTheLiveBook(boolean encrypted) throws Exception {
    assumeTrue(!encrypted || Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] key = encrypted ? BookUnlock.newDataKey() : null;
    Path file = folder("limit").resolve("book.db");
    Path ids = Rekey.idsPathFor(file);
    Files.createFile(file);
    Files.createFile(ids);
    try (Connection c = ConnectionFactory.forLoading(file, key)) {
      DSLContext d = DSL.using(c, SQLDialect.SQLITE);
      d.execute("create table t (x blob)");
      ExportTables.attachIds(d, ids);
      // The ids are encrypted as the book is.
      assertTrue(Files.size(ids) > 0);
      byte[] start = Arrays.copyOf(Files.readAllBytes(ids), 6);
      assertEquals(!encrypted, Arrays.equals("SQLite".getBytes(UTF_8), start));

      for (String schema : List.of("main", "ids")) {
        Path grown = schema.equals("main") ? file : ids;
        d.execute("create table if not exists " + schema + ".t (x blob)");
        long before = Files.size(grown);
        Backup.limit(d, schema, 1_000_000);
        d.execute("insert into " + schema + ".t values (zeroblob(500000))");
        DataAccessException e =
            assertThrows(
                DataAccessException.class,
                () -> d.execute("insert into " + schema + ".t values (zeroblob(600000))"));
        assertTrue(Backup.diskFailed(e));
        assertTrue(Files.size(grown) <= before + 1_000_000);
      }
      BackupException none = assertThrows(BackupException.class, () -> Backup.limit(d, "main", 0));
      assertEquals(Reason.WRITE_FAILED, none.reason());
    }
  }

  @Test
  void theIdsAreOwnerOnlyAndAreGoneAfterACrash() throws Exception {
    byte[] export;
    try (Book book = bookAt(Book.latestSchemaVersion(), null)) {
      export = export(book, null);
    }
    Path to = folder("crash").resolve("book.db");
    Path copy = Rekey.copyPathFor(to);
    Path ids = Rekey.idsPathFor(copy);
    int[] opened = {0};
    boolean[] privately = {false};
    Backup.stage(
        () -> {
          if (++opened[0] == 2) {
            // Between the readings: the ids are all there.
            privately[0] =
                !Files.getFileStore(ids).supportsFileAttributeView("posix")
                    || PosixFilePermissions.toString(Files.getPosixFilePermissions(ids))
                        .equals("rw-------");
          }
          return new ByteArrayInputStream(export);
        },
        EXPORT_PASSWORD,
        null,
        null,
        to,
        log);
    assertEquals(2, opened[0]);
    assertTrue(privately[0]);

    // As a crash during the load leaves them.
    Files.createFile(ids);
    Rekey.recover(to, log);
    assertFalse(Files.exists(ids));
    assertFalse(Files.exists(copy));
  }

  // ---- an encrypted book -----------------------------------------------------------------------

  @Test
  void anotherBooksKeyIsNeverTakenForThisOnes() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] key = BookUnlock.newDataKey();
    byte[] export;
    try (Book book = bookAt(Book.latestSchemaVersion(), key)) {
      fill(book);
      export = export(book, KeyFile.create(key, PASSWORD, CHEAP));
    }
    assertRefused(Reason.BOOK_SECRET_NEEDED, export, null, null);
    assertRefused(
        Reason.BOOK_SECRET_WRONG, export, null, RecoveryKey.format(BookUnlock.newDataKey()));

    // A key file of another book, with the same password: only the recovery key restores it.
    byte[] otherKeys = KeyFile.create(BookUnlock.newDataKey(), PASSWORD, CHEAP).toJson();
    byte[] mixed = with(export, Backup.KEYS_ENTRY, otherKeys, m -> {});
    assertRefused(Reason.KEY_FILE_INVALID, mixed, PASSWORD, null);
    Path to = folder("to").resolve("book.db");
    Backup.Staged staged = stage(mixed, null, RecoveryKey.format(key), to);
    assertArrayEquals(key, staged.dataKey());
    assertTrue(Book.keyOpens(Rekey.copyPathFor(to), key));

    assertRefused(
        Reason.INVALID,
        with(export, Backup.KEYS_ENTRY, otherKeys, m -> ((ObjectNode) m).remove("keyCheck")),
        PASSWORD,
        null);
  }
}

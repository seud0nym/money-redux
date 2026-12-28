package io.github.seud0nym.moneyredux.importer.mny.raw;

import com.healthmarketscience.jackcess.Column;
import com.healthmarketscience.jackcess.DataType;
import com.healthmarketscience.jackcess.Database;
import com.healthmarketscience.jackcess.Row;
import com.healthmarketscience.jackcess.Table;
import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.Faults;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Result;
import io.github.seud0nym.moneyredux.importer.mny.SqliteFiles;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import io.github.seud0nym.moneyredux.importer.mny.log.Code;
import io.github.seud0nym.moneyredux.importer.mny.log.Field;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Copies every table of a Money database into {@code raw.sqlite}, unchanged, and verifies row
 * counts table by table.
 *
 * <p>The archive is built as {@code raw.sqlite.tmp} next to the target and renamed over {@code
 * raw.sqlite} only when every count matches and SQLite's integrity check passes. A failed run
 * leaves any previous archive untouched.
 *
 * <p>Value mapping (exact, no floating point for decimals):
 *
 * <ul>
 *   <li>BOOLEAN to INTEGER 0/1; BYTE to INTEGER 0..255 (Access bytes are unsigned); INT, LONG,
 *       BIG_INT to INTEGER
 *   <li>MONEY, NUMERIC to TEXT, the exact decimal ({@link BigDecimal#toPlainString()})
 *   <li>FLOAT, DOUBLE to REAL (a float widens to double exactly)
 *   <li>TEXT, MEMO, GUID to TEXT
 *   <li>SHORT_DATE_TIME, EXT_DATE_TIME to TEXT, ISO local date-time
 *   <li>anything else to BLOB if it is bytes; any other Java value type stops the run
 * </ul>
 *
 * The archive also holds {@code _raw_meta} (format version, source format, source size and
 * modification time, extraction time), {@code _raw_table} and {@code _raw_column}, which record the
 * source schema (Access type, length, precision, scale) so later steps can interpret the columns.
 */
public final class RawArchiver {

  public static final String FILE_NAME = "raw.sqlite";
  static final String TMP_NAME = "raw.sqlite.tmp";
  public static final int FORMAT_VERSION = 3;
  private static final int BATCH = 1000;

  private final SqliteFiles files;
  private final Log log;
  private final Faults faults;

  /**
   * @param files whether the archive is written plain or encrypted
   */
  public RawArchiver(SqliteFiles files, Log log, Faults faults) {
    this.files = files;
    this.log = log;
    this.faults = faults;
  }

  /** Outcome of a run: PASS means {@code raw.sqlite} was replaced. */
  public record Summary(Result result, int tables, long rows, int mismatches) {}

  private record SourceTable(int no, String name, Ident ident, Table table, List<Column> columns) {}

  private record Copied(SourceTable src, int declared, long read, long written) {}

  /**
   * Facts about the Money file recorded in {@code _raw_meta}. Never its name or path.
   *
   * @param identity the hash of the file's salt ({@code MoneySource.identity()}), or null
   */
  public record SourceFacts(
      long sizeBytes, java.time.Instant mtime, java.time.Instant extractedAt, String identity) {}

  public Summary archive(Database db, SourceFacts facts, Path outDir) {
    if (!Files.isDirectory(outDir)) {
      throw StepFailure.of(Step.WRITE_RAW, Reason.OUT_DIR_NOT_A_DIRECTORY);
    }
    if (StandardCharsets.UTF_16LE.equals(db.getCharset())) {
      db.setCharset(VerbatimUtf16.CHARSET);
    }
    List<SourceTable> tables = listTables(db);
    Path tmp = outDir.resolve(TMP_NAME);
    Path target = outDir.resolve(FILE_NAME);
    boolean published = false;
    try {
      StepFailure.guard(
          Step.WRITE_RAW,
          () -> {
            Files.deleteIfExists(tmp);
            createPrivateFile(tmp);
            return null;
          });
      Summary summary;
      try (Connection conn = StepFailure.guard(Step.WRITE_RAW, () -> files.open(tmp, false))) {
        List<Copied> copied = write(conn, db, facts, tables);
        summary = verify(conn, copied);
      } catch (Exception e) {
        throw StepFailure.wrap(Step.WRITE_RAW, e);
      }
      if (summary.result() == Result.PASS) {
        StepFailure.guard(
            Step.PUBLISH,
            () -> {
              faults.at(Faults.Point.BEFORE_PUBLISH, 0, -1);
              Files.move(
                  tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
              return null;
            });
        published = true;
        log.event(Code.RAW_PUBLISHED)
            .with(Field.TABLES, summary.tables())
            .with(Field.ROWS, summary.rows())
            .emit();
      } else {
        log.event(Code.RAW_DISCARDED)
            .with(
                Field.REASON,
                summary.mismatches() > 0 ? Reason.COUNT_MISMATCH : Reason.INTEGRITY_CHECK_FAILED)
            .emit();
      }
      return summary;
    } finally {
      if (!published) {
        try {
          Files.deleteIfExists(tmp);
        } catch (Throwable t) {
          log.event(Code.CLEANUP_FAILED)
              .with(Field.STEP, Step.CLEANUP)
              .with(Field.EXCEPTION, t)
              .emit();
        }
      }
    }
  }

  private List<SourceTable> listTables(Database db) {
    return StepFailure.guard(
        Step.LIST_TABLES,
        () -> {
          List<String> names = new ArrayList<>(db.getTableNames());
          names.sort(String::compareTo);
          Set<String> seen = new HashSet<>();
          List<SourceTable> out = new ArrayList<>(names.size());
          int no = 0;
          for (String name : names) {
            no++;
            Ident ident = Ident.of(name, no);
            String folded = name.toLowerCase(Locale.ROOT);
            if (folded.startsWith("sqlite_") || folded.startsWith("_raw_")) {
              throw StepFailure.of(Step.LIST_TABLES, Reason.RESERVED_NAME).table(ident, no);
            }
            if (!seen.add(folded)) {
              throw StepFailure.of(Step.LIST_TABLES, Reason.NAME_COLLISION).table(ident, no);
            }
            Table t = db.getTable(name);
            out.add(new SourceTable(no, name, ident, t, new ArrayList<>(t.getColumns())));
          }
          return out;
        });
  }

  private List<Copied> write(
      Connection conn, Database db, SourceFacts facts, List<SourceTable> tables) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA journal_mode=OFF");
      st.execute("PRAGMA synchronous=OFF");
      // Each _raw_column row is written before its _raw_table row. Off explicitly: some builds of
      // the driver (sqlite-jdbc-crypt) turn foreign keys on by default.
      st.execute("PRAGMA foreign_keys=OFF");
      st.execute("CREATE TABLE _raw_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE _raw_table (table_no INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE,"
              + " columns INTEGER NOT NULL, rows_declared INTEGER NOT NULL, rows_read INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE _raw_column (table_no INTEGER NOT NULL REFERENCES _raw_table(table_no),"
              + " column_no INTEGER NOT NULL, name TEXT NOT NULL, access_type TEXT NOT NULL,"
              + " sqlite_type TEXT NOT NULL, length INTEGER, precision INTEGER, scale INTEGER,"
              + " PRIMARY KEY (table_no, column_no))");
      // Text that SQLite cannot hold as it is: see VerbatimUtf16. row_no is the row's rowid.
      st.execute(
          "CREATE TABLE _raw_text (table_no INTEGER NOT NULL REFERENCES _raw_table(table_no),"
              + " row_no INTEGER NOT NULL, column_no INTEGER NOT NULL, utf16le BLOB NOT NULL,"
              + " PRIMARY KEY (table_no, row_no, column_no))");
    }
    conn.setAutoCommit(false);
    try (PreparedStatement meta = conn.prepareStatement("INSERT INTO _raw_meta VALUES (?, ?)")) {
      meta.setString(1, "format_version");
      meta.setString(2, Integer.toString(FORMAT_VERSION));
      meta.executeUpdate();
      meta.setString(1, "source_format");
      meta.setString(2, db.getFileFormat().name());
      meta.executeUpdate();
      meta.setString(1, "source_size_bytes");
      meta.setString(2, Long.toString(facts.sizeBytes()));
      meta.executeUpdate();
      meta.setString(1, "source_mtime");
      meta.setString(
          2, facts.mtime().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
      meta.executeUpdate();
      if (facts.identity() != null) {
        meta.setString(1, "source_identity");
        meta.setString(2, facts.identity());
        meta.executeUpdate();
      }
      meta.setString(1, "extracted_at");
      meta.setString(
          2, facts.extractedAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
      meta.executeUpdate();
    }
    List<Copied> copied = new ArrayList<>(tables.size());
    for (SourceTable t : tables) {
      try {
        copied.add(copyTable(conn, t));
      } catch (StepFailure sf) {
        throw sf.tableIfAbsent(t.ident(), t.no());
      } catch (Throwable e) {
        throw StepFailure.wrap(Step.WRITE_RAW, e).tableIfAbsent(t.ident(), t.no());
      }
    }
    conn.commit();
    return copied;
  }

  private Copied copyTable(Connection conn, SourceTable t) throws Exception {
    List<Column> cols = t.columns();
    Set<String> seen = new HashSet<>();
    StringBuilder create = new StringBuilder("CREATE TABLE ").append(quote(t.name())).append(" (");
    StringBuilder insert =
        new StringBuilder("INSERT INTO ").append(quote(t.name())).append(" VALUES (");
    try (PreparedStatement colMeta =
        conn.prepareStatement("INSERT INTO _raw_column VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (int i = 0; i < cols.size(); i++) {
        Column c = cols.get(i);
        if (!seen.add(c.getName().toLowerCase(Locale.ROOT))) {
          throw StepFailure.of(Step.WRITE_RAW, Reason.NAME_COLLISION)
              .column(Ident.of(c.getName(), i + 1), i + 1, c.getType());
        }
        String sqliteType = sqliteType(c.getType());
        create.append(i == 0 ? "" : ", ").append(quote(c.getName())).append(' ').append(sqliteType);
        insert.append(i == 0 ? "?" : ", ?");
        colMeta.setInt(1, t.no());
        colMeta.setInt(2, i + 1);
        colMeta.setString(3, c.getName());
        colMeta.setString(4, c.getType().name());
        colMeta.setString(5, sqliteType);
        colMeta.setInt(6, c.getLength());
        if (c.getType() == DataType.NUMERIC) {
          colMeta.setInt(7, c.getPrecision());
          colMeta.setInt(8, c.getScale());
        } else {
          colMeta.setNull(7, Types.INTEGER);
          colMeta.setNull(8, Types.INTEGER);
        }
        colMeta.executeUpdate();
      }
    }
    create.append(')');
    insert.append(')');
    try (Statement st = conn.createStatement()) {
      st.execute(create.toString());
    }

    int declared = t.table().getRowCount();
    long read = 0;
    long written = 0;
    long rowid = 0;
    try (PreparedStatement ins = conn.prepareStatement(insert.toString());
        PreparedStatement exact =
            conn.prepareStatement("INSERT INTO _raw_text VALUES (?, ?, ?, ?)")) {
      Iterator<Row> it = t.table().iterator();
      int pending = 0;
      while (true) {
        Row row;
        try {
          if (!it.hasNext()) {
            break;
          }
          row = it.next();
          faults.at(Faults.Point.READ_ROW, t.no(), read);
        } catch (Throwable e) {
          throw StepFailure.wrap(Step.READ_TABLE, e).table(t.ident(), t.no()).row(read);
        }
        long rowNo = read++;
        if (faults.dropRow(t.no(), rowNo)) {
          continue;
        }
        rowid++;
        for (int i = 0; i < cols.size(); i++) {
          Column c = cols.get(i);
          try {
            Object value = row.get(c.getName());
            bind(ins, i + 1, c.getType(), value);
            if (value instanceof String s && !VerbatimUtf16.storable(s).equals(s)) {
              exact.setInt(1, t.no());
              exact.setLong(2, rowid);
              exact.setInt(3, i + 1);
              exact.setBytes(4, VerbatimUtf16.bytes(s));
              exact.executeUpdate();
            }
          } catch (StepFailure sf) {
            throw sf.table(t.ident(), t.no())
                .column(Ident.of(c.getName(), i + 1), i + 1, c.getType())
                .row(rowNo);
          }
        }
        try {
          faults.at(Faults.Point.WRITE_ROW, t.no(), rowNo);
          ins.addBatch();
          if (++pending == BATCH) {
            written += sum(ins.executeBatch());
            pending = 0;
          }
        } catch (Throwable e) {
          throw StepFailure.wrap(Step.WRITE_RAW, e).table(t.ident(), t.no()).row(rowNo);
        }
      }
      if (pending > 0) {
        written += sum(ins.executeBatch());
      }
    }
    try (PreparedStatement tm =
        conn.prepareStatement("INSERT INTO _raw_table VALUES (?, ?, ?, ?, ?)")) {
      tm.setInt(1, t.no());
      tm.setString(2, t.name());
      tm.setInt(3, cols.size());
      tm.setInt(4, declared);
      tm.setLong(5, read);
      tm.executeUpdate();
    }
    return new Copied(t, declared, read, written);
  }

  private Summary verify(Connection conn, List<Copied> copied) {
    return StepFailure.guard(
        Step.VERIFY,
        () -> {
          faults.at(Faults.Point.BEFORE_VERIFY, 0, -1);
          int mismatches = 0;
          long rows = 0;
          for (Copied c : copied) {
            SourceTable t = c.src();
            long inRaw;
            int colsInRaw = 0;
            try (Statement st = conn.createStatement()) {
              try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + quote(t.name()))) {
                rs.next();
                inRaw = rs.getLong(1);
              }
              try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + quote(t.name()) + ")")) {
                while (rs.next()) {
                  colsInRaw++;
                }
              }
            }
            boolean match =
                c.declared() == c.read()
                    && c.read() == c.written()
                    && c.written() == inRaw
                    && colsInRaw == t.columns().size();
            if (!match) {
              mismatches++;
            }
            rows += inRaw;
            log.event(Code.RAW_TABLE_COPIED)
                .with(Field.TABLE, t.ident())
                .with(Field.TABLE_NO, t.no())
                .with(Field.COLUMNS, t.columns().size())
                .with(Field.COLUMNS_WRITTEN, colsInRaw)
                .with(Field.ROWS_DECLARED, c.declared())
                .with(Field.ROWS_READ, c.read())
                .with(Field.ROWS_WRITTEN, inRaw)
                .with(Field.MATCH, match)
                .emit();
          }
          boolean integrityOk;
          try (Statement st = conn.createStatement();
              ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
            integrityOk = rs.next() && "ok".equals(rs.getString(1)) && !rs.next();
          }
          Result result = mismatches == 0 && integrityOk ? Result.PASS : Result.FAIL;
          log.event(Code.RAW_VERIFIED)
              .with(Field.TABLES, copied.size())
              .with(Field.ROWS, rows)
              .with(Field.MISMATCHES, mismatches)
              .with(Field.INTEGRITY_OK, integrityOk)
              .with(Field.RESULT, result)
              .emit();
          return new Summary(result, copied.size(), rows, mismatches);
        });
  }

  static String sqliteType(DataType type) {
    return switch (type) {
      case BOOLEAN, BYTE, INT, LONG, BIG_INT -> "INTEGER";
      case FLOAT, DOUBLE -> "REAL";
      case MONEY, NUMERIC, TEXT, MEMO, GUID, SHORT_DATE_TIME, EXT_DATE_TIME -> "TEXT";
      default -> "BLOB";
    };
  }

  private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

  static void bind(PreparedStatement ps, int i, DataType type, Object v) throws SQLException {
    if (v == null) {
      ps.setNull(i, Types.NULL);
    } else if (v instanceof Boolean b) {
      ps.setInt(i, b ? 1 : 0);
    } else if (v instanceof Byte b) {
      ps.setInt(i, type == DataType.BYTE ? Byte.toUnsignedInt(b) : b);
    } else if (v instanceof Short || v instanceof Integer || v instanceof Long) {
      ps.setLong(i, ((Number) v).longValue());
    } else if (v instanceof BigDecimal d) {
      ps.setString(i, d.toPlainString());
    } else if (v instanceof BigInteger n) {
      ps.setString(i, n.toString());
    } else if (v instanceof Float f) {
      ps.setDouble(i, f.doubleValue());
    } else if (v instanceof Double d) {
      ps.setDouble(i, d);
    } else if (v instanceof String s) {
      ps.setString(i, VerbatimUtf16.storable(s));
    } else if (v instanceof byte[] bytes) {
      ps.setBytes(i, bytes);
    } else if (v instanceof LocalDateTime t) {
      ps.setString(i, ISO.format(t));
    } else {
      throw StepFailure.of(Step.WRITE_RAW, Reason.UNSUPPORTED_VALUE_TYPE);
    }
  }

  private static long sum(int[] counts) {
    long n = 0;
    for (int c : counts) {
      n += c == Statement.SUCCESS_NO_INFO ? 1 : c;
    }
    return n;
  }

  static String quote(String identifier) {
    return '"' + identifier.replace("\"", "\"\"") + '"';
  }

  private static void createPrivateFile(Path p) throws java.io.IOException {
    OwnerOnly.createFile(p);
  }
}

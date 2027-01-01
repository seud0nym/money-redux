package io.github.seud0nym.moneyredux.importer.mny.stage;

import com.healthmarketscience.jackcess.DataType;
import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.SqliteFiles;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import io.github.seud0nym.moneyredux.importer.mny.log.Code;
import io.github.seud0nym.moneyredux.importer.mny.log.Field;
import io.github.seud0nym.moneyredux.importer.mny.raw.RawArchiver;
import io.github.seud0nym.moneyredux.importer.mny.raw.VerbatimUtf16;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Read-only access to raw.sqlite, with checks that the columns the transform relies on exist. */
public final class RawReader implements AutoCloseable {

  /** Access types accepted for each kind of column the transform reads. */
  public enum Want {
    INT(EnumSet.of(DataType.BYTE, DataType.INT, DataType.LONG, DataType.BIG_INT)),
    TEXT(EnumSet.of(DataType.TEXT, DataType.MEMO)),
    DATE(EnumSet.of(DataType.SHORT_DATE_TIME, DataType.EXT_DATE_TIME)),
    DECIMAL(EnumSet.of(DataType.MONEY, DataType.NUMERIC)),
    BOOL(EnumSet.of(DataType.BOOLEAN)),
    REAL(EnumSet.of(DataType.FLOAT, DataType.DOUBLE));

    final Set<DataType> accepted;

    Want(Set<DataType> accepted) {
      this.accepted = accepted;
    }
  }

  public record Need(String column, Want want) {}

  record ColumnInfo(int no, DataType type) {}

  private static final Pattern GUID =
      Pattern.compile("\\{[0-9A-F]{8}(-[0-9A-F]{4}){3}-[0-9A-F]{12}}");
  private static final String NO_GUID = "{00000000-0000-0000-0000-000000000000}";

  private final Connection conn;
  private final Log log;
  private final Map<String, Integer> tableNos = new LinkedHashMap<>();

  private RawReader(Connection conn, Log log) {
    this.conn = conn;
    this.log = log;
  }

  public static RawReader open(Path raw, SqliteFiles files, Log log) {
    if (!Files.isRegularFile(raw)) {
      throw StepFailure.of(Step.READ_RAW, Reason.RAW_NOT_A_FILE);
    }
    RawReader r = StepFailure.guard(Step.READ_RAW, () -> new RawReader(files.open(raw, true), log));
    try {
      r.init();
      return r;
    } catch (RuntimeException e) {
      r.close();
      throw e;
    }
  }

  private void init() {
    StepFailure.guard(
        Step.READ_RAW,
        () -> {
          String v = meta("format_version");
          int version = v == null ? -1 : Integer.parseInt(v);
          if (version != RawArchiver.FORMAT_VERSION) {
            StepFailure f = StepFailure.of(Step.READ_RAW, Reason.RAW_FORMAT_UNSUPPORTED);
            throw f;
          }
          log.event(Code.STAGE_START).with(Field.FORMAT_VERSION, version).emit();
          try (Statement st = conn.createStatement();
              ResultSet rs =
                  st.executeQuery("SELECT table_no, name FROM _raw_table ORDER BY table_no")) {
            while (rs.next()) {
              tableNos.put(rs.getString(2), rs.getInt(1));
            }
          }
          return null;
        });
  }

  public Connection connection() {
    return conn;
  }

  /** A value from _raw_meta, or null. */
  public String meta(String key) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT value FROM _raw_meta WHERE key = ?")) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  /**
   * The SHA-256, in lowercase hex, of Money's own id for the file ({@code DHD.mguidFile}), which
   * stays when Money replaces the salt in the file's header. Null when the file has none, or not
   * exactly one that looks like an id.
   */
  String fileId() {
    if (!hasColumn("DHD", "mguidFile")) {
      return null;
    }
    return StepFailure.guard(
        Step.READ_RAW,
        () -> {
          try (Statement st = conn.createStatement();
              ResultSet rs = st.executeQuery("SELECT DISTINCT UPPER(\"mguidFile\") FROM \"DHD\"")) {
            String id = rs.next() ? rs.getString(1) : null;
            if (id == null || rs.next() || !GUID.matcher(id).matches() || id.equals(NO_GUID)) {
              return null;
            }
            return HexFormat.of()
                .formatHex(
                    MessageDigest.getInstance("SHA-256")
                        .digest(id.getBytes(StandardCharsets.US_ASCII)));
          }
        });
  }

  /**
   * A text column by the table's id column, every 16-bit unit as Money stores it ({@code
   * _raw_text}). Rows without an id or without a text are left out.
   */
  Map<Long, String> exactText(String table, String idColumn, String column) {
    return StepFailure.guard(
        Step.READ_RAW,
        () -> {
          Map<Long, String> out = new LinkedHashMap<>();
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "SELECT t.\"%s\", t.\"%s\", x.utf16le FROM \"%s\" t LEFT JOIN _raw_text x"
                          .formatted(idColumn, column, table)
                      + " ON x.table_no = ? AND x.column_no = ? AND x.row_no = t.rowid")) {
            ps.setInt(1, tableNo(table));
            ps.setInt(2, columns(table).get(column).no());
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                Long id = getLong(rs, 1);
                byte[] exact = rs.getBytes(3);
                String text =
                    exact == null
                        ? rs.getString(2)
                        : VerbatimUtf16.CHARSET.decode(ByteBuffer.wrap(exact)).toString();
                if (id != null && text != null) {
                  out.put(id, text);
                }
              }
            }
          }
          return out;
        });
  }

  int tableNo(String name) {
    return tableNos.getOrDefault(name, 0);
  }

  Ident table(String name) {
    return Ident.of(name, tableNos.getOrDefault(name, 0));
  }

  private Map<String, ColumnInfo> columns(String table) throws SQLException {
    Map<String, ColumnInfo> cols = new LinkedHashMap<>();
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT c.column_no, c.name, c.access_type"
                + " FROM _raw_column c JOIN _raw_table t USING (table_no) WHERE t.name = ? ORDER BY c.column_no")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          cols.put(
              rs.getString(2), new ColumnInfo(rs.getInt(1), DataType.valueOf(rs.getString(3))));
        }
      }
    }
    return cols;
  }

  /**
   * Checks every needed column exists with an accepted type. On any miss, logs each miss and the
   * table's real columns (names and types only), then stops with MISSING_COLUMN.
   */
  public void require(Map<String, List<Need>> needs) {
    StepFailure.guard(
        Step.READ_RAW,
        () -> {
          int missing = 0;
          for (Map.Entry<String, List<Need>> e : needs.entrySet()) {
            String table = e.getKey();
            Map<String, ColumnInfo> cols = columns(table);
            int missingHere = 0;
            for (Need n : e.getValue()) {
              ColumnInfo c = cols.get(n.column());
              if (c == null || !n.want().accepted.contains(c.type())) {
                missingHere++;
                Log.Event ev =
                    log.event(Code.STAGE_COLUMN_MISSING)
                        .with(Field.TABLE, table(table))
                        .with(Field.TABLE_NO, tableNo(table))
                        .with(Field.COLUMN, Ident.of(n.column(), 0));
                if (c != null) {
                  ev.with(Field.ACCESS_TYPE, c.type());
                }
                ev.emit();
              }
            }
            if (missingHere > 0) {
              for (Map.Entry<String, ColumnInfo> c : cols.entrySet()) {
                log.event(Code.STAGE_COLUMN_AVAILABLE)
                    .with(Field.TABLE, table(table))
                    .with(Field.TABLE_NO, tableNo(table))
                    .with(Field.COLUMN, Ident.of(c.getKey(), c.getValue().no()))
                    .with(Field.COLUMN_NO, c.getValue().no())
                    .with(Field.ACCESS_TYPE, c.getValue().type())
                    .emit();
              }
            }
            missing += missingHere;
          }
          if (missing > 0) {
            throw StepFailure.of(Step.READ_RAW, Reason.MISSING_COLUMN);
          }
          return null;
        });
  }

  /** Whether a table has a column (for columns that only some Money versions have). */
  public boolean hasColumn(String table, String column) {
    return StepFailure.guard(Step.READ_RAW, () -> columns(table).containsKey(column));
  }

  /** Logs row and null counts for each needed column: structure only. */
  public void profile(Map<String, List<Need>> needs) {
    StepFailure.guard(
        Step.READ_RAW,
        () -> {
          for (Map.Entry<String, List<Need>> e : needs.entrySet()) {
            String table = e.getKey();
            Map<String, ColumnInfo> cols = columns(table);
            StringBuilder sql = new StringBuilder("SELECT COUNT(*)");
            for (Need n : e.getValue()) {
              sql.append(", SUM(").append(quote(n.column())).append(" IS NULL)");
            }
            sql.append(" FROM ").append(quote(table));
            try (Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery(sql.toString())) {
              rs.next();
              long rows = rs.getLong(1);
              int i = 2;
              for (Need n : e.getValue()) {
                log.event(Code.STAGE_COLUMN_PROFILE)
                    .with(Field.TABLE, table(table))
                    .with(Field.TABLE_NO, tableNo(table))
                    .with(Field.COLUMN, Ident.of(n.column(), cols.get(n.column()).no()))
                    .with(Field.ROWS, rows)
                    .with(Field.NULLS, rs.getLong(i++))
                    .emit();
              }
            }
          }
          return null;
        });
  }

  /**
   * Logs every column of the named tables: name, Access type, row count, null count, distinct count
   * and, for integer columns, how many hold -1 (Money's "none"). Structure and counts only; never
   * values. A name that is not a table in the archive stops with UNKNOWN_TABLE without echoing it.
   */
  public void describe(List<String> tables) {
    StepFailure.guard(
        Step.READ_RAW,
        () -> {
          for (String table : tables) {
            if (!tableNos.containsKey(table)) {
              throw StepFailure.of(Step.READ_RAW, Reason.UNKNOWN_TABLE);
            }
          }
          for (String table : tables) {
            Map<String, ColumnInfo> cols = columns(table);
            for (Map.Entry<String, ColumnInfo> c : cols.entrySet()) {
              String q = quote(c.getKey());
              boolean integer = Want.INT.accepted.contains(c.getValue().type());
              String sql =
                  "SELECT COUNT(*), SUM("
                      + q
                      + " IS NULL), COUNT(DISTINCT "
                      + q
                      + ")"
                      + (integer ? ", SUM(" + q + " = -1)" : "")
                      + " FROM "
                      + quote(table);
              try (Statement st = conn.createStatement();
                  ResultSet rs = st.executeQuery(sql)) {
                rs.next();
                Log.Event e =
                    log.event(Code.COLUMN_INFO)
                        .with(Field.TABLE, table(table))
                        .with(Field.TABLE_NO, tableNo(table))
                        .with(Field.COLUMN, Ident.of(c.getKey(), c.getValue().no()))
                        .with(Field.COLUMN_NO, c.getValue().no())
                        .with(Field.ACCESS_TYPE, c.getValue().type())
                        .with(Field.ROWS, rs.getLong(1))
                        .with(Field.NULLS, rs.getLong(2))
                        .with(Field.DISTINCT, rs.getLong(3));
                if (integer) {
                  e.with(Field.MINUS_ONE, rs.getLong(4));
                }
                e.emit();
              }
            }
          }
          return null;
        });
  }

  public static String quote(String identifier) {
    return '"' + identifier.replace("\"", "\"\"") + '"';
  }

  /** Nullable double from a result set column. */
  public static Double getDouble(ResultSet rs, int col) throws SQLException {
    double v = rs.getDouble(col);
    return rs.wasNull() ? null : v;
  }

  /** Nullable long from a result set column. */
  public static Long getLong(ResultSet rs, int col) throws SQLException {
    long v = rs.getLong(col);
    return rs.wasNull() ? null : v;
  }

  @Override
  public void close() {
    try {
      conn.close();
    } catch (SQLException ignored) {
      // Read-only connection; nothing to lose.
    }
  }
}

package io.github.seud0nym.moneyredux.server.book;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.StreamWriteFeature;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jooq.BatchBindStep;
import org.jooq.Cursor;
import org.jooq.DSLContext;
import org.jooq.DataType;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;

/**
 * The tables of a portable export, as JSON (docs/schema-design.md D13).
 *
 * <p>A table is one JSON array with an object for each row. The integer {@code id} is only this
 * file's own, so it is left out: a row is known by its {@code uid}, and a column that refers to a
 * row holds that row's {@code uid}. The rows are in the order of their ids, which decides the order
 * of transactions of one day in the register; a restore numbers them again in that order. Every
 * other value is as it is stored: an integer as a number, text as a string, a BLOB in base64, and
 * an absent one as {@code null}.
 *
 * <p>The tables and columns are read from the database, not from the generated classes: a restore
 * first makes the tables of the schema the export was made with, which may be an older one.
 */
final class ExportTables {

  /** Not in an export: what was deleted, and Flyway's history, which a restore makes afresh. */
  static final Set<String> LEFT_OUT = Set.of("deleted_row", "flyway_schema_history");

  /** Nor are these columns, by table. A restored row has none. */
  static final Map<String, Set<String>> LEFT_OUT_COLUMNS =
      Map.of("import_run", Set.of("counts_json"));

  private static final String ID = "id";
  private static final String UID = "uid";

  /** How many rows go to the database at a time. */
  private static final int BATCH_ROWS = 500;

  private static final JsonFactory JSON =
      JsonFactory.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
          .disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
          .build();

  private ExportTables() {}

  private enum Type {
    INTEGER(SQLDataType.BIGINT),
    TEXT(SQLDataType.CLOB),
    BLOB(SQLDataType.BLOB);

    private final DataType<?> dataType;

    Type(DataType<?> dataType) {
      this.dataType = dataType;
    }
  }

  /**
   * @param refersTo the table whose row's {@code id} the column holds, or null
   */
  record Column(String name, Type type, String refersTo) {
    private Field<?> field() {
      return DSL.field(DSL.name(name), type.dataType);
    }
  }

  /**
   * @param columns those that are exported, in the table's order
   * @param key its primary key
   */
  record Table(String name, List<Column> columns, List<String> key) {
    /** Whether its rows have an {@code id}, which is left out, and a {@code uid}. */
    private boolean hasUid() {
      return columns.stream().anyMatch(c -> c.name().equals(UID));
    }
  }

  /** What a first reading of a table's file finds: its rows, and the place of each {@code uid}. */
  record Scan(long rows, Map<UUID, Long> ids) {}

  /** A foreign key's column, and what it refers to. */
  private record Reference(String from, String table, String to) {}

  // ---- the tables -------------------------------------------------------------------------------

  /** The tables an export of this database holds, in the order they were made. */
  static List<Table> of(DSLContext dsl) {
    List<String> names =
        dsl
            .fetch(
                "select name from sqlite_master where type = 'table' and name not glob 'sqlite_*'"
                    + " order by rowid")
            .getValues(0, String.class)
            .stream()
            .filter(name -> !LEFT_OUT.contains(name))
            .toList();
    Map<String, List<Reference>> references = new HashMap<>();
    for (String name : names) {
      references.put(
          name,
          dsl.fetch("select \"from\", \"table\", \"to\" from pragma_foreign_key_list(?)", name)
              .map(
                  r ->
                      new Reference(
                          r.get(0, String.class), r.get(1, String.class), r.get(2, String.class))));
    }
    List<Table> tables = new ArrayList<>();
    for (String name : names) {
      List<Column> columns = new ArrayList<>();
      List<String> key = new ArrayList<>();
      Set<String> leftOut = LEFT_OUT_COLUMNS.getOrDefault(name, Set.of());
      for (Record r :
          dsl.fetch("select name, type, pk from pragma_table_info(?) order by cid", name)) {
        String column = r.get(0, String.class);
        if (r.get(2, int.class) > 0) {
          key.add(column);
        }
        if (!column.equals(ID) && !leftOut.contains(column)) {
          columns.add(
              new Column(
                  column,
                  Type.valueOf(r.get(1, String.class)),
                  refersTo(references, name, column)));
        }
      }
      tables.add(new Table(name, columns, key));
    }
    return tables;
  }

  /**
   * The table whose {@code id} the column holds, followed through keys that are themselves
   * references (a loan rate's account is its loan's, which is an account's); null for a plain value
   * and for a currency's code.
   */
  private static String refersTo(
      Map<String, List<Reference>> references, String table, String column) {
    for (Reference r : references.getOrDefault(table, List.of())) {
      // A value and its parent have one classification: that key leads from the column to itself.
      boolean itself = r.table().equals(table) && r.to().equals(column);
      if (r.from().equals(column) && !itself) {
        String target = r.to().equals(ID) ? r.table() : refersTo(references, r.table(), r.to());
        if (target != null) {
          return target;
        }
      }
    }
    return null;
  }

  // ---- write ------------------------------------------------------------------------------------

  /**
   * Writes the table's rows, the same bytes each time for the same database, and leaves {@code out}
   * open.
   *
   * @return how many rows there are
   */
  static long write(DSLContext dsl, Table table, OutputStream out) throws IOException {
    List<Field<?>> fields = new ArrayList<>();
    for (Column c : table.columns()) {
      fields.add(c.refersTo() == null ? stored(c) : uidOf(c));
    }
    long rows = 0;
    try (JsonGenerator json = JSON.createGenerator(out);
        Cursor<Record> cursor =
            dsl.select(fields)
                .from(DSL.table(DSL.name(table.name())).as("t"))
                .orderBy(order(table))
                .fetchLazy()) {
      json.writeStartArray();
      while (cursor.hasNext()) {
        Record row = cursor.fetchNext();
        json.writeRaw('\n');
        json.writeStartObject();
        for (int i = 0; i < fields.size(); i++) {
          json.writeFieldName(table.columns().get(i).name());
          switch (row.get(i)) {
            case null -> json.writeNull();
            case Long n -> json.writeNumber(n);
            case byte[] bytes -> json.writeBinary(bytes);
            case Object text -> json.writeString((String) text);
          }
        }
        json.writeEndObject();
        rows++;
      }
      json.writeRaw('\n');
      json.writeEndArray();
    }
    return rows;
  }

  private static Field<?> stored(Column c) {
    return DSL.field(DSL.name("t", c.name()), c.type().dataType);
  }

  /** The {@code uid} of the row the column refers to. */
  private static Field<String> uidOf(Column c) {
    return DSL.field(
        DSL.select(DSL.field(DSL.name("r", UID), SQLDataType.CLOB))
            .from(DSL.table(DSL.name(c.refersTo())).as("r"))
            .where(
                DSL.field(DSL.name("r", ID), SQLDataType.BIGINT)
                    .eq(DSL.field(DSL.name("t", c.name()), SQLDataType.BIGINT))));
  }

  /**
   * By key, which is the order the rows were made in where they have an {@code id}. Categories go
   * parents first: a trigger refuses one whose parent is not there.
   */
  private static List<Field<?>> order(Table table) {
    List<Field<?>> order = new ArrayList<>();
    if (table.name().equals("category")) {
      order.add(DSL.field(DSL.name("t", "depth")));
    }
    table.key().forEach(k -> order.add(DSL.field(DSL.name("t", k))));
    return order;
  }

  // ---- read -------------------------------------------------------------------------------------

  /** What a reading of a table's file does with each value, and at each row's end. */
  private interface Rows {
    void value(String column, JsonParser at) throws IOException;

    void end() throws IOException;
  }

  /**
   * Reads a table's file to its end, and leaves {@code in} open.
   *
   * @throws IOException if it is not an array of objects that hold plain values
   */
  private static void read(InputStream in, Rows rows) throws IOException {
    try (JsonParser json = JSON.createParser(in)) {
      require(json.nextToken() == JsonToken.START_ARRAY);
      while (json.nextToken() == JsonToken.START_OBJECT) {
        for (String column = json.nextFieldName(); column != null; column = json.nextFieldName()) {
          require(json.nextToken().isScalarValue());
          rows.value(column, json);
        }
        require(json.currentToken() == JsonToken.END_OBJECT);
        rows.end();
      }
      require(json.currentToken() == JsonToken.END_ARRAY && json.nextToken() == null);
    }
  }

  /**
   * Reads a table's file without storing it. The rows get the ids 1, 2, 3… in the file's order, so
   * once every file has been read, any row's id is known from its {@code uid}, also that of a row
   * in a later file.
   *
   * @throws IOException if it is not such a file, or a {@code uid} is there twice
   */
  static Scan scan(InputStream in) throws IOException {
    Map<UUID, Long> ids = new HashMap<>();
    long[] rows = {0};
    read(
        in,
        new Rows() {
          @Override
          public void value(String column, JsonParser at) throws IOException {
            if (column.equals(UID)) {
              require(ids.put(uid(at), rows[0] + 1) == null);
            }
          }

          @Override
          public void end() {
            rows[0]++;
          }
        });
    return new Scan(rows[0], ids);
  }

  /**
   * Reads a table's file into its empty table. The caller has put off the foreign keys' check to
   * the commit, since a row may refer to one that comes later.
   *
   * @param ids what {@link #scan} found in every file, by table
   * @throws IOException if a row does not have exactly the table's columns, holds a value of
   *     another type, or refers to a row that is in no file
   */
  static void load(DSLContext tx, Table table, InputStream in, Map<String, Map<UUID, Long>> ids)
      throws IOException {
    List<Column> columns = table.columns();
    Map<String, Integer> places = new HashMap<>();
    List<Field<?>> fields = new ArrayList<>();
    for (Column c : columns) {
      places.put(c.name(), places.size());
      fields.add(c.field());
    }
    if (table.hasUid()) {
      fields.add(DSL.field(DSL.name(ID), SQLDataType.BIGINT));
    }
    class Loader implements Rows {
      private Object[] row = new Object[fields.size()];
      private int filled;
      private long id;
      private BatchBindStep batch;

      @Override
      public void value(String column, JsonParser at) throws IOException {
        Integer place = places.get(column);
        require(place != null);
        // A column cannot be there twice (STRICT_DUPLICATE_DETECTION), so counting is enough.
        row[place] = read(columns.get(place), at, ids);
        filled++;
      }

      @Override
      public void end() throws IOException {
        require(filled == columns.size());
        id++;
        if (table.hasUid()) {
          row[columns.size()] = id;
        }
        if (batch == null) {
          batch =
              tx.batch(
                  tx.insertInto(DSL.table(DSL.name(table.name())))
                      .columns(fields)
                      .values(new Object[fields.size()]));
        }
        batch = batch.bind(row);
        row = new Object[fields.size()];
        filled = 0;
        if (batch.size() == BATCH_ROWS) {
          flush();
        }
      }

      private void flush() {
        if (batch != null) {
          batch.execute();
          batch = null;
        }
      }
    }
    Loader loader = new Loader();
    read(in, loader);
    loader.flush();
  }

  private static Object read(Column column, JsonParser at, Map<String, Map<UUID, Long>> ids)
      throws IOException {
    if (at.currentToken() == JsonToken.VALUE_NULL) {
      return null;
    }
    if (column.refersTo() != null) {
      Long id = ids.getOrDefault(column.refersTo(), Map.of()).get(uid(at));
      require(id != null);
      return id;
    }
    if (column.type() == Type.INTEGER) {
      require(at.currentToken() == JsonToken.VALUE_NUMBER_INT);
      return at.getLongValue();
    }
    require(at.currentToken() == JsonToken.VALUE_STRING);
    return column.type() == Type.BLOB ? at.getBinaryValue() : at.getText();
  }

  /** Held as a number, which takes a third of the memory that its text does. */
  private static UUID uid(JsonParser at) throws IOException {
    require(at.currentToken() == JsonToken.VALUE_STRING);
    try {
      return UUID.fromString(at.getText());
    } catch (IllegalArgumentException e) {
      throw new IOException(e);
    }
  }

  private static void require(boolean valid) throws IOException {
    if (!valid) {
      throw new IOException();
    }
  }
}

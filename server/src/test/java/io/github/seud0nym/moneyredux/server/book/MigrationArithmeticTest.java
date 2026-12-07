package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Guards the money rules in the migrations and the live schema: no SQL multiplies scaled values,
 * and every scaled column is a plain INTEGER with the agreed name.
 */
class MigrationArithmeticTest extends SchemaV1Support {

  private static final Pattern ROW_TIME =
      Pattern.compile("unixepoch\\('subsec'\\)\\s*\\*\\s*1000", Pattern.CASE_INSENSITIVE);

  private static Path migrationDir() {
    Path here = Path.of("src/main/resources/db/migration");
    return Files.isDirectory(here) ? here : Path.of("server/src/main/resources/db/migration");
  }

  private static String stripComments(String sql) {
    return sql.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("--[^\\n]*", "");
  }

  @Test
  void theOnlyMultiplicationInAnyMigrationIsTheRowTimeMillisecondConversion() throws IOException {
    List<Path> files;
    try (Stream<Path> s = Files.list(migrationDir())) {
      files = s.filter(p -> p.getFileName().toString().endsWith(".sql")).sorted().toList();
    }
    assertTrue(files.size() >= 2, "expected at least V1 and V2");
    List<String> offenders = new ArrayList<>();
    for (Path f : files) {
      String sql = stripComments(Files.readString(f));
      sql = ROW_TIME.matcher(sql).replaceAll(" ");
      // Not operators: count(*), select *, t.*
      sql = sql.replaceAll("(?i)count\\s*\\(\\s*\\*\\s*\\)", " ");
      sql = sql.replaceAll("(?i)\\bselect\\s+(distinct\\s+)?\\*", " ");
      sql = sql.replaceAll("[A-Za-z_][A-Za-z0-9_]*\\.\\*", " ");
      sql = sql.replaceAll(",\\s*\\*", " ");
      Matcher m = Pattern.compile("\\*").matcher(sql);
      if (m.find()) {
        offenders.add(f.getFileName().toString());
      }
    }
    assertEquals(List.of(), offenders, "migrations with a multiplication");
  }

  @Test
  void everyScaledColumnIsDeclaredInteger() throws Exception {
    List<String> bad = new ArrayList<>();
    for (List<Object> c : columns()) {
      String name = (String) c.get(1);
      if (name.endsWith("_cents")
          || name.endsWith("_e6")
          || name.endsWith("_e8")
          || name.endsWith("_e10")
          || name.endsWith("_e12")) {
        if (!"INTEGER".equals(c.get(2))) {
          bad.add(c.get(0) + "." + name + " is " + c.get(2));
        }
      }
    }
    assertEquals(List.of(), bad);
  }

  @Test
  void quantitiesAreE8AndPricesAreE10WithNoStagingScales() throws Exception {
    List<String> bad = new ArrayList<>();
    boolean sawQuantity = false;
    boolean sawPrice = false;
    for (List<Object> c : columns()) {
      String name = (String) c.get(1);
      String where = c.get(0) + "." + name;
      if (name.endsWith("_micros") || name.equals("quantity_e6") || name.equals("price_micros")) {
        bad.add(where);
      }
      if (name.startsWith("quantity") && !name.endsWith("_e8")) {
        bad.add(where);
      }
      if (name.startsWith("price") && !name.endsWith("_e10")) {
        bad.add(where);
      }
      sawQuantity |= name.equals("quantity_e8");
      sawPrice |= name.equals("price_e10");
    }
    assertEquals(List.of(), bad);
    assertTrue(sawQuantity, "no quantity_e8 column found");
    assertTrue(sawPrice, "no price_e10 column found");
    assertFalse(columns().isEmpty());
  }

  /** {table, column, declared type} for every column of every app table. */
  private List<List<Object>> columns() throws Exception {
    return rows(
        "select m.name, p.name, p.type from sqlite_schema m, pragma_table_info(m.name) p"
            + " where m.type = 'table' and m.name not like 'sqlite\\_%' escape '\\'"
            + " and m.name != 'flyway_schema_history'");
  }
}

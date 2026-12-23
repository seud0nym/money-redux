package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_KIND_DEFAULT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;

/**
 * The starter data a new book gets (docs/schema-design.md, section 7): currencies, account groups,
 * budget groups and categories, read from CSV files under {@code seed/} on the classpath.
 * Migrations hold no data, so the app loads these when it creates a book. Localised files live
 * under {@code seed/<locale>/}; a locale falls back to its language and then to {@code en}.
 *
 * <p>Each method checks the whole file first, then inserts in one transaction. The files are part
 * of the build, so a malformed one is a defect: it fails with {@link IllegalStateException} naming
 * the file and line, and inserts nothing.
 */
public final class Seed {

  static final String ROOT = "seed/";
  static final String DEFAULT_LOCALE = "en";

  /** Account kinds, for checking the account-group file (the CHECK on {@code account.kind}). */
  static final Set<String> ACCOUNT_KINDS =
      Set.of("bank", "credit_card", "cash", "asset", "liability", "loan", "investment");

  /** Budget group kinds, for checking the budget-group file (the CHECK on {@code kind}). */
  static final Set<String> BUDGET_KINDS =
      Set.of("income", "expense", "debt", "transfer_in", "transfer_out");

  private Seed() {}

  /** A row of the currency file. */
  private record Currency(String code, long minorUnits, long historic) {}

  private static List<Currency> currencyRows() {
    String file = ROOT + "currency.csv";
    List<Currency> rows = new ArrayList<>();
    for (Row r : read(file, "code,minor_units,is_historic")) {
      rows.add(
          new Currency(
              r.field(0), number(file, r.line(), r.field(1)), flag(file, r.line(), r.field(2))));
    }
    return rows;
  }

  /**
   * The codes of the current (not historic) currencies whose amounts have {@code minorUnits}
   * decimal places, by code: what a new book may take as its base currency. Read from the seed
   * file, since a new book's {@code currency} table is still empty.
   */
  public static List<String> currentCurrencyCodes(long minorUnits) {
    return currencyRows().stream()
        .filter(c -> c.historic() == 0 && c.minorUnits() == minorUnits)
        .map(Currency::code)
        .sorted()
        .toList();
  }

  /** The codes of the current (not historic) currencies, by code. */
  public static List<String> currentCurrencyCodes() {
    return currencyRows().stream()
        .filter(c -> c.historic() == 0)
        .map(Currency::code)
        .sorted()
        .toList();
  }

  /** Every currency, none enabled: the book's base currency is enabled when the book is made. */
  public static int currencies(DSLContext dsl) {
    List<Currency> rows = currencyRows();
    return dsl.transactionResult(
        cfg -> {
          int n = 0;
          for (Currency c : rows) {
            n +=
                cfg.dsl()
                    .insertInto(CURRENCY)
                    .set(CURRENCY.CODE, c.code())
                    .set(CURRENCY.MINOR_UNITS, c.minorUnits())
                    .set(CURRENCY.IS_HISTORIC, c.historic())
                    .set(CURRENCY.IS_ENABLED, 0L)
                    .execute();
          }
          return n;
        });
  }

  /**
   * The account groups for a locale. The file's {@code kinds} column names the account kinds each
   * group is the default for; each becomes an {@code account_kind_default} row, which is where an
   * import and new accounts find a kind's default group from then on. A kind the file does not name
   * gets no row (an account with no group is shown under a heading for its kind).
   *
   * @return each account kind the file names, mapped to the id of its default group
   */
  public static Map<String, Long> accountGroups(DSLContext dsl, String locale) {
    String file = localised(locale, "account_group.csv");
    record Group(String name, long sortOrder, List<String> kinds) {}
    List<Group> rows = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (Row r : read(file, "name,sort_order,kinds")) {
      List<String> kinds = List.of(r.field(2).split(" "));
      for (String kind : kinds) {
        if (!ACCOUNT_KINDS.contains(kind) || !seen.add(kind)) {
          throw malformed(file, r.line(), "unknown or repeated account kind");
        }
      }
      rows.add(new Group(r.field(0), number(file, r.line(), r.field(1)), kinds));
    }
    return dsl.transactionResult(
        cfg -> {
          Map<String, Long> byKind = new HashMap<>();
          for (Group g : rows) {
            long id =
                cfg.dsl()
                    .insertInto(ACCOUNT_GROUP)
                    .set(ACCOUNT_GROUP.UID, Uid.next())
                    .set(ACCOUNT_GROUP.NAME, g.name())
                    .set(ACCOUNT_GROUP.SORT_ORDER, g.sortOrder())
                    .returningResult(ACCOUNT_GROUP.ID)
                    .fetchOne()
                    .value1();
            for (String kind : g.kinds()) {
              cfg.dsl()
                  .insertInto(ACCOUNT_KIND_DEFAULT)
                  .set(ACCOUNT_KIND_DEFAULT.KIND, kind)
                  .set(ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID, id)
                  .execute();
              byKind.put(kind, id);
            }
          }
          return Map.copyOf(byKind);
        });
  }

  /** The starter budget groups for a locale (kind, name, sort order). */
  public static int budgetGroups(DSLContext dsl, String locale) {
    String file = localised(locale, "budget_group.csv");
    record Group(String kind, String name, long sortOrder) {}
    List<Group> rows = new ArrayList<>();
    for (Row r : read(file, "kind,name,sort_order")) {
      if (!BUDGET_KINDS.contains(r.field(0))) {
        throw malformed(file, r.line(), "unknown budget group kind");
      }
      rows.add(new Group(r.field(0), r.field(1), number(file, r.line(), r.field(2))));
    }
    return dsl.transactionResult(
        cfg -> {
          int n = 0;
          for (Group g : rows) {
            n +=
                cfg.dsl()
                    .insertInto(BUDGET_GROUP)
                    .set(BUDGET_GROUP.UID, Uid.next())
                    .set(BUDGET_GROUP.KIND, g.kind())
                    .set(BUDGET_GROUP.NAME, g.name())
                    .set(BUDGET_GROUP.SORT_ORDER, g.sortOrder())
                    .execute();
          }
          return n;
        });
  }

  /**
   * The starter categories for a locale. Each row's {@code path} is its kind followed by stable
   * keys ({@code expense/food/groceries}); a parent must come before its children.
   *
   * <p>A book can hold categories the user made before it was set up. One with the kind, place and
   * name of a starter category is kept as it is and stands in for it; it takes only the starter
   * category's {@code role}, which the app needs some category to have.
   *
   * @return how many categories the file names
   */
  public static int categories(DSLContext dsl, String locale) {
    String file = localised(locale, "category.csv");
    record Category(
        String path,
        String parentPath,
        long depth,
        String name,
        String kind,
        String expenseType,
        long taxRelated,
        String role) {}
    List<Category> rows = new ArrayList<>();
    Set<String> paths = new HashSet<>();
    for (Row r : read(file, "path,name,kind,expense_type,is_tax_related,role")) {
      String path = r.field(0);
      String[] parts = path.split("/", -1);
      if (parts.length < 2 || parts.length > 4 || !parts[0].equals(r.field(2))) {
        throw malformed(file, r.line(), "path must be <kind>/<key>, up to three keys");
      }
      String parentPath = parts.length == 2 ? null : path.substring(0, path.lastIndexOf('/'));
      if (parentPath != null && !paths.contains(parentPath)) {
        throw malformed(file, r.line(), "parent must come first");
      }
      if (!paths.add(path)) {
        throw malformed(file, r.line(), "duplicate path");
      }
      rows.add(
          new Category(
              path,
              parentPath,
              parts.length - 2,
              r.field(1),
              r.field(2),
              blankToNull(r.field(3)),
              flag(file, r.line(), r.field(4)),
              blankToNull(r.field(5))));
    }
    return dsl.transactionResult(
        cfg -> {
          Map<String, Long> ids = new HashMap<>();
          for (Category c : rows) {
            Long parentId = c.parentPath() == null ? null : ids.get(c.parentPath());
            Long own =
                cfg.dsl()
                    .select(CATEGORY.ID)
                    .from(CATEGORY)
                    .where(
                        CATEGORY.PARENT_ID.isNotDistinctFrom(parentId),
                        CATEGORY.KIND.eq(c.kind()),
                        CATEGORY.NAME.eq(c.name()))
                    .fetchOne(CATEGORY.ID);
            if (own != null) {
              if (c.role() != null) {
                cfg.dsl()
                    .update(CATEGORY)
                    .set(CATEGORY.ROLE, c.role())
                    .where(CATEGORY.ID.eq(own))
                    .execute();
              }
              ids.put(c.path(), own);
              continue;
            }
            long id =
                cfg.dsl()
                    .insertInto(CATEGORY)
                    .set(CATEGORY.UID, Uid.next())
                    .set(CATEGORY.PARENT_ID, parentId)
                    .set(CATEGORY.DEPTH, c.depth())
                    .set(CATEGORY.KIND, c.kind())
                    .set(CATEGORY.NAME, c.name())
                    .set(CATEGORY.EXPENSE_TYPE, c.expenseType())
                    .set(CATEGORY.IS_TAX_RELATED, c.taxRelated())
                    .set(CATEGORY.ROLE, c.role())
                    .returningResult(CATEGORY.ID)
                    .fetchOne()
                    .value1();
            ids.put(c.path(), id);
          }
          return ids.size();
        });
  }

  /** The resource for a localised file: the locale, then its language, then {@code en}. */
  static String localised(String locale, String name) {
    String tag = locale == null ? "" : locale.trim();
    List<String> candidates = new ArrayList<>();
    if (!tag.isEmpty()) {
      candidates.add(tag);
      int dash = tag.indexOf('-');
      if (dash > 0) {
        candidates.add(tag.substring(0, dash));
      }
    }
    candidates.add(DEFAULT_LOCALE);
    for (String c : candidates) {
      // Locale tags are letters, digits and dashes; anything else would be a path, not a tag.
      if (c.matches("[A-Za-z0-9-]+")) {
        String resource = ROOT + c.toLowerCase(Locale.ROOT) + "/" + name;
        if (Seed.class.getClassLoader().getResource(resource) != null) {
          return resource;
        }
      }
    }
    throw new IllegalStateException("seed file missing: " + ROOT + DEFAULT_LOCALE + "/" + name);
  }

  /** A data row of a seed file, with its physical line number for error messages. */
  record Row(int line, String[] fields) {
    String field(int i) {
      return fields[i];
    }
  }

  /** The data rows of a CSV file with a fixed header. Fields hold no commas or quotes. */
  static List<Row> read(String resource, String header) {
    String text;
    try (InputStream in = Seed.class.getClassLoader().getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("seed file missing: " + resource);
      }
      text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("seed file unreadable: " + resource);
    }
    String[] lines = text.split("\r?\n");
    if (lines.length == 0 || !lines[0].equals(header)) {
      throw malformed(resource, 1, "header must be " + header);
    }
    int columns = header.split(",").length;
    List<Row> rows = new ArrayList<>();
    for (int i = 1; i < lines.length; i++) {
      if (lines[i].isBlank()) {
        continue;
      }
      String[] fields = lines[i].split(",", -1);
      if (fields.length != columns || lines[i].indexOf('"') >= 0 || fields[0].isBlank()) {
        throw malformed(resource, i + 1, "expected " + columns + " plain fields");
      }
      rows.add(new Row(i + 1, fields));
    }
    return rows;
  }

  private static long number(String resource, int line, String s) {
    if (!s.matches("-?[0-9]{1,18}")) {
      throw malformed(resource, line, "expected a whole number");
    }
    return Long.parseLong(s);
  }

  private static long flag(String resource, int line, String s) {
    return switch (s) {
      case "0" -> 0L;
      case "1" -> 1L;
      default -> throw malformed(resource, line, "flag must be 0 or 1");
    };
  }

  private static String blankToNull(String s) {
    return s.isEmpty() ? null : s;
  }

  private static IllegalStateException malformed(String resource, int line, String why) {
    return new IllegalStateException("seed file " + resource + " line " + line + ": " + why);
  }
}

package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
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
 * The starter data a new book gets (docs/schema-design.md, section 7): currencies, account groups
 * and categories, read from CSV files under {@code seed/} on the classpath. Migrations hold no
 * data, so the app loads these when it creates a book. Localised files live under {@code
 * seed/<locale>/}; a locale falls back to its language and then to {@code en}.
 *
 * <p>Each method inserts in one transaction and returns the number of rows inserted. The files are
 * part of the build, so a malformed one is a defect: it fails with {@link IllegalStateException}
 * naming the file and line, and inserts nothing.
 */
public final class Seed {

  static final String ROOT = "seed/";
  static final String DEFAULT_LOCALE = "en";

  /** Account kinds, for checking the account-group file (the CHECK on {@code account.kind}). */
  static final Set<String> ACCOUNT_KINDS =
      Set.of("bank", "credit_card", "cash", "asset", "liability", "loan", "investment");

  private Seed() {}

  /** Every currency, none enabled: the book's base currency is enabled when the book is made. */
  public static int currencies(DSLContext dsl) {
    List<String[]> rows = read(ROOT + "currency.csv", "code,minor_units,is_historic");
    return dsl.transactionResult(
        cfg -> {
          int n = 0;
          for (String[] r : rows) {
            n +=
                cfg.dsl()
                    .insertInto(CURRENCY)
                    .set(CURRENCY.CODE, r[0])
                    .set(CURRENCY.MINOR_UNITS, Long.parseLong(r[1]))
                    .set(CURRENCY.IS_HISTORIC, flag(r[2]))
                    .set(CURRENCY.IS_ENABLED, 0L)
                    .execute();
          }
          return n;
        });
  }

  /**
   * The account groups for a locale. The file's {@code kinds} column names the account kinds each
   * group is the default for. The book does not store that mapping (an account with no group is
   * shown under a heading for its kind), so it is returned for the caller that is making the book
   * to file its new accounts with.
   *
   * @return each account kind the file names, mapped to the id of its default group
   */
  public static Map<String, Long> accountGroups(DSLContext dsl, String locale) {
    String file = localised(locale, "account_group.csv");
    List<String[]> rows = read(file, "name,sort_order,kinds");
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < rows.size(); i++) {
      for (String kind : rows.get(i)[2].split(" ")) {
        if (!ACCOUNT_KINDS.contains(kind) || !seen.add(kind)) {
          throw malformed(file, i + 2, "unknown or repeated account kind");
        }
      }
    }
    return dsl.transactionResult(
        cfg -> {
          Map<String, Long> byKind = new HashMap<>();
          for (String[] r : rows) {
            long id =
                cfg.dsl()
                    .insertInto(ACCOUNT_GROUP)
                    .set(ACCOUNT_GROUP.UID, Uid.next())
                    .set(ACCOUNT_GROUP.NAME, r[0])
                    .set(ACCOUNT_GROUP.SORT_ORDER, Long.parseLong(r[1]))
                    .returningResult(ACCOUNT_GROUP.ID)
                    .fetchOne()
                    .value1();
            for (String kind : r[2].split(" ")) {
              byKind.put(kind, id);
            }
          }
          return Map.copyOf(byKind);
        });
  }

  /**
   * The starter categories for a locale. Each row's {@code path} is its kind followed by stable
   * keys ({@code expense/food/groceries}); a parent must come before its children.
   */
  public static int categories(DSLContext dsl, String locale) {
    String file = localised(locale, "category.csv");
    List<String[]> rows = read(file, "path,name,kind,expense_type,is_tax_related,role");
    for (int i = 0; i < rows.size(); i++) {
      String[] parts = rows.get(i)[0].split("/", -1);
      if (parts.length < 2 || parts.length > 4 || !parts[0].equals(rows.get(i)[2])) {
        throw malformed(file, i + 2, "path must be <kind>/<key>, up to three keys");
      }
    }
    return dsl.transactionResult(
        cfg -> {
          Map<String, Long> ids = new HashMap<>();
          int line = 1;
          for (String[] r : rows) {
            line++;
            String path = r[0];
            int cut = path.lastIndexOf('/');
            boolean top = path.indexOf('/') == cut;
            Long parentId = top ? null : ids.get(path.substring(0, cut));
            if (!top && parentId == null) {
              throw malformed(file, line, "parent must come first");
            }
            long id =
                cfg.dsl()
                    .insertInto(CATEGORY)
                    .set(CATEGORY.UID, Uid.next())
                    .set(CATEGORY.PARENT_ID, parentId)
                    .set(CATEGORY.DEPTH, (long) (path.split("/").length - 2))
                    .set(CATEGORY.KIND, r[2])
                    .set(CATEGORY.NAME, r[1])
                    .set(CATEGORY.EXPENSE_TYPE, blankToNull(r[3]))
                    .set(CATEGORY.IS_TAX_RELATED, flag(r[4]))
                    .set(CATEGORY.ROLE, blankToNull(r[5]))
                    .returningResult(CATEGORY.ID)
                    .fetchOne()
                    .value1();
            if (ids.put(path, id) != null) {
              throw malformed(file, line, "duplicate path");
            }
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

  /** The data rows of a CSV file with a fixed header. Fields hold no commas or quotes. */
  static List<String[]> read(String resource, String header) {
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
    List<String[]> rows = new ArrayList<>();
    for (int i = 1; i < lines.length; i++) {
      if (lines[i].isBlank()) {
        continue;
      }
      String[] fields = lines[i].split(",", -1);
      if (fields.length != columns || lines[i].indexOf('"') >= 0 || fields[0].isBlank()) {
        throw malformed(resource, i + 1, "expected " + columns + " plain fields");
      }
      rows.add(fields);
    }
    return rows;
  }

  private static long flag(String s) {
    return switch (s) {
      case "0" -> 0L;
      case "1" -> 1L;
      default -> throw new IllegalStateException("seed flag must be 0 or 1");
    };
  }

  private static String blankToNull(String s) {
    return s.isEmpty() ? null : s;
  }

  private static IllegalStateException malformed(String resource, int line, String why) {
    return new IllegalStateException("seed file " + resource + " line " + line + ": " + why);
  }
}

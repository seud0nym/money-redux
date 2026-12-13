package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Every view's joins and filters are served by an index (issue #280). Reads the query plan of each
 * view on a fresh book, so the check is on the schema's structure only: no data.
 *
 * <p>A plan must never build an automatic index (a join with no index of its own), and may scan
 * whole only the tables listed for its query: the driving table of a view that reads every row by
 * design (the check views, the per-account balance over all accounts). Every other table is reached
 * by a key. The balance view also reads {@code txn} from a covering index, so a balance never
 * touches the table's rows: on an encrypted book each page read is a decryption (D18.11).
 */
class ViewIndexCoverageTest extends SchemaV1Support {

  /** A query on a view, and the aliases its plan may scan whole. */
  private record Probe(String sql, Set<String> scans) {}

  private static final Map<String, Probe> PROBES = new LinkedHashMap<>();

  private static void probe(String name, String sql, String... scans) {
    PROBES.put(name, new Probe(sql, Set.of(scans)));
  }

  static {
    // Every view, read whole.
    probe("v_account_balance", "select * from v_account_balance", "a");
    probe("v_register", "select * from v_register", "t");
    probe("v_split_effective", "select * from v_split_effective", "s");
    probe("v_split_classification", "select * from v_split_classification", "sc", "tc");
    probe("v_chk_split_totals", "select * from v_chk_split_totals", "t");
    probe("v_chk_transfers", "select * from v_chk_transfers", "s");
    probe("v_chk_statement_links", "select * from v_chk_statement_links", "t", "st");
    probe("v_chk_categories", "select * from v_chk_categories", "c");
    probe("v_chk_investment_txns", "select * from v_chk_investment_txns", "t", "i");
    probe("v_chk_investment_cash", "select * from v_chk_investment_cash", "s");
    probe("v_chk_investment_transfers", "select * from v_chk_investment_transfers", "i");
    probe("v_chk_lots", "select * from v_chk_lots", "l");
    probe("v_chk_schedule_totals", "select * from v_chk_schedule_totals", "sc");
    probe("v_chk_schedule_transfers", "select * from v_chk_schedule_transfers", "s");

    // The views as the app and the screens read them: one account, or one split.
    probe("balance of one account", "select * from v_account_balance where account_id = 1");
    probe(
        "sidebar balances (AccountsHandler.list)",
        "select a.uid, b.balance_cents, b.cleared_balance_cents from account a"
            + " join v_account_balance b on b.account_id = a.id"
            + " left join account_group g on g.id = a.account_group_id"
            + " order by a.sort_order, a.name, a.id",
        "a",
        "b");
    probe("register of one account", "select * from v_register where account_id = 1");
    probe("splits of one account", "select * from v_split_effective where account_id = 1");
    probe(
        "classifications of one split", "select * from v_split_classification where split_id = 1");
  }

  /** A whole-table scan: {@code SCAN t} or {@code SCAN t USING [COVERING] INDEX i}. */
  private static final Pattern SCAN = Pattern.compile("^SCAN (\\w+)(?: USING .*)?$");

  private List<String> plan(String sql) throws SQLException {
    List<String> out = new ArrayList<>();
    for (List<Object> row : rows("explain query plan " + sql)) {
      out.add(String.valueOf(row.get(3)));
    }
    return out;
  }

  @Test
  void everyViewHasAProbe() throws Exception {
    Set<String> views = new TreeSet<>();
    for (List<Object> row : rows("select name from sqlite_schema where type = 'view'")) {
      views.add((String) row.get(0));
    }
    Set<String> probed = new TreeSet<>(PROBES.keySet());
    probed.retainAll(views);
    assertEquals(views, probed, "add a probe for each new view");
  }

  @Test
  void everyJoinAndFilterOfAViewUsesAnIndex() throws Exception {
    Set<String> views = new TreeSet<>();
    for (List<Object> row : rows("select name from sqlite_schema where type = 'view'")) {
      views.add((String) row.get(0));
    }
    List<String> problems = new ArrayList<>();
    for (Map.Entry<String, Probe> e : PROBES.entrySet()) {
      for (String step : plan(e.getValue().sql())) {
        if (step.contains("AUTOMATIC")) {
          problems.add(e.getKey() + ": " + step);
          continue;
        }
        Matcher m = SCAN.matcher(step);
        // A scan of a view's own result (a co-routine) is not a table scan.
        if (m.matches()
            && !views.contains(m.group(1))
            && !e.getValue().scans().contains(m.group(1))) {
          problems.add(e.getKey() + ": " + step);
        }
      }
    }
    assertEquals(List.of(), problems);
  }

  @Test
  void balancesReadTransactionsFromACoveringIndex() throws Exception {
    for (String name :
        List.of(
            "v_account_balance",
            "balance of one account",
            "sidebar balances (AccountsHandler.list)")) {
      List<String> plan = plan(PROBES.get(name).sql());
      assertTrue(
          plan.stream()
              .anyMatch(
                  s -> s.matches("SEARCH t USING COVERING INDEX \\w+ \\(account_id=\\?\\).*")),
          name + ": " + plan);
    }
  }

  @Test
  void theRegisterBalanceReadsTransactionsFromACoveringIndex() throws Exception {
    // RegisterHandler's balance before a page, and its row counts for a page's position.
    for (String sql :
        List.of(
            "select coalesce(sum(amount_cents), 0) from txn"
                + " where account_id = 1 and is_void = 0 and posted_on < '2020-01-01'",
            "select count(*) from txn where account_id = 1 and (posted_on, id) <= ('2020-01-01', 5)")) {
      List<String> plan = plan(sql);
      assertTrue(
          plan.stream().anyMatch(s -> s.startsWith("SEARCH txn USING COVERING INDEX txn_register")),
          plan.toString());
    }
  }
}

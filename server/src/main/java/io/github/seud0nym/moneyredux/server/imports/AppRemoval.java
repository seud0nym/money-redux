package io.github.seud0nym.moneyredux.server.imports;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a re-import would remove of what was made in the app, for the user to confirm first
 * (docs/schema-design.md, D15).
 *
 * @param total how many rows, over every table: what the user confirms, so rows added since they
 *     were shown it are not removed unseen
 * @param rows how many of each table, by table name; only tables with some
 * @param unfinishedStatements how many finished statements of accounts made in the app would be
 *     unfinished again, as they no longer balance without what goes. They are not removed, so not
 *     in the total
 * @param appAccounts the names of the accounts made only in the app, which stay: one may be an
 *     account Money has under another name. User content: never logged
 */
public record AppRemoval(
    long total, Map<String, Long> rows, long unfinishedStatements, List<String> appAccounts) {
  public AppRemoval {
    rows = Collections.unmodifiableMap(new LinkedHashMap<>(rows));
    appAccounts = List.copyOf(appAccounts);
  }

  @Override
  public String toString() {
    // Account names are the user's: never in a log or an error, even by accident.
    return "AppRemoval[]";
  }
}

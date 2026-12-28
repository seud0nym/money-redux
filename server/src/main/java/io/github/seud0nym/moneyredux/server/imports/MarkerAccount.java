package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.importer.mny.stage.AccountNumbers;

/**
 * The account the user adds in Money before exporting a copy, so account numbers can be recovered
 * (docs/schema-design.md, D11a). The importer finds it by its name and reads the others' numbers
 * with its own ({@link AccountNumbers}).
 *
 * @param accountName the account's name in Money
 * @param accountNumber the account number to give it
 */
public record MarkerAccount(String accountName, String accountNumber) {

  public static MarkerAccount standard() {
    return new MarkerAccount(AccountNumbers.MARKER_NAME, AccountNumbers.MARKER_NUMBER);
  }
}

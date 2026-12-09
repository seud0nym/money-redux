package io.github.seud0nym.moneyredux.server.imports;

/**
 * The account the user adds in Money before exporting a copy, so account numbers can be recovered
 * (docs/schema-design.md, D11a). The number is a fixed digit string; issue #13 records the longest
 * number Money accepts and sets {@link #NUMBER} to it.
 *
 * @param accountName the account's name in Money
 * @param accountNumber the account number to give it
 */
public record MarkerAccount(String accountName, String accountNumber) {

  public static final String NAME = "_MoneyRedux";

  /** Placeholder length until #13 finds the longest number Money accepts. */
  public static final String NUMBER = "01234567890123456789012345678901234567890123456789";

  public static MarkerAccount standard() {
    return new MarkerAccount(NAME, NUMBER);
  }
}

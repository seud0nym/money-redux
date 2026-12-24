package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * Body of {@code GET /api/payees/{uid}/last}: what entry fills in when the payee is picked for a
 * new transaction in an account. At most one of {@code transaction} and {@code category} is set.
 *
 * @param source where the fill comes from: {@code this_account} or {@code other_account} (the
 *     payee's latest transaction there), {@code default_category} (the payee's own), or {@code
 *     none}
 * @param transaction the transaction to copy the lines and amount of. Null when there is none, or
 *     when it is in an account in another currency, so that its amounts do not apply
 * @param category the category to fill in, without an amount, when there is no transaction to copy
 */
public record PayeeLast(
    String source,
    @OpenApiNullable TxnDetail transaction,
    @OpenApiNullable PayeeCategory category) {

  static final String THIS_ACCOUNT = "this_account";
  static final String OTHER_ACCOUNT = "other_account";
  static final String DEFAULT_CATEGORY = "default_category";
  static final String NONE = "none";
}

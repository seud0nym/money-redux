package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiRequired;
import java.util.Set;

/**
 * Body of a transaction's move to another account.
 *
 * @param accountUid the account it goes to
 */
public record TxnMoveInput(@OpenApiRequired String accountUid) {

  static final Set<String> FIELDS = Set.of("accountUid");
}

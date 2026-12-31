package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * Body of {@code GET /api/accounts/{uid}/transfer-targets}: the accounts this one has transferred
 * money to, the one of the latest transaction first. Void transactions and money received do not
 * count. Closed accounts are included.
 */
public record TransferTargets(List<String> accountUids) {}

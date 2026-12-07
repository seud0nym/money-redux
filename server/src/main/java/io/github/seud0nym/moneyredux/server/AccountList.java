package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * Body of {@code GET /api/accounts}: the groups and every account, open and closed, in display
 * order (sort order, then name).
 */
public record AccountList(List<AccountGroupItem> groups, List<AccountSummary> accounts) {}

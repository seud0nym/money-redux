package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** Body of {@code GET /api/payees}: the matching payees, best match first. */
public record PayeeList(List<PayeeItem> payees) {}

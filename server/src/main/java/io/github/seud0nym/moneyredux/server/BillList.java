package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** {@code GET /api/bills}: occurrences ordered by due date. */
public record BillList(List<Bill> bills) {}

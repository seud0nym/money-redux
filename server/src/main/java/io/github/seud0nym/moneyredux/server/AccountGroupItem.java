package io.github.seud0nym.moneyredux.server;

/** A group in {@code GET /api/accounts}, in display order. */
public record AccountGroupItem(String uid, String name, long sortOrder) {}

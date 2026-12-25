package io.github.seud0nym.moneyredux.server;

/**
 * One of an investment account's linked cash accounts and its balance, in minor units of {@code
 * currency}, void transactions excluded.
 */
public record LinkedCash(
    String accountUid, String name, String currency, long balanceCents, boolean closed) {}

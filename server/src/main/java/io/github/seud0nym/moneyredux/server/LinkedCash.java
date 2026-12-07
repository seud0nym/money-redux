package io.github.seud0nym.moneyredux.server;

/**
 * An investment account's linked cash account and its balance, in minor units of {@code currency},
 * void transactions excluded.
 */
public record LinkedCash(String accountUid, String currency, long balanceCents) {}

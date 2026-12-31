package io.github.seud0nym.moneyredux.server;

/**
 * A line of a register row that has several: the account it moves money to or from, and its amount,
 * signed as the row's own.
 */
public record RegisterSplitTransfer(String accountName, long amountCents) {}

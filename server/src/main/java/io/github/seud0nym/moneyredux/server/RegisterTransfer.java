package io.github.seud0nym.moneyredux.server;

/**
 * The other side of a register row: the transaction and account a transfer or an investment cash
 * leg points to.
 */
public record RegisterTransfer(String accountUid, String accountName, String txnUid) {}

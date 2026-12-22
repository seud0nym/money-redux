package io.github.seud0nym.moneyredux.server;

/**
 * Another name a payee goes by. {@code matchType} is {@code exact}, {@code starts_with}, {@code
 * contains}, {@code ends_with} or {@code regex}; the lowest {@code priority} wins.
 */
public record PayeeAliasItem(String matchType, String pattern, long priority) {}

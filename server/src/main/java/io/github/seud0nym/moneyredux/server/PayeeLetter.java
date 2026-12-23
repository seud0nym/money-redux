package io.github.seud0nym.moneyredux.server;

/**
 * One group of initials: {@code #} (before A), {@code A} to {@code Z}, or {@code ~} (after Z). Its
 * payees are the {@code count} from {@code offset} of {@code GET /api/payees} with no search.
 */
public record PayeeLetter(String letter, int offset, int count) {}

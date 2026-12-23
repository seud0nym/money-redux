package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** Body of {@code GET /api/payees/letters}: every group of initials, in the list's order. */
public record PayeeLetters(List<PayeeLetter> letters) {}

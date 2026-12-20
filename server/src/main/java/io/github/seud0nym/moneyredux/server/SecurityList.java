package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** Body of {@code GET /api/securities}: every security, hidden and closed included, by name. */
public record SecurityList(List<SecurityDetail> securities) {}

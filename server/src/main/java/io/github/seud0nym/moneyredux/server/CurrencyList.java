package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** Body of {@code GET /api/currencies}. */
public record CurrencyList(List<CurrencyItem> currencies) {}

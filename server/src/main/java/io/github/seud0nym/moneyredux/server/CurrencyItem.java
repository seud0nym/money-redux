package io.github.seud0nym.moneyredux.server;

/**
 * A currency of the book. {@code minorUnits} is the number of decimal places every {@code _cents}
 * amount in this currency has: the scale of the API's integer amounts, which the web uses to show
 * and read amounts (docs/architecture.md, "Money scale").
 */
public record CurrencyItem(String code, int minorUnits, boolean historic, boolean enabled) {}

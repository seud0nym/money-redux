package io.github.seud0nym.moneyredux.server;

/**
 * A security's price for one day.
 *
 * @param priceE10 price x 10^10, in the security's currency
 * @param source {@code manual}, {@code import}, {@code transaction} or {@code download}
 */
public record SecurityPriceItem(String securityUid, String asOf, long priceE10, String source) {}

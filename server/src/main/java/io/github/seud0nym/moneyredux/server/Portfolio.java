package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * {@code GET /api/portfolio}: the open investment accounts that are not value-only, combined. An
 * entry with a {@code leftOut} reason is listed, but is not in the total and has no share.
 *
 * @param currency the book's base currency, the currency of the total
 * @param accounts how many accounts are combined here: the open ones that are not value-only
 * @param totalCents the sum of the market values of the securities and cash not left out; null if
 *     it does not fit in 64 bits
 * @param securities every security held, once each: largest market value first, those left out last
 * @param cash the associated cash, one entry for each currency: the base currency first, always
 *     there, then every other currency whose balance is not zero
 * @param valueOnly the open value-only accounts, which are in neither the total nor the shares
 */
public record Portfolio(
    String currency,
    int accounts,
    @OpenApiNullable Long totalCents,
    List<PortfolioSecurity> securities,
    List<PortfolioCash> cash,
    PortfolioValueOnly valueOnly) {}

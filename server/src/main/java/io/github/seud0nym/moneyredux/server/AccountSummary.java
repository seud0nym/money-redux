package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One account in {@code GET /api/accounts}. Balances are minor units of {@code currency}, signed
 * from the account's point of view, void transactions excluded. Never carries the account number.
 *
 * @param groupUid the account's group, or null: the web UI shows it under a heading for its kind
 * @param closed the account has a closing date
 * @param closedOn that date as {@code YYYY-MM-DD}, or null when open
 * @param valueOnly the account is kept by valuation adjustments (decision D5)
 * @param valueCents an investment account's whole value, securities and cash, as {@code GET
 *     /api/investments} gives it ({@link InvestmentAccount#valueCents()}); null when unknown, and
 *     for every other kind of account
 * @param linkedCashOf the investment accounts, in list order, that this account is the linked cash
 *     of, whichever of the two names the other; empty for most accounts
 */
public record AccountSummary(
    String uid,
    String name,
    String kind,
    @OpenApiNullable String groupUid,
    String currency,
    long balanceCents,
    long clearedBalanceCents,
    boolean closed,
    @OpenApiNullable String closedOn,
    boolean favourite,
    boolean valueOnly,
    @OpenApiNullable Long valueCents,
    List<String> linkedCashOf) {}

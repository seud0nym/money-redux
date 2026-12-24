package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One account in {@code GET /api/accounts}. Balances are minor units of {@code currency}, signed
 * from the account's point of view, void transactions excluded. Never carries the account number.
 * "Today" is the server's date.
 *
 * @param groupUid the account's group, or null: the web UI shows it under a heading for its kind
 * @param closed the account has a closing date
 * @param closedOn that date as {@code YYYY-MM-DD}, or null when open
 * @param valueOnly the account is kept by valuation adjustments (decision D5)
 * @param balanceCents the balance as at today: transactions dated after today are left out
 * @param availableCents the balance with every recorded transaction, future ones included; for a
 *     credit card this is the same figure, not the credit left
 * @param clearedBalanceCents cleared and reconciled transactions, whatever their date
 * @param valueCents an investment account's whole value as at today, securities and cash, as {@code
 *     GET /api/investments} gives it ({@link InvestmentAccount#valueCents()}); null when unknown,
 *     and for every other kind of account
 * @param availableValueCents {@code valueCents} plus the cash transactions, its own and its linked
 *     accounts', dated after today; securities are valued the same. Null when {@code valueCents} is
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
    long availableCents,
    long clearedBalanceCents,
    boolean closed,
    @OpenApiNullable String closedOn,
    boolean favourite,
    boolean valueOnly,
    @OpenApiNullable Long valueCents,
    @OpenApiNullable Long availableValueCents,
    List<String> linkedCashOf) {}

package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * The body of {@code GET /api/accounts/{uid}/statements}.
 *
 * @param currency the account's currency
 * @param fromMoney whether the account was imported from Money, so that a re-import removes its
 *     statements
 * @param reconciledBalanceCents the account's reconciled balance: the opening balance to offer for
 *     the next statement
 * @param unfinishedUid the unfinished statement to open, or null. There can be several, as changing
 *     a reconciled transaction makes its statement unfinished again; this is the one with the
 *     earliest date
 * @param statements every statement of the account, unfinished ones included, the latest statement
 *     date first
 */
public record StatementList(
    String accountUid,
    String currency,
    boolean fromMoney,
    long reconciledBalanceCents,
    @OpenApiNullable String unfinishedUid,
    List<StatementSummary> statements) {}

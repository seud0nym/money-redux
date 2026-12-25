package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One statement with its details and its transactions.
 *
 * @param currency the account's currency
 * @param openingDifferenceCents the opening balance less the account's reconciled balance now,
 *     without what later finished statements reconciled: not 0 when something already reconciled is
 *     missing or has changed. Null once finished
 * @param fee the transaction it entered for the fees, if any
 * @param interest the transaction it entered for the interest, if any
 * @param adjustment the transaction it entered for the difference, if any
 * @param transactions in register order, void ones left out. While it is unfinished: every
 *     transaction of the account that is not reconciled, but for those ticked for another
 *     statement. Once finished: those ticked for it
 */
public record StatementDetail(
    StatementSummary statement,
    String currency,
    @OpenApiNullable Long openingDifferenceCents,
    @OpenApiNullable StatementEntry fee,
    @OpenApiNullable StatementEntry interest,
    @OpenApiNullable StatementEntry adjustment,
    List<StatementRow> transactions) {}

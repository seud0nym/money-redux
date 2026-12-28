package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * A page of {@code GET /api/accounts/{uid}/investment-transactions}. Its rows are in register
 * order, whichever direction it was read in.
 *
 * @param currency the account's currency, of every {@code Cents} field
 * @param totalRows how many investment transactions are in the {@code from}/{@code to} range, void
 *     ones included
 * @param firstIndex the 0-based index of the page's first row among those
 * @param prevCursor pass as {@code cursor} with {@code direction=backward} for the page before;
 *     null at the start of the range, and on an empty page
 * @param nextCursor pass as {@code cursor} for the next page; null when there are no more rows, and
 *     on an empty page
 */
public record InvestmentTxnPage(
    String accountUid,
    String currency,
    long totalRows,
    long firstIndex,
    List<InvestmentTxnRow> rows,
    @OpenApiNullable String prevCursor,
    @OpenApiNullable String nextCursor) {}

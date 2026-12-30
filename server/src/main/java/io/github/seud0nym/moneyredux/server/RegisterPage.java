package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * A page of {@code GET /api/accounts/{uid}/register}. Its rows are in register order, whichever
 * direction it was read in.
 *
 * @param kind the account's kind, as in {@link AccountSummary}, which names the amounts' columns
 * @param startBalanceCents the balance before the page's first row: the sum of every non-void
 *     transaction ordered before it, the opening balance and rows that do not match {@code q}
 *     included
 * @param totalRows how many rows of the {@code from}/{@code to} range match {@code q} (all, without
 *     it), void rows included
 * @param firstIndex the 0-based index of the page's first row among those
 * @param prevCursor pass as {@code cursor} with {@code direction=backward} for the page before;
 *     null at the start of the range, and on an empty page
 * @param nextCursor pass as {@code cursor} for the next page; null when there are no more such
 *     rows, and on an empty page
 */
public record RegisterPage(
    String accountUid,
    String kind,
    String currency,
    long startBalanceCents,
    long totalRows,
    long firstIndex,
    List<RegisterRow> rows,
    @OpenApiNullable String prevCursor,
    @OpenApiNullable String nextCursor) {}

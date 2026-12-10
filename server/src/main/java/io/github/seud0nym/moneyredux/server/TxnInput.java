package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;
import java.util.List;

/**
 * The body of {@code POST /api/accounts/{uid}/transactions} and {@code PUT
 * /api/transactions/{uid}}. A {@code PUT} replaces every field listed here; the kind, the account
 * and import references are kept.
 *
 * @param postedOn {@code YYYY-MM-DD}
 * @param amountCents minor units of the account's currency, signed from the account's point of
 *     view; the splits must sum to it
 * @param newPayeeName a payee to create in the same write, named by a new transaction that picks
 *     none; refused with {@code payeeUid}, and no payee is left behind if the write is refused
 * @param clearedState {@code uncleared} (the default), {@code cleared} or {@code reconciled}
 * @param voided a void transaction is kept and shown but counts nowhere; default false
 * @param splits one or more lines, in display order
 */
public record TxnInput(
    @OpenApiRequired String postedOn,
    @OpenApiNullable String number,
    @OpenApiNullable String payeeUid,
    @OpenApiNullable String newPayeeName,
    @OpenApiNullable String memo,
    long amountCents,
    @OpenApiNullable String clearedState,
    @OpenApiNullable Boolean voided,
    @OpenApiRequired List<TxnSplitInput> splits) {}

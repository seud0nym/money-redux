package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;
import java.util.List;

/**
 * The body of {@code POST /api/accounts/{uid}/transactions} and {@code PUT
 * /api/transactions/{uid}}. A {@code PUT} replaces every field listed here, except that it keeps
 * {@code classifications} when it leaves them out; the kind, the account and import references are
 * kept.
 *
 * @param uid on {@code POST} only: the new transaction's uid, made by the client (a lowercase
 *     UUIDv7, as {@code Uid} makes), so that a retry is safe. A retry with the same uid that would
 *     write the same transaction writes nothing and returns that transaction; any other request
 *     with a uid already used, or used by a transaction since deleted, is refused ({@code
 *     UID_IN_USE}). The server makes one when none is given. Refused on {@code PUT}.
 * @param postedOn {@code YYYY-MM-DD}
 * @param amountCents minor units of the account's currency, signed from the account's point of
 *     view; the splits must sum to it
 * @param currencyCode the account's currency as the amounts were entered in it; refused with {@link
 *     ErrorCode#ACCOUNT_CURRENCY_CHANGED} when the account's currency is now another
 * @param newPayeeName a payee to create in the same write, named by a new transaction that picks
 *     none; refused with {@code payeeUid}, and no payee is left behind if the write is refused
 * @param clearedState {@code uncleared} (the default) or {@code cleared}. {@code reconciled} is
 *     accepted only on {@code PUT}, for a transaction that is reconciled already: only finishing a
 *     statement makes one so. Such a transaction stays reconciled when this is that or left out
 * @param voided a void transaction is kept and shown but counts nowhere; default false
 * @param classifications the values the transaction has: at most one of each classification. They
 *     replace the ones it had, so an empty list removes them all. Null or left out, a {@code PUT}
 *     keeps the ones it had, so that a client that does not know them removes none
 * @param splits one or more lines, in display order
 */
public record TxnInput(
    @OpenApiNullable String uid,
    @OpenApiRequired String postedOn,
    @OpenApiNullable String number,
    @OpenApiNullable String payeeUid,
    @OpenApiNullable String newPayeeName,
    @OpenApiNullable String memo,
    long amountCents,
    @OpenApiRequired String currencyCode,
    @OpenApiNullable String clearedState,
    @OpenApiNullable Boolean voided,
    @OpenApiNullable List<AssignedClassificationInput> classifications,
    @OpenApiRequired List<TxnSplitInput> splits) {}

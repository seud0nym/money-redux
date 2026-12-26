package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One line of {@link TxnInput}. A line is a category (or uncategorised), or one side of a transfer:
 * never both.
 *
 * @param uid on {@code PUT} only: an existing line of the same transaction to keep; null for a new
 *     line. Lines of the transaction that are not named are deleted
 * @param amountCents minor units, signed as the transaction
 * @param transferAccountUid makes the line one side of a transfer to that account; the server
 *     creates and maintains the other side
 * @param transferAmountCents the amount on the other account's side, in its currency. Optional when
 *     both accounts have the same currency (it is then the negated amount); required otherwise
 * @param transferCurrencyCode the other account's currency as {@code transferAmountCents} was
 *     entered in it: given exactly when that is; refused with {@link
 *     ErrorCode#ACCOUNT_CURRENCY_CHANGED} when that account's currency is now another
 * @param classifications as {@link TxnInput#classifications()}, for the line's own values, which
 *     override the transaction's. Null or left out, a line kept by its {@code uid} keeps its own,
 *     and a new line has none
 */
public record TxnSplitInput(
    @OpenApiNullable String uid,
    long amountCents,
    @OpenApiNullable String categoryUid,
    @OpenApiNullable String memo,
    @OpenApiNullable String transferAccountUid,
    @OpenApiNullable Long transferAmountCents,
    @OpenApiNullable String transferCurrencyCode,
    @OpenApiNullable List<AssignedClassificationInput> classifications) {}

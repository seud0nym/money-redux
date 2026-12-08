package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One line of {@link TxnDetail}.
 *
 * @param categoryPath the category's names from the top level down; empty when it is null
 * @param transferAccountUid for one side of a transfer: the other side's account, else null
 * @param transferTxnUid the other side's transaction, else null
 * @param transferAmountCents the other side's amount, in its account's currency, else null
 * @param investmentCash whether the line is the cash of an investment activity; such a transaction
 *     cannot be edited here
 */
public record TxnSplitDetail(
    String uid,
    long amountCents,
    @OpenApiNullable String categoryUid,
    List<String> categoryPath,
    @OpenApiNullable String memo,
    @OpenApiNullable String transferAccountUid,
    @OpenApiNullable String transferTxnUid,
    @OpenApiNullable Long transferAmountCents,
    boolean investmentCash) {}

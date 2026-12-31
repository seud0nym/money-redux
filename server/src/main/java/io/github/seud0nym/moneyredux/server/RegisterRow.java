package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One transaction in {@code GET /api/accounts/{uid}/register}. Amounts are minor units of the
 * account's currency, signed from the account's point of view.
 *
 * @param postedOn {@code YYYY-MM-DD}
 * @param paymentCents on a loan account, the whole payment, unsigned, of which {@code amountCents}
 *     is the principal; null on any other account, and on a row that is not a payment (an opening
 *     balance, interest charged) or whose payment cannot be told
 * @param voided a void row is shown but leaves the running balance unchanged
 * @param version the transaction's version, as in {@link TxnDetail}, for {@code DELETE}
 * @param runningBalanceCents the account's balance after this row
 * @param splitCount the number of split lines; the three details below are given only when it is 1
 * @param categoryUid the single split's category, or null
 * @param categoryPath that category's names from the top level down; empty when it is null
 * @param transfer the single split's other side (a transfer or an investment cash leg), or, for an
 *     investment row with no splits, the row holding its cash leg; null otherwise
 * @param splitTransfer of a transaction with several lines, the first that is a transfer or the
 *     cash of an investment in another account; null when there is none
 * @param investment whether it is an investment activity or holds the cash of one, on any of its
 *     lines: a write to it is refused ({@link ErrorCode#INVESTMENT_TXN})
 */
public record RegisterRow(
    String uid,
    String postedOn,
    String kind,
    @OpenApiNullable String number,
    @OpenApiNullable String payeeUid,
    @OpenApiNullable String payeeName,
    @OpenApiNullable String memo,
    long amountCents,
    @OpenApiNullable Long paymentCents,
    String clearedState,
    boolean voided,
    long version,
    long runningBalanceCents,
    int splitCount,
    @OpenApiNullable String categoryUid,
    List<String> categoryPath,
    @OpenApiNullable RegisterTransfer transfer,
    @OpenApiNullable RegisterSplitTransfer splitTransfer,
    boolean investment) {}

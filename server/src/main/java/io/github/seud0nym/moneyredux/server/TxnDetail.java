package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One transaction with its lines: the answer of {@code GET}, {@code POST} and {@code PUT} on
 * transactions. Amounts are minor units of the account's currency, signed from its point of view.
 *
 * @param kind {@code standard}, {@code opening}, {@code valuation} or {@code investment}
 * @param imported whether the transaction came from a Money file; it is editable all the same (a
 *     re-import replaces it with Money's values, schema design D15)
 * @param splits the lines, in display order
 */
public record TxnDetail(
    String uid,
    String accountUid,
    String postedOn,
    String kind,
    @OpenApiNullable String number,
    @OpenApiNullable String payeeUid,
    @OpenApiNullable String memo,
    long amountCents,
    String clearedState,
    boolean voided,
    boolean imported,
    List<TxnSplitDetail> splits) {}

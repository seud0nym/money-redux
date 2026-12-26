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
 * @param version changes whenever the transaction changes, and when the other side of one of its
 *     transfers is changed through this API; {@code PUT} and {@code DELETE} take the version read
 *     and refuse a stale one. Only compare it for equality
 * @param payeeName the name of the payee {@code payeeUid} names, read in the same call, so a client
 *     never pairs an old name with a new uid
 * @param classifications the values the transaction itself has. Each counts for every line without
 *     a value of its own of that classification
 * @param splits the lines, in display order
 */
public record TxnDetail(
    String uid,
    String accountUid,
    String postedOn,
    String kind,
    @OpenApiNullable String number,
    @OpenApiNullable String payeeUid,
    @OpenApiNullable String payeeName,
    @OpenApiNullable String memo,
    long amountCents,
    String clearedState,
    boolean voided,
    boolean imported,
    long version,
    List<AssignedClassification> classifications,
    List<TxnSplitDetail> splits) {}

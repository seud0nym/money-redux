package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiPropertyType;

/**
 * One transaction in {@code GET /api/accounts/{uid}/investment-transactions}. Its amounts and
 * quantity are unsigned: the activity gives their direction.
 *
 * @param postedOn {@code YYYY-MM-DD}
 * @param activity as stored, such as {@code buy} (docs/schema-design.md, section 3.5)
 * @param securityUid the security, or null: income and expenses can be without one
 * @param securityCurrency the currency of the price
 * @param voided a void row is shown but counts nowhere
 * @param quantityE8 units x 10^8 in today's units, or null if it has none (or, after a split, does
 *     not fit in 64 bits)
 * @param priceE10 price per unit x 10^10 in today's units, or null likewise
 * @param commissionCents counted in the total, or null
 * @param totalCents commission included; null for an activity that has no total
 * @param splitAdjusted the quantity and price were recorded before a stock split, and are put in
 *     today's units here
 * @param transfer the other side of a transfer of shares between accounts, or null
 * @param cash the transaction that holds its cash, usually in the linked cash account but possibly
 *     in this one; null if no cash moved
 * @param version as in {@link InvestmentTxnDetail}, for {@code DELETE}
 */
public record InvestmentTxnRow(
    String uid,
    String postedOn,
    String activity,
    @OpenApiNullable String securityUid,
    @OpenApiNullable String securityName,
    @OpenApiNullable String symbol,
    @OpenApiNullable String securityCurrency,
    String clearedState,
    boolean voided,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiNullable
        Long quantityE8,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiNullable
        Long priceE10,
    @OpenApiNullable Long commissionCents,
    @OpenApiNullable Long totalCents,
    boolean splitAdjusted,
    @OpenApiNullable String memo,
    @OpenApiNullable RegisterTransfer transfer,
    @OpenApiNullable RegisterTransfer cash,
    long version) {}

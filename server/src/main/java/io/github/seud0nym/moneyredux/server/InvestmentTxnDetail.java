package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiPropertyType;

/**
 * An investment transaction as an editor reads it: {@code GET /api/investment-transactions/{uid}}.
 * Its figures are as recorded, not put in today's units after a stock split as {@link
 * InvestmentTxnRow} has them. They are unsigned: the activity gives their direction.
 *
 * @param postedOn {@code YYYY-MM-DD}
 * @param activity as stored, such as {@code buy} (docs/schema-design.md, section 3.5). Short sales
 *     and transfers of shares can be read but not changed
 * @param quantityE8 units x 10^8, or null
 * @param priceE10 price per unit x 10^10, or null
 * @param priceCurrencyCode the security's currency, or null without a security
 * @param commissionCents counted in the total, or null
 * @param accruedInterestCents interest bought or sold with a bond, counted in the total; only from
 *     Money, and it cannot be changed here
 * @param totalCents commission included; null for an activity that has no total
 * @param currencyCode the account's currency, of every {@code Cents} field
 * @param cash the transaction that holds its cash, which may be this one; null if no cash moved
 * @param imported it came from Money, and a re-import puts it back as Money has it
 * @param version send it with a change; any change to the transaction moves it
 */
public record InvestmentTxnDetail(
    String uid,
    String accountUid,
    String postedOn,
    String activity,
    @OpenApiNullable String securityUid,
    @OpenApiNullable String securityName,
    @OpenApiNullable String symbol,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiNullable
        Long quantityE8,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiNullable
        Long priceE10,
    @OpenApiNullable String priceCurrencyCode,
    @OpenApiNullable Long commissionCents,
    @OpenApiNullable Long accruedInterestCents,
    @OpenApiNullable Long totalCents,
    String currencyCode,
    @OpenApiNullable RegisterTransfer cash,
    @OpenApiNullable String memo,
    String clearedState,
    boolean voided,
    boolean imported,
    long version) {}

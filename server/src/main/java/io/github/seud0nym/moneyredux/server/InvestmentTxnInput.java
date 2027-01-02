package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiPropertyType;
import io.javalin.openapi.OpenApiRequired;

/**
 * The body of {@code POST /api/accounts/{uid}/investment-transactions} and {@code PUT
 * /api/investment-transactions/{uid}}. A {@code PUT} replaces every field listed here; the account,
 * the payee, any accrued interest and import references are kept. Quantity, price and cents are
 * unsigned: the activity gives their direction. Which figures an activity needs and refuses is in
 * the operation's description.
 *
 * @param uid on {@code POST} only: the new transaction's uid, made by the client (a lowercase
 *     UUIDv7), so that a retry is safe, as for {@link TxnInput#uid()}. Refused on {@code PUT}
 * @param postedOn {@code YYYY-MM-DD}
 * @param activity as stored, such as {@code buy} (docs/schema-design.md, section 3.5)
 * @param quantityE8 units x 10^8, more than zero
 * @param priceE10 price per unit x 10^10
 * @param priceCurrencyCode the security's currency as the price was entered in it, sent with the
 *     price and only then; refused with {@link ErrorCode#SECURITY_CURRENCY_CHANGED} when the
 *     security's currency is now another
 * @param commissionCents counted in the total; null for none
 * @param totalCents what was paid, received or added, commission included
 * @param currencyCode the account's currency as the amounts were entered in it; refused with {@link
 *     ErrorCode#ACCOUNT_CURRENCY_CHANGED} when the account's currency is now another
 * @param cashAccountUid where the cash comes from or goes to, in the same currency. Null on {@code
 *     POST}: the account's linked cash account that is open, or the account itself without one.
 *     Null on {@code PUT}: where it is now. Refused for an activity that moves no cash
 * @param clearedState {@code uncleared} (the default) or {@code cleared}, of this transaction; the
 *     cash has its own. {@code reconciled} is accepted only on {@code PUT}, for a transaction that
 *     is reconciled already
 * @param voided a void transaction is kept and shown but counts nowhere, and nor does its cash;
 *     default false
 */
public record InvestmentTxnInput(
    @OpenApiNullable String uid,
    @OpenApiRequired String postedOn,
    @OpenApiRequired String activity,
    @OpenApiNullable String securityUid,
    @OpenApiPropertyType(definedBy = String.class) @OpenApiNullable Long quantityE8,
    @OpenApiPropertyType(definedBy = String.class) @OpenApiNullable Long priceE10,
    @OpenApiNullable String priceCurrencyCode,
    @OpenApiNullable Long commissionCents,
    @OpenApiNullable Long totalCents,
    @OpenApiRequired String currencyCode,
    @OpenApiNullable String cashAccountUid,
    @OpenApiNullable String memo,
    @OpenApiNullable String clearedState,
    @OpenApiNullable Boolean voided) {}

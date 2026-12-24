package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;

/**
 * The fees or the interest of a statement, as entered in its details ({@link StatementInput}).
 *
 * @param amountCents minor units of the account's currency, signed from the account's point of
 *     view: money taken out of the account, or charged to a card, is negative; not zero
 * @param postedOn {@code YYYY-MM-DD}
 * @param categoryUid the category, or null for none
 */
public record StatementEntryInput(
    long amountCents, @OpenApiRequired String postedOn, @OpenApiNullable String categoryUid) {}

package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * One top-level category's spending, its subcategories included.
 *
 * @param uid the category's uid; null for uncategorised money out
 * @param name the category's name; null for uncategorised money out
 * @param spentCents money spent, positive; negative when refunds exceed spending
 */
public record SpendingCategory(
    @OpenApiNullable String uid, @OpenApiNullable String name, long spentCents) {}

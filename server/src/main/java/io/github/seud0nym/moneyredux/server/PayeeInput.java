package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/** Body of {@code PUT /api/payees/{uid}}. It replaces every field, the aliases included. */
public record PayeeInput(
    String name,
    boolean hidden,
    @OpenApiNullable String defaultCategoryUid,
    @OpenApiNullable String notes,
    List<PayeeAliasItem> aliases) {}

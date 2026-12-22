package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/** A payee with everything that can be edited, and the version an edit or merge sends back. */
public record PayeeDetail(
    String uid,
    String name,
    boolean hidden,
    @OpenApiNullable String defaultCategoryUid,
    @OpenApiNullable String notes,
    List<PayeeAliasItem> aliases,
    long version) {}

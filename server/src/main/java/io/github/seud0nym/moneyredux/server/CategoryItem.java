package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/** A category for a list or picker. {@code path} holds the names from the top level down to it. */
public record CategoryItem(
    String uid,
    String name,
    @OpenApiNullable String parentUid,
    int depth,
    String kind,
    List<String> path,
    boolean hidden) {}

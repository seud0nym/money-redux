package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/** A category, and the version an edit or merge sends back. */
public record CategoryDetail(
    String uid,
    String name,
    @OpenApiNullable String parentUid,
    int depth,
    String kind,
    List<String> path,
    boolean hidden,
    long version) {}

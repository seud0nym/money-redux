package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;
import java.util.Set;

/** Body of a category move: the new parent, or null for the top level. */
public record MoveInput(@OpenApiRequired @OpenApiNullable String parentUid) {

  static final Set<String> FIELDS = Set.of("parentUid");
}

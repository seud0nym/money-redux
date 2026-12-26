package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiRequired;

/**
 * A classification value to give a transaction or one of its lines.
 *
 * @param classificationUid the classification; at most once in a list
 * @param valueUid one of that classification's values
 */
public record AssignedClassificationInput(
    @OpenApiRequired String classificationUid, @OpenApiRequired String valueUid) {}

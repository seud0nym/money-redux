package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * The value a transaction, or one of its lines, has of a classification.
 *
 * @param valuePath the value's names from the top level down, so that a hidden one, which {@code
 *     GET /api/classifications} leaves out, can be shown
 */
public record AssignedClassification(
    String classificationUid, String valueUid, List<String> valuePath) {}

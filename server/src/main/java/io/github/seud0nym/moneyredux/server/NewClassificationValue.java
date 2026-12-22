package io.github.seud0nym.moneyredux.server;

/**
 * Request body of {@code POST /api/classifications/{uid}/values}. The parent is a value of the same
 * classification, and may be left out for a top-level value.
 */
public record NewClassificationValue(String name, String parentUid) {}

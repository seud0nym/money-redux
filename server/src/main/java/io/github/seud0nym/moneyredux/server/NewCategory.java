package io.github.seud0nym.moneyredux.server;

/**
 * Request body of {@code POST /api/categories}. A top-level category needs a {@code kind} ({@code
 * income} or {@code expense}); under a parent the kind is the parent's, and may be left out.
 */
public record NewCategory(String name, String parentUid, String kind) {}

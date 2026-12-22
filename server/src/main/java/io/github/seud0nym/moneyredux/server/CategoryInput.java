package io.github.seud0nym.moneyredux.server;

/** Body of {@code PUT /api/categories/{uid}}. */
public record CategoryInput(String name, boolean hidden) {}

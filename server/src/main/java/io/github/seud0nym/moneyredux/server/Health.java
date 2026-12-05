package io.github.seud0nym.moneyredux.server;

/** Body of {@code GET /api/health}. */
public record Health(String status, String mode) {}

package io.github.seud0nym.moneyredux.server.standalone;

/** The body of {@code POST /api/launch-codes}: a one-time code for {@code GET /launch?code=}. */
public record LaunchCode(String code) {}

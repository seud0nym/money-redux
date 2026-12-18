package io.github.seud0nym.moneyredux.server;

/** Build and runtime details returned by {@code GET /api/about}. */
public record About(
    String version,
    String commit,
    String commitShort,
    String commitTime,
    String buildTime,
    boolean dirty,
    String mode,
    Integer schemaVersion,
    String sqliteVersion,
    String javaVersion) {}

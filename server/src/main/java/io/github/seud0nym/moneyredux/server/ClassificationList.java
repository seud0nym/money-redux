package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** Body of {@code GET /api/classifications}. */
public record ClassificationList(List<ClassificationItem> classifications) {}

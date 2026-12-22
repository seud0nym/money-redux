package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * The answer of {@code GET /api/schedule-dates}: a rule's coming dates, {@code YYYY-MM-DD},
 * earliest first. Fewer than asked for when the rule runs out.
 */
public record ScheduleDates(List<String> dates) {}

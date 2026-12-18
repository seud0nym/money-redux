package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * One line of a {@link ScheduleInput}: a category, a transfer to another account, or neither.
 *
 * @param uid on {@code PUT} only: an existing line of this schedule to keep. A kept line keeps its
 *     loan part (principal, interest or extra) while its category and transfer account are
 *     unchanged; other lines are deleted
 * @param transferAccountUid the account on the other side of a transfer line; not with {@code
 *     categoryUid}, and not the schedule's own account
 */
public record ScheduleLineInput(
    @OpenApiNullable String uid,
    long amountCents,
    @OpenApiNullable String categoryUid,
    @OpenApiNullable String transferAccountUid,
    @OpenApiNullable String memo) {}

package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One line of a {@link ScheduleDetail}.
 *
 * @param categoryPath the category's names from the top level down; empty with no category
 * @param loanPart {@code principal}, {@code interest} or {@code extra} on a loan payment, else null
 */
public record ScheduleLineDetail(
    String uid,
    long amountCents,
    @OpenApiNullable String categoryUid,
    List<String> categoryPath,
    @OpenApiNullable String transferAccountUid,
    @OpenApiNullable String transferAccountName,
    @OpenApiNullable String loanPart,
    @OpenApiNullable String memo) {}

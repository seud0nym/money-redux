package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One split line of a {@link Bill}.
 *
 * @param categoryUid the line's category, or null
 * @param categoryPath that category's names from the top level down; empty when it is null
 * @param transferAccountUid the account a transfer line goes to, or null
 * @param loanPart {@code principal}, {@code interest} or {@code extra} on a loan payment, else null
 */
public record BillLine(
    long lineNo,
    long amountCents,
    @OpenApiNullable String categoryUid,
    List<String> categoryPath,
    @OpenApiNullable String transferAccountUid,
    @OpenApiNullable String transferAccountName,
    @OpenApiNullable String loanPart,
    @OpenApiNullable String memo) {}

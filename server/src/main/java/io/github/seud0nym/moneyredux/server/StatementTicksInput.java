package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * The body of {@code POST /api/statements/{uid}/ticks}. Ticking a transaction that is ticked, or
 * unticking one that is not, changes nothing.
 *
 * @param tick the uids of the transactions to tick
 * @param untick the uids of the transactions to untick; none may also be in {@code tick}
 */
public record StatementTicksInput(
    @OpenApiNullable List<String> tick, @OpenApiNullable List<String> untick) {}

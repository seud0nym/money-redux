package io.github.seud0nym.moneyredux.server;

/** Request body of {@code POST /api/payees}. The default category is optional. */
public record NewPayee(String name, String defaultCategoryUid) {}

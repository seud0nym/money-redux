package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** Body of {@code GET /api/categories}: matching categories in path order. */
public record CategoryList(List<CategoryItem> categories) {}

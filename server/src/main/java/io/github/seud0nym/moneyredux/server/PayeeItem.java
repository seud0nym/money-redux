package io.github.seud0nym.moneyredux.server;

/**
 * A payee for a list or picker. {@code matchedAlias} is set only in a search, when the payee was
 * found through an alias and not its name.
 */
public record PayeeItem(
    String uid, String name, boolean hidden, String defaultCategoryUid, String matchedAlias) {}

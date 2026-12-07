package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** A value of a classification; {@code path} holds the names from the top value down to it. */
public record ClassificationValueItem(
    String uid, String name, String parentUid, List<String> path, boolean hidden) {}

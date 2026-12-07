package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** A classification with its values (all of them, or only the ones matching a search). */
public record ClassificationItem(String uid, String name, List<ClassificationValueItem> values) {}

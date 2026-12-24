package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * A category for entry to fill in when a payee is picked: part of {@link PayeeLast}.
 *
 * @param path the category's names from the top level down
 */
public record PayeeCategory(String uid, List<String> path) {}

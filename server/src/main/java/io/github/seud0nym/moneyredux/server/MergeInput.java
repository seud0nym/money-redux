package io.github.seud0nym.moneyredux.server;

import java.util.Set;

/** Body of a merge: the payee or category that takes over from the one in the path. */
public record MergeInput(String intoUid) {

  static final Set<String> FIELDS = Set.of("intoUid");
}

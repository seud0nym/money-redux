package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** A category, and the version an edit or merge sends back. */
public record CategoryDetail(
    String uid,
    String name,
    String parentUid,
    int depth,
    String kind,
    List<String> path,
    boolean hidden,
    long version) {}

package io.github.seud0nym.moneyredux.server.standalone;

/**
 * The body of {@code GET /api/windows}: how many app windows are connected, and whether one that
 * was announced (a launch code was issued for it) is still to connect.
 */
public record OpenWindows(int connected, boolean expected) {

  static final OpenWindows NONE = new OpenWindows(0, false);
}

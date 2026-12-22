package io.github.seud0nym.moneyredux.server;

import io.javalin.http.Context;
import java.util.Map;

/** Query and body handling shared by the picker list endpoints. */
final class Lists {

  static final int DEFAULT_LIMIT = 50;
  static final int MAX_LIMIT = 200;
  static final int MAX_NAME_LENGTH = 200;

  private Lists() {}

  static ApiException badRequest(String field) {
    return new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", field));
  }

  /** The search text: trimmed, or null when absent or blank. */
  static String query(Context ctx) {
    String q = ctx.queryParam("q");
    if (q == null || q.isBlank()) {
      return null;
    }
    return q.strip();
  }

  static boolean includeHidden(Context ctx) {
    String v = ctx.queryParam("includeHidden");
    if (v == null || v.equals("false")) {
      return false;
    }
    if (v.equals("true")) {
      return true;
    }
    throw badRequest("includeHidden");
  }

  static int limit(Context ctx) {
    String v = ctx.queryParam("limit");
    if (v == null) {
      return DEFAULT_LIMIT;
    }
    try {
      int n = Integer.parseInt(v);
      if (n >= 1 && n <= MAX_LIMIT) {
        return n;
      }
    } catch (NumberFormatException e) {
      // falls through to the error below
    }
    throw badRequest("limit");
  }

  /** How many matches to skip: 0 or more, for the page after the first. */
  static int offset(Context ctx) {
    String v = ctx.queryParam("offset");
    if (v == null) {
      return 0;
    }
    try {
      int n = Integer.parseInt(v);
      if (n >= 0) {
        return n;
      }
    } catch (NumberFormatException e) {
      // falls through to the error below
    }
    throw badRequest("offset");
  }

  /** A required name: trimmed, not blank, not longer than {@link #MAX_NAME_LENGTH}. */
  static String name(String raw) {
    return name(raw, "name");
  }

  /** As {@link #name(String)}, naming {@code field} in the error. */
  static String name(String raw, String field) {
    if (raw == null || raw.isBlank() || raw.strip().length() > MAX_NAME_LENGTH) {
      throw badRequest(field);
    }
    return raw.strip();
  }
}

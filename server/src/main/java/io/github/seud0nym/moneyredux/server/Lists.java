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

  /** A required name: trimmed, not blank, not longer than {@link #MAX_NAME_LENGTH}. */
  static String name(String raw) {
    if (raw == null || raw.isBlank() || raw.strip().length() > MAX_NAME_LENGTH) {
      throw badRequest("name");
    }
    return raw.strip();
  }

  /** The JSON request body as {@code type}; a body that does not parse is a bad request. */
  static <T> T body(Context ctx, Class<T> type) {
    T body;
    try {
      body = ctx.bodyAsClass(type);
    } catch (Exception e) {
      throw badRequest("body");
    }
    if (body == null) {
      throw badRequest("body");
    }
    return body;
  }
}

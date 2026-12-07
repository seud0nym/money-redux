package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.javalin.http.Context;
import java.math.BigInteger;
import java.util.Map;
import java.util.Set;

/**
 * Reads a small JSON object from a request body, field by field, so every problem is a {@code
 * BAD_REQUEST} naming the field and never echoes a value. Integers must be JSON integers within a
 * long: {@code 1.5}, {@code 1.0} and {@code "150"} are refused rather than rounded or converted. An
 * unknown property is refused too (field {@code body}), so a misspelt field is never dropped.
 */
final class JsonBody {

  /**
   * One JSON value and nothing after it but whitespace, with no property given twice: anything else
   * is a malformed body, not one whose first part is used.
   */
  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  private final Map<?, ?> map;

  private JsonBody(Map<?, ?> map) {
    this.map = map;
  }

  /** The request's body as a JSON object holding only {@code allowed} properties. */
  static JsonBody read(Context ctx, Set<String> allowed) {
    // Only JSON: a cross-site HTML form can post text/plain or form data without a CORS preflight,
    // but not application/json.
    String type = ctx.contentType();
    if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
      throw new ApiException(415, ErrorCode.UNSUPPORTED_MEDIA_TYPE, Map.of());
    }
    Object body;
    try {
      body = MAPPER.readValue(ctx.bodyAsBytes(), Object.class);
    } catch (Exception e) {
      // Not JSON. The parser's exception can quote the body, so nothing of it is kept.
      throw badRequest("body");
    }
    if (!(body instanceof Map<?, ?> m)) {
      throw badRequest("body");
    }
    for (Object key : m.keySet()) {
      if (!allowed.contains(key)) {
        throw badRequest("body");
      }
    }
    return new JsonBody(m);
  }

  String optionalString(String field) {
    Object v = map.get(field);
    if (v == null || v instanceof String) {
      return (String) v;
    }
    throw badRequest(field);
  }

  /** A required {@code YYYY-MM-DD} date. */
  String requiredDate(String field) {
    String v = optionalString(field);
    if (v == null || !RegisterHandler.isDate(v)) {
      throw badRequest(field);
    }
    return v;
  }

  /** A required JSON integer within a long: Jackson reads one as Integer, Long or BigInteger. */
  long requiredLong(String field) {
    Object v = map.get(field);
    if (v instanceof Integer i) {
      return i;
    }
    if (v instanceof Long l) {
      return l;
    }
    if (v instanceof BigInteger b && b.bitLength() < Long.SIZE) {
      return b.longValueExact();
    }
    throw badRequest(field);
  }

  static ApiException badRequest(String field) {
    return new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", field));
  }
}

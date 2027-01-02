package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.javalin.http.Context;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The one strict reader for a JSON request body, used by every write endpoint. It refuses anything
 * but {@code application/json} (415). A body that is not exactly one JSON object, has content after
 * it, gives a property twice or holds an unknown property is a {@code BAD_REQUEST} with field
 * {@code body}. Field readers name the field's path (such as {@code splits[1].amountCents}) and
 * never echo a value. Integers must be JSON integers that a JavaScript number holds exactly ({@link
 * #MAX_INTEGER}): {@code 1.5}, {@code 1.0} and {@code "150"} are refused rather than rounded or
 * converted. Quantities and prices, which can be larger, are decimal strings instead ({@link
 * #optionalScaled}; docs/architecture.md, Large numbers). The parser's exceptions can quote the
 * body, so they are dropped: never logged or returned.
 */
final class RequestBody {

  /**
   * The largest JSON integer accepted, either sign: 2^53 - 1, as a JavaScript number is a double.
   */
  static final long MAX_INTEGER = (1L << 53) - 1;

  /** An integer as {@link Long#toString(long)} writes it, so that each has one form. */
  private static final Pattern INTEGER = Pattern.compile("0|-?[1-9][0-9]{0,18}");

  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();

  private final Map<?, ?> map;
  private final String path;

  private RequestBody(Map<?, ?> map, String path) {
    this.map = map;
    this.path = path;
  }

  /** The request's body as a JSON object holding only {@code allowed} properties. */
  static RequestBody read(Context ctx, Set<String> allowed) {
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
    return of(m, allowed, "body", "");
  }

  private static RequestBody of(Map<?, ?> m, Set<String> allowed, String at, String path) {
    for (Object key : m.keySet()) {
      if (!allowed.contains(key)) {
        // Names the object holding the property, not the property: it may be anything.
        throw badRequest(at);
      }
    }
    return new RequestBody(m, path);
  }

  /** Whether the property is present, even as null. */
  boolean has(String field) {
    return map.containsKey(field);
  }

  /** Whether the property is present and not null. */
  boolean given(String field) {
    return map.get(field) != null;
  }

  /** A string, or null when absent or null. */
  String optionalString(String field) {
    Object v = map.get(field);
    if (v == null || v instanceof String) {
      return (String) v;
    }
    throw badRequest(at(field));
  }

  String requiredString(String field) {
    String v = optionalString(field);
    if (v == null) {
      throw badRequest(at(field));
    }
    return v;
  }

  /** A required {@code YYYY-MM-DD} date. */
  String requiredDate(String field) {
    String v = requiredString(field);
    if (!RegisterHandler.isDate(v)) {
      throw badRequest(at(field));
    }
    return v;
  }

  /** Whether the API takes {@code value}: at most {@link #MAX_INTEGER} either sign. */
  static boolean withinLimit(long value) {
    return value >= -MAX_INTEGER && value <= MAX_INTEGER;
  }

  /** A required JSON integer, at most {@link #MAX_INTEGER} either sign. */
  long requiredLong(String field) {
    Object v = map.get(field);
    if (v == null) {
      throw badRequest(at(field));
    }
    return integer(v, at(field));
  }

  /** A JSON integer, at most {@link #MAX_INTEGER} either sign, or null when absent or null. */
  Long optionalLong(String field) {
    Object v = map.get(field);
    return v == null ? null : integer(v, at(field));
  }

  /** A required quantity or price, as {@link #optionalScaled}. */
  long requiredScaled(String field) {
    Long v = optionalScaled(field);
    if (v == null) {
      throw badRequest(at(field));
    }
    return v;
  }

  /**
   * A quantity (x 10^8) or price (x 10^10), or null when absent or null: any long, as a string of
   * decimal digits, because these can be larger than a JSON integer can be in JavaScript.
   */
  Long optionalScaled(String field) {
    String v = optionalString(field);
    if (v == null) {
      return null;
    }
    if (!INTEGER.matcher(v).matches()) {
      throw badRequest(at(field));
    }
    try {
      return Long.valueOf(v);
    } catch (NumberFormatException _) {
      // Nineteen digits can still be past a long. The exception quotes the value: not kept.
      throw badRequest(at(field));
    }
  }

  /** A boolean, or null when absent or null. */
  Boolean optionalBoolean(String field) {
    Object v = map.get(field);
    if (v == null || v instanceof Boolean) {
      return (Boolean) v;
    }
    throw badRequest(at(field));
  }

  /**
   * A required non-empty array of objects holding only {@code allowed} properties, at most {@code
   * max} long. The paths of its elements are {@code field[i]}.
   */
  List<RequestBody> objectList(String field, Set<String> allowed, int max) {
    List<RequestBody> out = objects(field, allowed, max);
    if (out.isEmpty()) {
      throw badRequest(at(field));
    }
    return out;
  }

  /** As {@link #objectList}, but the array may be empty; it must still be given. */
  List<RequestBody> objects(String field, Set<String> allowed, int max) {
    if (!(map.get(field) instanceof List<?> list) || list.size() > max) {
      throw badRequest(at(field));
    }
    List<RequestBody> out = new ArrayList<>(list.size());
    for (int i = 0; i < list.size(); i++) {
      String element = at(field) + "[" + i + "]";
      if (!(list.get(i) instanceof Map<?, ?> m)) {
        throw badRequest(element);
      }
      out.add(of(m, allowed, element, element + "."));
    }
    return out;
  }

  /** As {@link #objects}, or null when absent or null. */
  List<RequestBody> optionalObjects(String field, Set<String> allowed, int max) {
    return given(field) ? objects(field, allowed, max) : null;
  }

  /** An object holding only {@code allowed} properties, or null when absent or null. */
  RequestBody optionalObject(String field, Set<String> allowed) {
    Object v = map.get(field);
    if (v == null) {
      return null;
    }
    if (!(v instanceof Map<?, ?> m)) {
      throw badRequest(at(field));
    }
    return of(m, allowed, at(field), at(field) + ".");
  }

  /** An array of strings, at most {@code max} long, or null when absent or null. */
  List<String> optionalStrings(String field, int max) {
    Object v = map.get(field);
    if (v == null) {
      return null;
    }
    if (!(v instanceof List<?> list) || list.size() > max) {
      throw badRequest(at(field));
    }
    List<String> out = new ArrayList<>(list.size());
    for (int i = 0; i < list.size(); i++) {
      if (!(list.get(i) instanceof String s)) {
        throw badRequest(at(field) + "[" + i + "]");
      }
      out.add(s);
    }
    return out;
  }

  private String at(String field) {
    return path + field;
  }

  /** Jackson reads integers as Integer, Long or, past a long, BigInteger. */
  private static long integer(Object v, String at) {
    if (v instanceof Integer i) {
      return i;
    }
    if (v instanceof Long l && withinLimit(l)) {
      return l;
    }
    throw badRequest(at);
  }

  static ApiException badRequest(String field) {
    return new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", field));
  }
}

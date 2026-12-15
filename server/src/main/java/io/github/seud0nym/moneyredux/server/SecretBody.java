package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.util.JsonRecyclerPools;
import io.javalin.http.Context;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The body of a request that carries a password or a key (docs/schema-design.md D18.8): one JSON
 * object of string or boolean properties. Every failure, whatever it is, is the same 400 {@code
 * INVALID_REQUEST} with no parameters: a parser's message, or even which field failed, could tell
 * something about the secret. Nothing of the body is logged or returned.
 *
 * <p>Strings are read straight into {@code char[]} arrays, never a {@code String}, and {@link
 * #close()} zeroes them. The request's body bytes are zeroed once read, and the parser keeps no
 * buffers for reuse. Copies the HTTP server made while receiving the request are beyond reach.
 */
final class SecretBody implements AutoCloseable {

  /** A larger body is refused unread: no secret needs more. */
  static final int MAX_BYTES = 8 * 1024;

  private static final JsonFactory JSON =
      JsonFactory.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .recyclerPool(JsonRecyclerPools.nonRecyclingPool())
          .build();

  private final Map<String, char[]> strings = new HashMap<>();
  private final Map<String, Boolean> booleans = new HashMap<>();

  private SecretBody() {}

  /**
   * Reads the body, which must be {@code application/json} and hold only {@code allowed}
   * properties.
   *
   * @throws ApiException 400 {@code INVALID_REQUEST}
   */
  static SecretBody read(Context ctx, Set<String> allowed) {
    String type = ctx.contentType();
    if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
      throw invalid();
    }
    long length = ctx.contentLength();
    if (length > MAX_BYTES) {
      throw invalid();
    }
    byte[] bytes = readAtMost(ctx);
    SecretBody body = new SecretBody();
    try {
      if (bytes.length > MAX_BYTES) {
        throw invalid();
      }
      body.parse(bytes, allowed);
      return body;
    } catch (ApiException e) {
      body.close();
      throw e;
    } catch (Exception e) {
      // Not JSON, or not the shape wanted. The parser's exception can quote the body: dropped.
      body.close();
      throw invalid();
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  /**
   * The body, read straight from the request and never more than one byte past {@link #MAX_BYTES}
   * (which the caller then refuses), so a body sent without a length is not buffered whole first.
   */
  private static byte[] readAtMost(Context ctx) {
    try {
      InputStream in = ctx.req().getInputStream();
      return in.readNBytes(MAX_BYTES + 1);
    } catch (IOException | RuntimeException e) {
      // The connection failed, or the server would not read the body: nothing about it is told.
      throw invalid();
    }
  }

  private void parse(byte[] bytes, Set<String> allowed) throws Exception {
    try (JsonParser p = JSON.createParser(bytes)) {
      if (p.nextToken() != JsonToken.START_OBJECT) {
        throw invalid();
      }
      for (JsonToken t = p.nextToken(); t != JsonToken.END_OBJECT; t = p.nextToken()) {
        if (t != JsonToken.FIELD_NAME) {
          throw invalid();
        }
        String name = p.currentName();
        if (!allowed.contains(name)) {
          throw invalid();
        }
        switch (p.nextToken()) {
          case VALUE_STRING -> {
            char[] text =
                Arrays.copyOfRange(
                    p.getTextCharacters(),
                    p.getTextOffset(),
                    p.getTextOffset() + p.getTextLength());
            strings.put(name, text);
          }
          case VALUE_TRUE -> booleans.put(name, true);
          case VALUE_FALSE -> booleans.put(name, false);
          // A null property is an absent one (the generated web types send optional fields so).
          case VALUE_NULL -> {}
          case null, default -> throw invalid();
        }
      }
      if (p.nextToken() != null) {
        throw invalid();
      }
    }
  }

  /** The string property, or null when absent. The array is this body's: zeroed by close. */
  char[] string(String field) {
    return strings.get(field);
  }

  /** A string property that must be present and not empty. */
  char[] requiredString(String field) {
    char[] v = strings.get(field);
    if (v == null || v.length == 0) {
      throw invalid();
    }
    return v;
  }

  /** The boolean property, or null when absent. */
  Boolean bool(String field) {
    return booleans.get(field);
  }

  /** Whether {@code field} is present, of either kind. */
  boolean has(String field) {
    return strings.containsKey(field) || booleans.containsKey(field);
  }

  /** Zeroes every string read. */
  @Override
  public void close() {
    for (char[] v : strings.values()) {
      Arrays.fill(v, '\0');
    }
    strings.clear();
  }

  static ApiException invalid() {
    return new ApiException(400, ErrorCode.INVALID_REQUEST, Map.of());
  }
}

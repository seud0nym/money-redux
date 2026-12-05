package io.github.seud0nym.moneyredux.server;

import java.util.Map;

/** The JSON body of every error response: {@code {"code": "...", "params": {...}}}. */
public record ErrorBody(String code, Map<String, String> params) {

  public static ErrorBody of(ErrorCode code) {
    return new ErrorBody(code.name(), Map.of());
  }
}

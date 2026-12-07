package io.github.seud0nym.moneyredux.server;

import io.javalin.http.Context;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a {@link TxnInput} from a request body, field by field, so that every problem is a {@code
 * BAD_REQUEST} naming the field (such as {@code splits[1].amountCents}) and never echoes a value.
 * Amounts must be JSON integers within a long: {@code 1.5}, {@code 1.0} and {@code "150"} are
 * refused rather than rounded or converted. An unknown property is refused too, so a misspelt field
 * cannot be dropped silently; the error names the object holding it, not the property.
 */
final class TxnInputParser {

  static final int MAX_SPLITS = 1000;

  static final String CLEARED_DEFAULT = "uncleared";
  static final Set<String> CLEARED_STATES = Set.of("uncleared", "cleared", "reconciled");

  private static final Set<String> TXN_FIELDS =
      Set.of(
          "postedOn",
          "number",
          "payeeUid",
          "memo",
          "amountCents",
          "clearedState",
          "voided",
          "splits");
  private static final Set<String> SPLIT_FIELDS =
      Set.of(
          "uid", "amountCents", "categoryUid", "memo", "transferAccountUid", "transferAmountCents");

  private TxnInputParser() {}

  /**
   * The request's body as a {@link TxnInput}, with {@code clearedState} and {@code voided}
   * defaulted. Checks shape only; references and sums are checked against the book when writing.
   */
  static TxnInput parse(Context ctx) {
    // Only JSON: a cross-site HTML form can post text/plain or form data without a CORS preflight,
    // but not application/json.
    String type = ctx.contentType();
    if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
      throw new ApiException(415, ErrorCode.UNSUPPORTED_MEDIA_TYPE, Map.of());
    }
    Object body;
    try {
      body = ctx.bodyAsClass(Object.class);
    } catch (Exception e) {
      // Not JSON. The parser's exception can quote the body, so nothing of it is kept.
      throw badRequest("body");
    }
    return parse(body);
  }

  static TxnInput parse(Object body) {
    Map<?, ?> m = object(body, "body");
    known(m, TXN_FIELDS, "body");
    String postedOn = requiredString(m, "postedOn", "postedOn");
    if (!RegisterHandler.isDate(postedOn)) {
      throw badRequest("postedOn");
    }
    String clearedState = optionalString(m, "clearedState", "clearedState");
    if (clearedState == null) {
      clearedState = CLEARED_DEFAULT;
    } else if (!CLEARED_STATES.contains(clearedState)) {
      throw badRequest("clearedState");
    }
    Object voided = m.get("voided");
    if (voided != null && !(voided instanceof Boolean)) {
      throw badRequest("voided");
    }
    Object rawSplits = m.get("splits");
    if (!(rawSplits instanceof List<?> list) || list.isEmpty() || list.size() > MAX_SPLITS) {
      throw badRequest("splits");
    }
    List<TxnSplitInput> splits = new ArrayList<>(list.size());
    for (int i = 0; i < list.size(); i++) {
      splits.add(split(list.get(i), "splits[" + i + "]"));
    }
    return new TxnInput(
        postedOn,
        optionalString(m, "number", "number"),
        optionalString(m, "payeeUid", "payeeUid"),
        optionalString(m, "memo", "memo"),
        requiredLong(m, "amountCents", "amountCents"),
        clearedState,
        Boolean.TRUE.equals(voided),
        List.copyOf(splits));
  }

  private static TxnSplitInput split(Object raw, String at) {
    Map<?, ?> m = object(raw, at);
    known(m, SPLIT_FIELDS, at);
    Object transferAmount = m.get("transferAmountCents");
    return new TxnSplitInput(
        optionalString(m, "uid", at + ".uid"),
        requiredLong(m, "amountCents", at + ".amountCents"),
        optionalString(m, "categoryUid", at + ".categoryUid"),
        optionalString(m, "memo", at + ".memo"),
        optionalString(m, "transferAccountUid", at + ".transferAccountUid"),
        transferAmount == null ? null : integer(transferAmount, at + ".transferAmountCents"));
  }

  private static Map<?, ?> object(Object raw, String field) {
    if (raw instanceof Map<?, ?> m) {
      return m;
    }
    throw badRequest(field);
  }

  private static void known(Map<?, ?> m, Set<String> allowed, String field) {
    for (Object key : m.keySet()) {
      if (!allowed.contains(key)) {
        throw badRequest(field);
      }
    }
  }

  private static String requiredString(Map<?, ?> m, String key, String field) {
    String v = optionalString(m, key, field);
    if (v == null) {
      throw badRequest(field);
    }
    return v;
  }

  private static String optionalString(Map<?, ?> m, String key, String field) {
    Object v = m.get(key);
    if (v == null || v instanceof String) {
      return (String) v;
    }
    throw badRequest(field);
  }

  private static long requiredLong(Map<?, ?> m, String key, String field) {
    Object v = m.get(key);
    if (v == null) {
      throw badRequest(field);
    }
    return integer(v, field);
  }

  /** A JSON integer within a long: Jackson reads integers as Integer, Long or BigInteger. */
  private static long integer(Object v, String field) {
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

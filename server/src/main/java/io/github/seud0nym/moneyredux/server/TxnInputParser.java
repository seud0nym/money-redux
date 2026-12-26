package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.http.Context;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The shape of a transaction request body, read with {@link RequestBody}. */
final class TxnInputParser {

  static final int MAX_SPLITS = 1000;

  /** Far more classifications than a book has; one can be given only once. */
  static final int MAX_CLASSIFICATIONS = 100;

  static final Set<String> CLEARED_STATES =
      Set.of(TxnStore.UNCLEARED, TxnStore.CLEARED, TxnStore.RECONCILED);

  private static final Set<String> TXN_FIELDS =
      Set.of(
          "uid",
          "postedOn",
          "number",
          "payeeUid",
          "newPayeeName",
          "memo",
          "amountCents",
          "currencyCode",
          "clearedState",
          "voided",
          "classifications",
          "splits");
  private static final Set<String> SPLIT_FIELDS =
      Set.of(
          "uid",
          "amountCents",
          "categoryUid",
          "memo",
          "transferAccountUid",
          "transferAmountCents",
          "transferCurrencyCode",
          "classifications");
  private static final Set<String> CLASSIFICATION_FIELDS = Set.of("classificationUid", "valueUid");

  private TxnInputParser() {}

  /**
   * The request's body as a {@link TxnInput}, with {@code voided} defaulted. Checks shape only;
   * references and sums are checked against the book when writing. A {@code uid} is allowed only
   * when {@code create}, and must be a lowercase UUIDv7. A new transaction cannot be {@code
   * reconciled}: only finishing a statement makes one so.
   */
  static TxnInput parse(Context ctx, boolean create) {
    RequestBody body = RequestBody.read(ctx, TXN_FIELDS);
    String uid = body.optionalString("uid");
    if (uid != null && (!create || !Uid.isValid(uid))) {
      throw badRequest("uid");
    }
    String postedOn = body.requiredDate("postedOn");
    String clearedState = body.optionalString("clearedState");
    if (clearedState != null
        && (!CLEARED_STATES.contains(clearedState)
            || (create && TxnStore.RECONCILED.equals(clearedState)))) {
      throw badRequest("clearedState");
    }
    String payeeUid = body.optionalString("payeeUid");
    String newPayeeName = body.optionalString("newPayeeName");
    if (newPayeeName != null) {
      if (payeeUid != null) {
        throw badRequest("newPayeeName");
      }
      newPayeeName = Lists.name(newPayeeName, "newPayeeName");
    }
    Boolean voided = body.optionalBoolean("voided");
    List<TxnSplitInput> splits = new ArrayList<>();
    for (RequestBody s : body.objectList("splits", SPLIT_FIELDS, MAX_SPLITS)) {
      splits.add(
          new TxnSplitInput(
              s.optionalString("uid"),
              s.requiredLong("amountCents"),
              s.optionalString("categoryUid"),
              s.optionalString("memo"),
              s.optionalString("transferAccountUid"),
              s.optionalLong("transferAmountCents"),
              s.optionalString("transferCurrencyCode"),
              classifications(s)));
    }
    return new TxnInput(
        uid,
        postedOn,
        body.optionalString("number"),
        payeeUid,
        newPayeeName,
        body.optionalString("memo"),
        body.requiredLong("amountCents"),
        body.requiredString("currencyCode"),
        clearedState,
        Boolean.TRUE.equals(voided),
        classifications(body),
        List.copyOf(splits));
  }

  private static List<AssignedClassificationInput> classifications(RequestBody on) {
    List<RequestBody> given =
        on.optionalObjects("classifications", CLASSIFICATION_FIELDS, MAX_CLASSIFICATIONS);
    return given == null
        ? null
        : given.stream()
            .map(
                c ->
                    new AssignedClassificationInput(
                        c.requiredString("classificationUid"), c.requiredString("valueUid")))
            .toList();
  }

  static ApiException badRequest(String field) {
    return RequestBody.badRequest(field);
  }
}

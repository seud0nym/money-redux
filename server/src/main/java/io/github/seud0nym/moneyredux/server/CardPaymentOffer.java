package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT;

import io.javalin.openapi.OpenApiNullable;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.Map;
import org.jooq.DSLContext;

/**
 * {@code GET /api/statements/{uid}/payment}: what to offer to pay after a credit card's statement
 * is finished (docs/schema-design.md, D22). A card paid in full owes the closing balance, less what
 * was credited to it since the statement date, as its bill counts it (D20). Any other owes the
 * statement's minimum payment, less the payments since; with none entered, the user says.
 *
 * @param amountCents what is left to pay, never below zero; null when the user has to say
 * @param paidCents what was taken off: credited or paid since the statement date
 * @param bill the next occurrence of the schedule that pays the card, or null when none does
 */
public record CardPaymentOffer(
    @OpenApiNullable Long amountCents, long paidCents, @OpenApiNullable Bill bill) {

  static CardPaymentOffer of(DSLContext dsl, String statementUid, LocalDate today) {
    var found =
        dsl.select(
                ACCOUNT.ID,
                ACCOUNT.PAYMENT_RULE,
                ACCOUNT.CLOSED_ON,
                STATEMENT.STATEMENT_ON,
                STATEMENT.CLOSING_BALANCE_CENTS,
                STATEMENT.MINIMUM_PAYMENT_CENTS)
            .from(STATEMENT)
            .join(ACCOUNT)
            .on(ACCOUNT.ID.eq(STATEMENT.ACCOUNT_ID))
            .where(STATEMENT.UID.eq(statementUid))
            .and(STATEMENT.STATUS.eq("done"))
            .and(ACCOUNT.KIND.eq("credit_card"))
            .fetchOne();
    if (found == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    long card = found.get(ACCOUNT.ID);
    LocalDate statementOn = LocalDate.parse(found.get(STATEMENT.STATEMENT_ON));
    boolean inFull =
        found.get(ACCOUNT.CLOSED_ON) == null
            && ScheduleStore.STATEMENT_BALANCE.equals(found.get(ACCOUNT.PAYMENT_RULE));
    Long minimum = found.get(STATEMENT.MINIMUM_PAYMENT_CENTS);

    BigInteger due = null;
    BigInteger paid = BigInteger.ZERO;
    if (inFull) {
      // Owed is negative in the ledger.
      due = BigInteger.valueOf(found.get(STATEMENT.CLOSING_BALANCE_CENTS)).negate();
      for (var m : ScheduleStore.booked(dsl).from(card, statementOn.plusDays(1))) {
        if (m.amountCents() > 0) {
          paid = paid.add(BigInteger.valueOf(m.amountCents()));
        }
      }
    } else if (minimum != null) {
      due = BigInteger.valueOf(minimum);
      paid = ScheduleStore.paidSince(dsl, card, statementOn);
    }
    Long amount = due == null ? null : due.subtract(paid).max(BigInteger.ZERO).longValueExact();
    return new CardPaymentOffer(
        amount, paid.longValueExact(), BillsHandler.cardBill(dsl, card, today));
  }
}

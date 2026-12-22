package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Flyway V9: a card's statement day and payment rule (issue #260, D20). */
class SchemaV9Test extends SchemaV1Support {

  private static final String DAY = "update account set statement_day = ? where id = ?";
  private static final String RULE = "update account set payment_rule = ? where id = ?";

  private long card() throws Exception {
    return account("CANARY_CARD", "credit_card");
  }

  @Test
  void aNewAccountHasNeitherColumnSet() throws Exception {
    long a = card();
    assertEquals(
        1,
        count(
            "select count(*) from account where id = ? and statement_day is null"
                + " and payment_rule is null",
            a));
  }

  @Test
  void theStatementDayIsOneToThirtyOneOrMinusOne() throws Exception {
    long a = card();
    for (int day : new int[] {1, 28, 31, -1}) {
      exec(DAY, day, a);
      assertEquals(day, scalarLong("select statement_day from account where id = ?", a));
    }
    for (Object bad : new Object[] {0, 32, -2, "CANARY_DAY", 1.5}) {
      assertRejected(DAY, bad, a);
    }
    exec(DAY, null, a);
  }

  @Test
  void onlyACardHasAStatementDayOrAPaymentRule() throws Exception {
    for (String kind : List.of("bank", "cash", "asset", "liability", "loan", "investment")) {
      long a = account("CANARY_" + kind, kind);
      assertRejected(DAY, 5, a);
      assertRejected(RULE, "statement_balance", a);
      assertRejected(
          "update account set statement_day = 5, payment_rule = 'statement_balance' where id = ?",
          a);
    }
  }

  @Test
  void theRuleIsStatementBalanceOrTheReservedMinimum() throws Exception {
    long a = card();
    exec(DAY, 5, a);
    for (String rule : List.of("statement_balance", "minimum")) {
      exec(RULE, rule, a);
    }
    for (String bad : List.of("", "Statement_Balance", "CANARY_RULE")) {
      assertRejected(RULE, bad, a);
    }
    exec(RULE, null, a);
  }

  @Test
  void aRuleNeedsAStatementDay() throws Exception {
    long a = card();
    assertRejected(RULE, "statement_balance", a);
    assertRejected(RULE, "minimum", a);
    exec(DAY, -1, a);
    exec(RULE, "statement_balance", a);
    assertRejected(DAY, null, a);
  }
}

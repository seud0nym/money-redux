package io.github.seud0nym.moneyredux.server.imports;

import java.nio.file.Path;

/**
 * Test helper for tests outside this package: builds a minimal valid synthetic staging file. Canary
 * data only.
 */
public final class StagingSamples {

  private StagingSamples() {}

  /**
   * One institution, one bank account, one category, one payee and one transaction, written to
   * {@code dir/fileName}. Returns the finished file's path.
   */
  public static Path minimal(Path dir, String fileName) {
    return one(dir, fileName).path();
  }

  /** {@link #minimal} and a second bank account, CANARY_ACCT_TWO, with nothing in it. */
  public static Path withEmptyAccount(Path dir, String fileName) {
    return one(dir, fileName).account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0).path();
  }

  private static StagingFixture one(Path dir, String fileName) {
    return StagingFixture.create(dir, fileName)
        .institution(401, "CANARY_INSTITUTION_ONE", null, false)
        .account(101, "CANARY_ACCT_ONE", "bank", "2024-01-01", 5000)
        .category(301, null, "CANARY_CAT_ONE", "expense")
        .payee(201, "CANARY_PAYEE_ONE", null, false)
        .txn(1001, 101, "2024-01-31", -2500)
        .split(1001, 0, 301L, -2500, "CANARY_MEMO_ONE");
  }
}

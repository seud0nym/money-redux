package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.seud0nym.moneyredux.server.book.Uid;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What an import service keeps of a run while its book is closed, and gives the next one. */
class ImportOutcomeTest {

  private static final String ACCOUNT_NAME = "CANARY_APP_ACCOUNT";
  private static final Extractor NONE =
      (money, password, fullAccountNumbers, work) -> {
        throw new IllegalStateException("nothing is extracted here");
      };

  @TempDir Path tmp;

  @Test
  void aServiceThatRanNothingHasNothingToKeep() {
    try (BookFixture bk = BookFixture.create(tmp, true);
        ImportService service = service(bk)) {
      assertNull(service.outcome());
    }
  }

  @Test
  void accountNamesAreNotKeptButReadFromTheBookAgain() {
    try (BookFixture bk = BookFixture.create(tmp, true)) {
      appAccount(bk, ACCOUNT_NAME);
      ImportStatus done =
          ImportStatus.done(
              7, new ImportResult(1, Map.of(), Map.of(), false, List.of(ACCOUNT_NAME)), false);
      for (ImportStatus ended : List.of(done, refused(ACCOUNT_NAME))) {
        assertKeptAndRestored(bk, ended);
      }
    }
  }

  @Test
  void anAccountARefusedImportWouldHaveAdoptedIsNotNamedAfterwards() {
    try (BookFixture bk = BookFixture.create(tmp, true)) {
      // The run took this one for a Money account, then was refused: undone, it is made here again.
      appAccount(bk, "CANARY_ADOPTED_ACCOUNT");
      appAccount(bk, ACCOUNT_NAME);
      assertKeptAndRestored(bk, refused(ACCOUNT_NAME));
    }
  }

  private void assertKeptAndRestored(BookFixture bk, ImportStatus ended) {
    ImportService.Outcome kept;
    try (ImportService service = service(bk)) {
      service.publish(ended);
      kept = service.outcome();
    }
    assertEquals(ImportStatus.withAppAccounts(ended, List.of()), kept.status());
    assertFalse(kept.toString().contains("CANARY"), "no name is kept");
    try (ImportService next = service(bk)) {
      next.restore(kept);
      assertEquals(ended, next.status());
    }
  }

  private static ImportStatus refused(String account) {
    return ImportStatus.failed(
        8, new ImportException(new AppRemoval(2, Map.of("txn", 2L), 0, List.of(account))));
  }

  private static void appAccount(BookFixture bk, String name) {
    bk.dsl()
        .insertInto(ACCOUNT)
        .set(ACCOUNT.UID, Uid.next())
        .set(ACCOUNT.NAME, name)
        .set(ACCOUNT.KIND, "bank")
        .set(ACCOUNT.CURRENCY_CODE, "AUD")
        .set(ACCOUNT.OPENED_ON, "2024-01-01")
        .set(ACCOUNT.INCLUDE_IN_FORECAST, 1L)
        .execute();
  }

  private ImportService service(BookFixture bk) {
    return new ImportService(bk.book, NONE, tmp.resolve("import-temp"), bk.log);
  }
}

package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
      bk.dsl()
          .insertInto(ACCOUNT)
          .set(ACCOUNT.UID, Uid.next())
          .set(ACCOUNT.NAME, ACCOUNT_NAME)
          .set(ACCOUNT.KIND, "bank")
          .set(ACCOUNT.CURRENCY_CODE, "AUD")
          .set(ACCOUNT.OPENED_ON, "2024-01-01")
          .set(ACCOUNT.INCLUDE_IN_FORECAST, 1L)
          .execute();
      ImportStatus done =
          ImportStatus.done(
              7, new ImportResult(1, Map.of(), Map.of(), false, List.of(ACCOUNT_NAME)), false);
      ImportStatus refused =
          ImportStatus.failed(
              8,
              new ImportException(new AppRemoval(2, Map.of("txn", 2L), 0, List.of(ACCOUNT_NAME))));
      for (ImportStatus ended : List.of(done, refused)) {
        ImportService.Outcome kept = keptOf(bk, new ImportService.Outcome(ended, false));
        assertEquals(ImportStatus.withAppAccounts(ended, List.of()), kept.status());
        assertEquals(true, kept.namedAccounts());
        try (ImportService next = service(bk)) {
          next.restore(kept);
          assertEquals(ended, next.status());
        }
      }
    }
  }

  /** What a service reporting {@code ended} keeps. */
  private ImportService.Outcome keptOf(BookFixture bk, ImportService.Outcome ended) {
    try (ImportService service = service(bk)) {
      service.restore(ended);
      return service.outcome();
    }
  }

  private ImportService service(BookFixture bk) {
    return new ImportService(bk.book, NONE, tmp.resolve("import-temp"), bk.log);
  }
}

package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Seed;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.jooq.DSLContext;

/**
 * Test helper: a new book with currencies, account groups and (unless asked not to) the {@code
 * book} row, since book creation is a later issue (#56). The log is captured.
 */
final class BookFixture implements AutoCloseable {

  final Book book;
  final Log log;

  /** Account kind to account_group.id, as {@code Seed.accountGroups} returned it (mutable copy). */
  final Map<String, Long> groups;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  private BookFixture(Path dir, boolean withBookRow) {
    log = Log.consoleOnly(new PrintStream(out, true, StandardCharsets.UTF_8));
    book = Book.create(dir.resolve("book.db"), log);
    Seed.currencies(book.dsl());
    groups = new HashMap<>(Seed.accountGroups(book.dsl(), "en"));
    if (withBookRow) {
      book.dsl()
          .insertInto(BOOK)
          .set(BOOK.ID, 1L)
          .set(BOOK.UID, Uid.next())
          .set(BOOK.NAME, "CANARY_BOOK")
          .set(BOOK.BASE_CURRENCY_CODE, "AUD")
          .execute();
    }
  }

  static BookFixture create(Path dir, boolean withBookRow) {
    return new BookFixture(dir, withBookRow);
  }

  DSLContext dsl() {
    return book.dsl();
  }

  /** Everything logged so far. */
  String logged() {
    return out.toString(StandardCharsets.UTF_8);
  }

  @Override
  public void close() {
    book.close();
  }
}

package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** The committed synthetic sample, imported into a book, for tests that compare it with Money. */
final class SampleBook {

  /** Where the sample and the reports that Money made from it are. */
  static final Path SAMPLES = Path.of("../importer/mny/src/test/resources/synthetic");

  private SampleBook() {}

  /** Imports the sample into a new book under {@code dir}. The caller closes it. */
  static Book create(Path dir) throws Exception {
    Path out = Files.createDirectories(dir.resolve("out"));
    PrintStream quiet = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    int exit =
        io.github.seud0nym.moneyredux.importer.mny.Main.run(
            new String[] {
              "extract",
              "--money",
              SAMPLES.resolve("sample.mny").toString(),
              "--out",
              out.toString(),
              "--logs",
              dir.resolve("logs").toString(),
              "--private",
              dir.resolve("private").toString()
            },
            Map.of(),
            quiet);
    assertEquals(0, exit);

    Log log = Log.consoleOnly(quiet);
    Book book = Book.create(dir.resolve("book.db"), log);
    try {
      BookSetup.forMoneyImport(book.dsl(), "en");
      book.dsl()
          .insertInto(BOOK)
          .set(BOOK.ID, 1L)
          .set(BOOK.UID, Uid.next())
          .set(BOOK.NAME, "CANARY_BOOK")
          .set(BOOK.BASE_CURRENCY_CODE, "AUD")
          .execute();
      MnyImport.run(book, out.resolve("staging.sqlite"), log);
    } catch (Exception | Error e) {
      book.close();
      throw e;
    }
    return book;
  }
}

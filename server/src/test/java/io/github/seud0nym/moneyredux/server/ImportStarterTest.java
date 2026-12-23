package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The service the running app is given: server mode builds it as {@code Main} does. */
class ImportStarterTest {

  @TempDir Path tmp;

  @Test
  void refusesABookFileInsideTheTempFolderBeforeAnythingIsDeleted() throws Exception {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Path data = Files.createDirectory(tmp.resolve("data"));
    Path inside = Path.of(ImportStarter.TEMP_DIR, "book.sqlite");
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            data,
            true,
            data.resolve("logs"),
            data.resolve(inside),
            Duration.ofSeconds(15));
    Path book =
        Files.createDirectories(data.resolve(ImportStarter.TEMP_DIR)).resolve("book.sqlite");
    Files.writeString(book, "CANARY_BOOK_CONTENT");
    Book b = Book.create(tmp.resolve("other.sqlite"), log);
    try {
      assertThrows(IllegalStateException.class, () -> ImportStarter.open(c, b, log));
      assertTrue(Files.exists(book), "the book file is left alone");
    } finally {
      b.close();
    }
  }

  @Test
  void refusesABookPathThatCleanupWouldDeleteEvenWhenItsTargetIsOutside() throws Exception {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Path data = Files.createDirectory(tmp.resolve("data"));
    Path outside = Files.createDirectory(tmp.resolve("outside"));
    Path target = outside.resolve("actual.sqlite");
    Files.writeString(target, "CANARY_BOOK_CONTENT");
    Path temp = Files.createDirectories(data.resolve(ImportStarter.TEMP_DIR));
    Path linkedFile = temp.resolve("book.sqlite");
    Path linkedDir = temp.resolve("sub");
    try {
      Files.createSymbolicLink(linkedFile, target);
      Files.createSymbolicLink(linkedDir, outside);
    } catch (UnsupportedOperationException | java.io.IOException e) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "no symbolic links here");
    }
    Book b = Book.create(tmp.resolve("other.sqlite"), log);
    try {
      for (Path configured : new Path[] {linkedFile, linkedDir.resolve("actual.sqlite")}) {
        Config c =
            new Config(
                Mode.SERVER,
                "127.0.0.1",
                0,
                data,
                true,
                data.resolve("logs"),
                configured,
                Duration.ofSeconds(15));
        assertThrows(IllegalStateException.class, () -> ImportStarter.open(c, b, log));
      }
      assertTrue(Files.isSymbolicLink(linkedFile), "the link is left alone");
      assertTrue(Files.exists(target));
    } finally {
      b.close();
    }
  }

  @Test
  void acceptsABookOutsideTheRealTempFolderWhenDotDotFollowsALink() throws Exception {
    // POSIX only: Windows resolves "link\.." lexically, so there the path is simply "base\data".
    org.junit.jupiter.api.Assumptions.assumeFalse(
        System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win"),
        "'..' after a link is resolved lexically on Windows");
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Path base = Files.createDirectory(tmp.resolve("base"));
    Path sub = Files.createDirectories(tmp.resolve("mnt").resolve("sub"));
    Path link = base.resolve("link");
    try {
      Files.createSymbolicLink(link, sub);
    } catch (UnsupportedOperationException | java.io.IOException e) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "no symbolic links here");
    }
    // "base/link/../data" is "mnt/data", while its normalized form is "base/data".
    Path data = Files.createDirectories(tmp.resolve("mnt").resolve("data"));
    Path viaLink = link.resolve("..").resolve("data");
    Path otherBook =
        Files.createDirectories(base.resolve("data").resolve(ImportStarter.TEMP_DIR))
            .resolve("book.sqlite");
    Files.writeString(otherBook, "CANARY_BOOK_CONTENT");
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            viaLink,
            true,
            data.resolve("logs"),
            otherBook,
            Duration.ofSeconds(15));
    Book b = Book.create(tmp.resolve("other.sqlite"), log);
    try (ImportService imports = ImportStarter.open(c, b, log)) {
      assertEquals(data.resolve(ImportStarter.TEMP_DIR).toRealPath(), imports.tempRoot());
      assertTrue(Files.exists(otherBook), "the other folder is left alone");
    } finally {
      b.close();
    }
  }

  @Test
  void refusesABookFileThatIsALinkIntoTheTempFolder() throws Exception {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Path data = Files.createDirectory(tmp.resolve("data"));
    Path actual =
        Files.createDirectories(data.resolve(ImportStarter.TEMP_DIR)).resolve("actual.sqlite");
    Files.writeString(actual, "CANARY_BOOK_CONTENT");
    Path link = data.resolve("book-link.sqlite");
    try {
      Files.createSymbolicLink(link, actual);
    } catch (UnsupportedOperationException | java.io.IOException e) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "no symbolic links here");
    }
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            data,
            true,
            data.resolve("logs"),
            link,
            Duration.ofSeconds(15));
    Book b = Book.create(tmp.resolve("other.sqlite"), log);
    try {
      assertThrows(IllegalStateException.class, () -> ImportStarter.open(c, b, log));
      assertTrue(Files.exists(actual), "the book file is left alone");
    } finally {
      b.close();
    }
  }

  @Test
  void refusesATempFolderThatIsALinkToTheBooksFolder() throws Exception {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Path data = Files.createDirectory(tmp.resolve("data"));
    Path elsewhere = Files.createDirectory(tmp.resolve("elsewhere"));
    Path book = elsewhere.resolve("book.sqlite");
    Files.writeString(book, "CANARY_BOOK_CONTENT");
    try {
      Files.createSymbolicLink(data.resolve(ImportStarter.TEMP_DIR), elsewhere);
    } catch (UnsupportedOperationException | java.io.IOException e) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "no symbolic links here");
    }
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            data,
            true,
            data.resolve("logs"),
            book,
            Duration.ofSeconds(15));
    Book b = Book.create(tmp.resolve("other.sqlite"), log);
    try {
      assertThrows(IllegalStateException.class, () -> ImportStarter.open(c, b, log));
      assertTrue(Files.exists(book), "the book file is left alone");
    } finally {
      b.close();
    }
  }

  @Test
  void serverModeRegistersTheImportRoutesAndKeepsItsFolderUnderTheDataFolder() throws Exception {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Path data = Files.createDirectory(tmp.resolve("data"));
    Config c =
        new Config(
            Mode.SERVER, "127.0.0.1", 0, data, true, data.resolve("logs"), Duration.ofSeconds(15));
    Book book = Book.create(data.resolve("book.sqlite"), log);
    WindowTracker tracker = WindowTracker.counting();
    try (ImportService imports = ImportStarter.open(c, book, log)) {
      Javalin app =
          SignedInServer.create(c, log, tracker, null, book, Clock.systemUTC(), imports, null);
      app.start(c.host(), c.port());
      try {
        assertEquals(data.resolve(ImportStarter.TEMP_DIR).toRealPath(), imports.tempRoot());
        assertTrue(Files.isDirectory(imports.spoolDir()));
        URI uri = URI.create("http://127.0.0.1:" + app.port() + "/api/import");
        HttpResponse<String> r =
            HttpClient.newHttpClient()
                .send(
                    HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
      } finally {
        app.stop();
        tracker.close();
      }
    } finally {
      book.close();
    }
  }
}

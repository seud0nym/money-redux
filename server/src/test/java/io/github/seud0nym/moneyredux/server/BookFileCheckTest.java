package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.seud0nym.moneyredux.server.standalone.InstanceLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BookFileCheckTest {

  @TempDir Path dir;
  private Path data;

  @BeforeEach
  void makeDataFolder() throws Exception {
    data = Files.createDirectory(dir.resolve("data"));
  }

  private void check(Path book) throws Exception {
    BookFileCheck.check(
        Config.load(
            new String[] {"--data-dir=" + data, "--book-file=" + book},
            Map.of(),
            dir,
            "Linux",
            dir));
  }

  private void assertRefused(Path book) {
    ConfigException e = assertThrows(ConfigException.class, () -> check(book));
    assertEquals(ConfigException.Reason.BOOK_FILE_RESERVED, e.reason());
    assertEquals(ConfigKey.BOOK_FILE, e.key());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "money-redux.lock",
        "sign-in.json",
        "sign-in.json.tmp",
        "sign-in-code.txt",
        "books.json",
        "books.json.tmp",
        "books",
        "Money-Redux.LOCK",
        "Books.JSON"
      })
  void aBookAtThePathOfAnOwnFileIsRefusedWhetherOrNotItExists(String name) throws Exception {
    Path book = data.resolve(name);
    assertRefused(book);
    assertRefused(data.resolve("..").resolve("data").resolve(name));
    Files.writeString(book, "CANARY_BOOK");
    assertRefused(book);
    assertEquals("CANARY_BOOK", Files.readString(book));
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void theSameFileByAnotherPathIsRefused() throws Exception {
    Path lock = Files.writeString(data.resolve(InstanceLock.FILE_NAME), "CANARY_BOOK");
    assertRefused(Files.createSymbolicLink(dir.resolve("linked.sqlite"), lock));
    assertRefused(Files.createLink(dir.resolve("hard.sqlite"), lock));
    Path linkedFolder = Files.createSymbolicLink(dir.resolve("linked-data"), data);
    assertRefused(linkedFolder.resolve(SignIn.CODE_FILE));
  }

  @Test
  void otherBooksAreAccepted() throws Exception {
    Files.writeString(data.resolve(InstanceLock.FILE_NAME), "");
    for (Path book :
        List.of(
            data.resolve("book.sqlite"),
            dir.resolve("missing").resolve("book.sqlite"),
            dir.resolve(InstanceLock.FILE_NAME))) {
      assertDoesNotThrow(() -> check(book));
    }
  }
}

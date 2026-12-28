package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What goes with a book when it is deleted (issue #615). Synthetic files, canary contents. */
class BookFilesTest {

  private static final String STAMP = "20261228T010203004Z";
  private static final String EARLIER = "20261227T010203004Z";
  private static final String CONTENT = "CANARY_CONTENT_615";

  private static final List<String> OWN =
      List.of(
          "",
          "-wal",
          "-shm",
          ".keys",
          ".keys.unsaved",
          ".kept.tmp.not",
          ".rekey",
          ".rekey-ids",
          ".replaced-" + STAMP,
          ".replaced-" + STAMP + "-wal",
          ".replaced-" + STAMP + ".keys");

  @TempDir Path tmp;

  private Path book() {
    return tmp.resolve("money.sqlite");
  }

  private Path beside(String suffix) {
    return tmp.resolve("money.sqlite" + suffix);
  }

  private void put(List<String> suffixes) throws IOException {
    for (String suffix : suffixes) {
      Files.writeString(beside(suffix), CONTENT + suffix);
    }
  }

  private List<String> left() throws IOException {
    try (Stream<Path> files = Files.list(tmp)) {
      return files.map(p -> p.getFileName().toString()).sorted().toList();
    }
  }

  /** As a crash: nothing catches it. */
  private static final class Stopped extends Error {
    private static final long serialVersionUID = 1L;
  }

  @Test
  void aDeletionStoppedAfterAnyFileGoesOnWithTheBookGoneFirst() throws Exception {
    List<String> own = OWN.stream().filter(s -> !s.endsWith(".not")).toList();
    for (int stopAfter = 1; stopAfter <= own.size(); stopAfter++) {
      put(OWN);
      int[] deleted = {0};
      int last = stopAfter;

      assertThrows(
          Stopped.class,
          () ->
              BookFiles.delete(
                  book(),
                  List.of(),
                  file -> {
                    Files.delete(file);
                    if (++deleted[0] == last) {
                      throw new Stopped();
                    }
                  }));

      assertFalse(Files.exists(book()), "the book goes first");
      assertEquals(OWN.size() - stopAfter, left().size());

      BookFiles.delete(book(), List.of());

      assertEquals(List.of("money.sqlite.kept.tmp.not"), left());
    }
  }

  @Test
  void whatAnInterruptedRestoreLeftOfABookSetAsideStaysWithIt() throws Exception {
    // The book was renamed, to be kept for good, but not yet its log and its key file.
    put(List.of("", ".set-aside-" + EARLIER));
    put(List.of(".replaced-" + EARLIER + "-wal", ".replaced-" + EARLIER + ".keys"));
    assertEquals(1, BookFiles.countSetAside(book()));

    BookFiles.delete(book(), List.of());

    assertEquals(
        List.of(
            "money.sqlite.set-aside-" + EARLIER,
            "money.sqlite.set-aside-" + EARLIER + "-wal",
            "money.sqlite.set-aside-" + EARLIER + ".keys"),
        left());
  }

  @Test
  void theBookItselfUnderTheNameOfOneSetAsideGoesToo() throws Exception {
    put(List.of("", ".set-aside-" + STAMP + "-wal", ".set-aside-" + STAMP + ".keys"));
    Files.createLink(beside(".set-aside-" + STAMP), book());
    assertEquals(0, BookFiles.countSetAside(book()));

    BookFiles.delete(book(), List.of());

    assertEquals(List.of(), left());
  }

  @Test
  void aBookWithALongerNameKeepsItsFilesAndOneWithAShorterNameDoesNotStopTheDeletion()
      throws Exception {
    Path replaced = beside(".replaced-" + STAMP);
    put(List.of("", "-wal", ".replaced-" + STAMP, ".replaced-" + STAMP + ".keys"));

    BookFiles.delete(book(), List.of(replaced, tmp.resolve("elsewhere").resolve("x.sqlite")));

    assertEquals(
        List.of("money.sqlite.replaced-" + STAMP, "money.sqlite.replaced-" + STAMP + ".keys"),
        left());
    put(List.of(""));

    BookFiles.delete(replaced, List.of(book()));

    assertEquals(List.of("money.sqlite"), left());
  }

  @Test
  void theBookStaysWhileWhatIsBesideItsSecondNameCannotBeDeleted() throws Exception {
    Path keys = beside(".set-aside-" + STAMP + ".keys");
    put(List.of("", ".keys", ".set-aside-" + STAMP + ".keys"));
    Files.createLink(beside(".set-aside-" + STAMP), book());

    assertThrows(
        IOException.class,
        () ->
            BookFiles.delete(
                book(),
                List.of(),
                file -> {
                  if (file.equals(keys)) {
                    throw new IOException();
                  }
                  Files.delete(file);
                }));

    assertTrue(Files.exists(book()));
    assertTrue(Files.exists(beside(".set-aside-" + STAMP)));

    BookFiles.delete(book(), List.of());

    assertEquals(List.of(), left());
  }

  @Test
  void linksBesideABookSetAsideStayWhereTheyAre() throws Exception {
    Path target = Files.writeString(tmp.resolve("target"), CONTENT);
    put(List.of("", ".set-aside-" + EARLIER));
    Files.createSymbolicLink(beside(".replaced-" + EARLIER + ".keys"), target);
    Files.createLink(beside(".set-aside-" + STAMP), book());
    Files.createSymbolicLink(beside(".set-aside-" + STAMP + ".keys"), target);

    BookFiles.delete(book(), List.of());

    assertEquals(
        List.of(
            "money.sqlite.replaced-" + EARLIER + ".keys",
            "money.sqlite.set-aside-" + EARLIER,
            "money.sqlite.set-aside-" + STAMP + ".keys",
            "target"),
        left());
    assertEquals(CONTENT, Files.readString(target));
  }

  @Test
  void theKeyFileOfAnInterruptedReKeyIsReadWhereItIs() throws Exception {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    byte[] password = "pw".getBytes(StandardCharsets.UTF_8);
    byte[] key = BookUnlock.newDataKey();
    KeyFile.create(key, password).writeFirst(book(), log);
    Files.move(KeyFile.pathFor(book()), Rekey.newKeyFilePathFor(book()));

    // The book has been swapped: the new key file is the one that opens it.
    assertArrayEquals(key, BookFiles.keyFile(book(), log).unwrap(KeyFile.PASSWORD, password));
    assertTrue(BookFiles.needPassword(book(), log));
    assertEquals(List.of("money.sqlite.keys.new"), left());

    // It has not: the copy is still there, and no key file opens the book.
    Files.writeString(book(), CONTENT);
    Files.writeString(Rekey.copyPathFor(book()), CONTENT);
    assertThrows(BookKeyException.class, () -> BookFiles.keyFile(book(), log));
    assertEquals(List.of("money.sqlite", "money.sqlite.keys.new", "money.sqlite.rekey"), left());
  }

  @Test
  void aBookWhoseFolderIsGoneHasNothingToDelete() throws Exception {
    Path gone = tmp.resolve("gone").resolve("book.sqlite");
    BookFiles.delete(gone, List.of());
    assertEquals(0, BookFiles.countSetAside(gone));
  }

  @Test
  void onlyABookThatIsOrMayHaveBeenEncryptedNeedsAPassword() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    Log log = Log.consoleOnly(new PrintStream(out, true, StandardCharsets.UTF_8));
    assertFalse(BookFiles.needPassword(book(), log), "gone, with no key file");
    KeyFile.create(BookUnlock.newDataKey(), "pw".getBytes(StandardCharsets.UTF_8))
        .writeFirst(book(), log);
    assertTrue(BookFiles.needPassword(book(), log), "gone, with its key file");
    Files.writeString(book(), "short");
    assertTrue(BookFiles.needPassword(book(), log), "cut short");
    Files.writeString(book(), CONTENT + " of no size that a book has");
    assertTrue(BookFiles.needPassword(book(), log), "damaged");
    Files.write(book(), new byte[1024]);
    assertTrue(BookFiles.needPassword(book(), log), "encrypted, as far as can be told");
    Files.writeString(book(), "SQLite format 3\0" + CONTENT);
    assertFalse(BookFiles.needPassword(book(), log), "plain");
    Files.writeString(book(), "short");
    Files.writeString(KeyFile.pathFor(book()), CONTENT);
    assertFalse(BookFiles.needPassword(book(), log), "a key file that cannot be read");
    assertFalse(out.toString(StandardCharsets.UTF_8).contains("CANARY"));
  }
}

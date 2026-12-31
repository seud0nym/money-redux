package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The checks on {@code book-key-file} at start. Synthetic data; no path may reach the log. */
class MachineKeyFileTest {

  private static final String CANARY_DIR = "CANARY_KEY_FILE_DIR_6e1a";

  @TempDir Path root;

  private Path data;
  private Path bookFolder;
  private Path outside;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));

  @BeforeEach
  void folders() throws Exception {
    data = Files.createDirectories(root.resolve("data"));
    bookFolder = Files.createDirectories(root.resolve("books"));
    outside = Files.createDirectories(root.resolve(CANARY_DIR));
  }

  private static boolean posix() {
    return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
  }

  private Config config(Path keyFile) {
    return config(data, keyFile);
  }

  private Config config(Path dataDir, Path keyFile) {
    return new Config(
        Mode.SERVER,
        "127.0.0.1",
        0,
        dataDir,
        true,
        data.resolve("logs"),
        bookFolder.resolve("book.sqlite"),
        Duration.ofSeconds(15),
        NetworkAccess.DEFAULT,
        true,
        false,
        false,
        keyFile);
  }

  private Path keyFile(Path dir, String perms) throws Exception {
    Path f = dir.resolve("book.key");
    Files.writeString(f, "CANARY_NOT_A_REAL_KEY\n");
    if (posix()) {
      Files.setPosixFilePermissions(f, PosixFilePermissions.fromString(perms));
    }
    return f;
  }

  private ConfigException refused(Path keyFile) {
    ConfigException e =
        assertThrows(
            ConfigException.class, () -> MachineKeyFile.check(config(keyFile), List.of(), log));
    assertEquals(ConfigKey.BOOK_KEY_FILE, e.key());
    return e;
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  @Test
  void noKeyFileConfiguredIsNotChecked() throws Exception {
    MachineKeyFile.check(config(null), List.of(), log);
    assertEquals("", logged());
  }

  @Test
  void anOwnerOnlyFileOutsideTheDataAndBookFoldersPassesAndLogsNothing() throws Exception {
    assumeTrue(posix());
    MachineKeyFile.check(config(keyFile(outside, "rw-------")), List.of(), log);
    assertEquals("", logged());
  }

  @Test
  void anOwnerReadOnlyFilePassesAndLogsNothing() throws Exception {
    assumeTrue(posix());
    MachineKeyFile.check(config(keyFile(outside, "r--------")), List.of(), log);
    assertEquals("", logged());
  }

  @Test
  void aFileInTheDataFolderIsRefusedAsInDataDir() throws Exception {
    Path f = keyFile(data, "rw-------");
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, refused(f).reason());
  }

  @Test
  void aFileInASubfolderOfTheDataFolderIsRefusedAsInDataDir() throws Exception {
    Path f = keyFile(Files.createDirectories(data.resolve("a/b")), "rw-------");
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, refused(f).reason());
  }

  @Test
  void aFileInTheBooksFolderIsRefusedAsInDataDir() throws Exception {
    Path f = keyFile(bookFolder, "rw-------");
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, refused(f).reason());
  }

  @Test
  void aFileWhereTheLinkOfTheFolderForBooksLeadsIsRefusedWithNoBookListed() throws Exception {
    // A start whose list was lost takes in the books there, after this check.
    Path elsewhere = Files.createDirectories(root.resolve("books-elsewhere"));
    Files.createSymbolicLink(data.resolve(BookList.FOLDER), elsewhere);
    Path f = keyFile(Files.createDirectories(elsewhere.resolve("one")), "rw-------");
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, refused(f).reason());
  }

  private ConfigException.Reason refusedBeside(Path keyFile, Path... books) {
    ConfigException e =
        assertThrows(
            ConfigException.class,
            () -> MachineKeyFile.check(config(keyFile), List.of(books), log));
    assertEquals(ConfigKey.BOOK_KEY_FILE, e.key());
    return e.reason();
  }

  @Test
  void aFileInTheFolderOfAnyListedBookIsRefusedAsInDataDir() throws Exception {
    Path first = Files.createDirectories(root.resolve("first"));
    Path second = Files.createDirectories(root.resolve("second"));
    Path f = keyFile(Files.createDirectories(second.resolve("sub")), "rw-------");
    // Neither book is there: a backup of the folder may have been made while it was.
    assertEquals(
        ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR,
        refusedBeside(f, first.resolve("a.sqlite"), second.resolve("b.sqlite")));
    if (posix()) {
      MachineKeyFile.check(config(f), List.of(first.resolve("a.sqlite")), log);
    }
  }

  @Test
  void aFileBesideAListedBookThatALinkLeadsToIsRefusedAsInDataDir() throws Exception {
    Path first = Files.createDirectories(root.resolve("first"));
    Path real = Files.createDirectories(root.resolve("real"));
    Files.writeString(real.resolve("a.sqlite"), "synthetic");
    Files.createSymbolicLink(first.resolve("a.sqlite"), real.resolve("a.sqlite"));
    assertEquals(
        ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR,
        refusedBeside(keyFile(real, "rw-------"), first.resolve("a.sqlite")));
  }

  @Test
  void aFileReachedThroughASymlinkIntoTheDataFolderIsRefusedAsInDataDir() throws Exception {
    Path real = keyFile(data, "rw-------");
    Path link = outside.resolve("link.key");
    Files.createSymbolicLink(link, real);
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, refused(link).reason());
  }

  @Test
  void aFileReachedThroughAFolderSymlinkIntoTheBooksFolderIsRefusedAsInDataDir() throws Exception {
    keyFile(bookFolder, "rw-------");
    Path linkDir = root.resolve("link-dir");
    Files.createSymbolicLink(linkDir, bookFolder);
    assertEquals(
        ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR,
        refused(linkDir.resolve("book.key")).reason());
  }

  @Test
  void aFileBesideTheRealBookIsRefusedWhenTheBookFileIsALink() throws Exception {
    // The book file in the books folder is a link to a book elsewhere: the real book's folder is
    // protected too, so a backup of it cannot carry the key that opens the book.
    Path realBooks = Files.createDirectories(root.resolve("real-books"));
    Path realBook = Files.writeString(realBooks.resolve("book.sqlite"), "synthetic");
    Files.createSymbolicLink(bookFolder.resolve("book.sqlite"), realBook);
    Path f = keyFile(realBooks, "rw-------");
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, refused(f).reason());
  }

  @Test
  void aDotDotAfterAFolderLinkIsCheckedAsTheFileThatOpeningItReaches() throws Exception {
    // outside/link -> data/sub, so outside/link/../book.key opens data/book.key, not
    // outside/book.key: the check must look at the file that is read. POSIX only: Windows itself
    // removes ".." before following links, so there both read the same file anyway.
    assumeTrue(posix());
    Path sub = Files.createDirectories(data.resolve("sub"));
    keyFile(data, "rw-------");
    keyFile(outside, "rw-------");
    Path link = outside.resolve("link");
    Files.createSymbolicLink(link, sub);
    Path configured = Path.of(link + "/../book.key");
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, refused(configured).reason());
  }

  @Test
  void aDotDotAfterALinkInTheDataFolderSettingProtectsTheFolderItReaches() throws Exception {
    // entry/link -> data/sub, so a data folder of entry/link/.. is data itself, not entry: links
    // are followed before "..", and a key file in data is refused. POSIX only, as above.
    assumeTrue(posix());
    Path sub = Files.createDirectories(data.resolve("sub"));
    Path entry = Files.createDirectories(root.resolve("entry"));
    Path link = entry.resolve("link");
    Files.createSymbolicLink(link, sub);
    Path f = keyFile(data, "rw-------");
    Path dataDir = Path.of(link + "/..");
    ConfigException e =
        assertThrows(
            ConfigException.class, () -> MachineKeyFile.check(config(dataDir, f), List.of(), log));
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, e.reason());
  }

  @Test
  void aFileWhereTheImportTempFolderLinkLeadsIsRefused() throws Exception {
    // Every start empties the import temp folder wherever its link leads, so a key file there
    // would be deleted before it is read.
    Path elsewhere = Files.createDirectories(root.resolve("import-elsewhere"));
    Files.createSymbolicLink(data.resolve(ImportStarter.TEMP_DIR), elsewhere);
    Path f = keyFile(elsewhere, "rw-------");
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR, refused(f).reason());
  }

  @Test
  void aSymlinkFromOutsideToAFileOutsideIsAccepted() throws Exception {
    assumeTrue(posix());
    Path real = keyFile(outside, "rw-------");
    Path other = Files.createDirectories(root.resolve("secrets"));
    Path link = other.resolve("link.key");
    Files.createSymbolicLink(link, real);
    MachineKeyFile.check(config(link), List.of(), log);
  }

  @Test
  void aFolderNextToTheDataFolderWithTheSamePrefixIsNotInsideIt() throws Exception {
    assumeTrue(posix());
    Path sibling = Files.createDirectories(root.resolve("data-keys"));
    MachineKeyFile.check(config(keyFile(sibling, "rw-------")), List.of(), log);
  }

  @Test
  void aFileThatGroupCanWriteIsRefusedAsNotPrivate() throws Exception {
    assumeTrue(posix());
    assertEquals(
        ConfigException.Reason.BOOK_KEY_FILE_NOT_PRIVATE,
        refused(keyFile(outside, "rw-rw----")).reason());
  }

  @Test
  void aFileThatOthersCanWriteIsRefusedAsNotPrivate() throws Exception {
    assumeTrue(posix());
    assertEquals(
        ConfigException.Reason.BOOK_KEY_FILE_NOT_PRIVATE,
        refused(keyFile(outside, "rw----rw-")).reason());
  }

  @Test
  void aMissingFileIsRefusedAsUnusable() {
    assertEquals(
        ConfigException.Reason.BOOK_KEY_FILE_UNUSABLE,
        refused(outside.resolve("missing.key")).reason());
  }

  @Test
  void aFolderIsRefusedAsUnusable() {
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_UNUSABLE, refused(outside).reason());
  }

  @Test
  void aDanglingSymlinkIsRefusedAsUnusable() throws Exception {
    Path link = outside.resolve("dangling.key");
    Files.createSymbolicLink(link, outside.resolve("nowhere"));
    assertEquals(ConfigException.Reason.BOOK_KEY_FILE_UNUSABLE, refused(link).reason());
  }

  @Test
  void aGroupReadableFileIsAcceptedWithTheReadableWarning() throws Exception {
    assumeTrue(posix());
    MachineKeyFile.check(config(keyFile(outside, "rw-r-----")), List.of(), log);
    assertTrue(logged().contains("server.book_key_file_readable"), logged());
  }

  @Test
  void anOthersReadableFileLike0644IsAcceptedWithTheReadableWarning() throws Exception {
    assumeTrue(posix());
    MachineKeyFile.check(config(keyFile(outside, "rw-r--r--")), List.of(), log);
    assertTrue(logged().contains("server.book_key_file_readable"), logged());
  }

  @Test
  void aReadOnlyEverybodyFileLike0444IsAcceptedWithTheReadableWarning() throws Exception {
    assumeTrue(posix());
    MachineKeyFile.check(config(keyFile(outside, "r--r--r--")), List.of(), log);
    assertTrue(logged().contains("server.book_key_file_readable"), logged());
  }

  @Test
  void neitherARefusalNorTheWarningLogsThePathOrTheFolderName() throws Exception {
    assumeTrue(posix());
    MachineKeyFile.check(config(keyFile(outside, "rw-r--r--")), List.of(), log);
    refused(keyFile(Files.createDirectories(outside.resolve("x")), "rw-rw-rw-"));
    assertFalse(logged().contains(CANARY_DIR), logged());
    assertFalse(logged().contains(root.toString()), logged());
    assertFalse(logged().contains("CANARY_NOT_A_REAL_KEY"), logged());
  }

  @Test
  void theRefusalCarriesNoMessageOrPath() throws Exception {
    ConfigException e = refused(outside.resolve("missing.key"));
    assertEquals(null, e.getMessage());
  }
}

package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.exceptionfactory.jagged.framework.stream.StandardDecryptingChannelFactory;
import com.exceptionfactory.jagged.framework.stream.StandardEncryptingChannelFactory;
import com.exceptionfactory.jagged.scrypt.ScryptRecipientStanzaReaderFactory;
import com.exceptionfactory.jagged.scrypt.ScryptRecipientStanzaWriterFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.BackupException.Reason;
import io.github.seud0nym.moneyredux.server.book.Rekey.Recovery;
import io.github.seud0nym.moneyredux.server.book.Rekey.Step;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What a restore refuses of a backup that is not what it says it is, a backup of an older schema,
 * and the crash recovery after every step of putting a restored book in place
 * (docs/schema-design.md D13, D18.7; issue #277). Synthetic data, canary strings.
 */
class BackupTest {

  private static final String CANARY_DIR = "CANARY_PERSON_BACKUP_1d6a";
  private static final String CANARY_BACKED_UP = "CANARY_BOOK_BACKED_UP_1d6a";
  private static final String CANARY_LIVE = "CANARY_BOOK_LIVE_1d6a";
  private static final byte[] BACKUP_PASSWORD = "CANARY_BACKUP_PASSWORD_1d6a".getBytes(UTF_8);
  private static final byte[] PASSWORD = "CANARY_BOOK_PASSWORD_1d6a".getBytes(UTF_8);
  private static final byte[] LIVE_PASSWORD = "CANARY_LIVE_PASSWORD_1d6a".getBytes(UTF_8);
  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);
  private static final long NO_LIMIT = Long.MAX_VALUE;
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(out, true, UTF_8));

  // ---- fixtures --------------------------------------------------------------------------------

  private Path folder(String name) throws IOException {
    return Files.createDirectories(tmp.resolve(CANARY_DIR).resolve(name));
  }

  /** A closed book with the base set-up, encrypted when a password is given; returns its key. */
  private byte[] makeBook(Path at, String name, byte[] password) {
    byte[] key = password == null ? null : BookUnlock.newDataKey();
    try (Book b = key == null ? Book.create(at, log) : Book.create(at, key, log)) {
      BookSetup.create(b.dsl(), name, "AUD", "en");
    }
    if (key != null) {
      KeyFile.create(key, password, CHEAP).writeFirst(at, log);
    }
    return key;
  }

  /** A backup's bytes, of a new book. */
  private byte[] backup(boolean encrypted) throws IOException {
    Path from = folder("from-" + Uid.next()).resolve("book.db");
    byte[] key = makeBook(from, CANARY_BACKED_UP, encrypted ? PASSWORD : null);
    return backupOf(from, key);
  }

  private byte[] backupOf(Path book, byte[] key) throws IOException {
    try (Book b = Book.open(book, key, log)) {
      KeyFile keys = key == null ? null : KeyFile.read(book, log);
      Path made = Backup.make(b, keys, BACKUP_PASSWORD, NO_LIMIT, folder("spool"), log);
      try (Stream<Path> left = Files.list(made.getParent())) {
        assertEquals(List.of(made), left.toList(), "only the backup is left");
      }
      byte[] bytes = Files.readAllBytes(made);
      Files.delete(made);
      return bytes;
    }
  }

  /** The entries inside a container, in order. */
  private static Map<String, byte[]> open(byte[] container) throws Exception {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    var reader = ScryptRecipientStanzaReaderFactory.newRecipientStanzaReader(BACKUP_PASSWORD);
    try (var age =
            new StandardDecryptingChannelFactory()
                .newDecryptingChannel(
                    Channels.newChannel(new ByteArrayInputStream(container)), List.of(reader));
        var zip = new ZipInputStream(Channels.newInputStream(age), UTF_8)) {
      for (ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
        entries.put(e.getName(), zip.readAllBytes());
      }
    }
    return entries;
  }

  /** A container of these entries, sealed with the backup password at a small cost. */
  private static byte[] seal(Map<String, byte[]> entries) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    var writer = ScryptRecipientStanzaWriterFactory.newRecipientStanzaWriter(BACKUP_PASSWORD, 2);
    try (var age =
            new StandardEncryptingChannelFactory()
                .newEncryptingChannel(Channels.newChannel(bytes), List.of(writer));
        var zip = new ZipOutputStream(Channels.newOutputStream(age), UTF_8)) {
      for (var e : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(e.getKey()));
        zip.write(e.getValue());
      }
    }
    return bytes.toByteArray();
  }

  /** The same container, with its manifest changed. */
  private static byte[] withManifest(byte[] container, Consumer<ObjectNode> change)
      throws Exception {
    Map<String, byte[]> entries = open(container);
    ObjectNode manifest = (ObjectNode) JSON.readTree(entries.get(Backup.MANIFEST_ENTRY));
    change.accept(manifest);
    entries.put(Backup.MANIFEST_ENTRY, JSON.writeValueAsBytes(manifest));
    return seal(entries);
  }

  /** The same container, with an entry replaced and the manifest saying so. */
  private static byte[] withEntry(byte[] container, String name, byte[] content) throws Exception {
    Map<String, byte[]> entries = open(container);
    entries.put(name, content);
    byte[] hash = MessageDigest.getInstance("SHA-256").digest(content);
    return withManifest(
        seal(entries),
        m -> {
          for (var f : m.get("files")) {
            if (f.get("name").asText().equals(name)) {
              ((ObjectNode) f).put("size", content.length);
              ((ObjectNode) f).put("sha256", HexFormat.of().formatHex(hash));
            }
          }
        });
  }

  private Backup.Staged stage(byte[] container, byte[] password, char[] recoveryKey, Path book) {
    return Backup.stage(
        () -> new ByteArrayInputStream(container),
        BACKUP_PASSWORD,
        password,
        recoveryKey,
        book,
        log);
  }

  /** The restore must fail for this reason, leaving nothing beside the book's place. */
  private void assertRefused(Reason reason, byte[] container, byte[] password, char[] recoveryKey)
      throws IOException {
    Path folder = folder("to-" + Uid.next());
    BackupException e =
        assertThrows(
            BackupException.class,
            () -> stage(container, password, recoveryKey, folder.resolve("book.db")));
    assertEquals(reason, e.reason());
    try (Stream<Path> left = Files.list(folder)) {
      assertEquals(List.of(), left.toList());
    }
    StringWriter trace = new StringWriter();
    e.printStackTrace(new PrintWriter(trace));
    assertNothingSecret(trace.toString());
    assertNothingSecret(out.toString(UTF_8));
  }

  private static void assertNothingSecret(String text) {
    assertFalse(text.contains("CANARY_"), "a canary is in it");
  }

  private String bookName(Path book, byte[] key) {
    try (Book b = Book.open(book, key, log)) {
      return (String) b.dsl().fetchValue("select name from book");
    }
  }

  // ---- what is refused -------------------------------------------------------------------------

  @Test
  void anUnchangedBackupIsAccepted() throws Exception {
    // The control for the changed ones below: opening and sealing a container again is harmless.
    Path to = folder("to").resolve("book.db");
    Backup.Staged staged = stage(withManifest(backup(false), m -> {}), null, null, to);
    assertEquals(null, staged.dataKey());
    assertEquals(CANARY_BACKED_UP, bookName(Rekey.copyPathFor(to), null));
  }

  @Test
  void aNewerFormatOrSchemaIsTooNew() throws Exception {
    byte[] plain = backup(false);
    assertRefused(Reason.TOO_NEW, withManifest(plain, m -> m.put("format", 2)), null, null);
    int newer = Book.latestSchemaVersion() + 1;
    assertRefused(
        Reason.TOO_NEW, withManifest(plain, m -> m.put("schemaVersion", newer)), null, null);
  }

  @Test
  void aBookThatIsNotWhatTheManifestSaysFailsTheCheck() throws Exception {
    byte[] plain = backup(false);
    assertRefused(
        Reason.CHECK_FAILED,
        withManifest(plain, m -> m.put("bookUid", "CANARY_OTHER_UID")),
        null,
        null);
    assertRefused(
        Reason.CHECK_FAILED, withManifest(plain, m -> m.put("schemaVersion", 1)), null, null);
    // One more row in the first v_chk_* view than the book has, then one view fewer.
    assertRefused(
        Reason.CHECK_FAILED,
        withManifest(
            plain,
            m -> {
              ObjectNode checks = (ObjectNode) m.get("checks");
              String view = checks.fieldNames().next();
              checks.put(view, checks.get(view).asLong() + 1);
            }),
        null,
        null);
    assertRefused(
        Reason.CHECK_FAILED,
        withManifest(
            plain,
            m -> {
              ObjectNode checks = (ObjectNode) m.get("checks");
              checks.remove(checks.fieldNames().next());
            }),
        null,
        null);
  }

  @Test
  void aManifestThatIsIncompleteOrAnotherKindIsInvalid() throws Exception {
    byte[] plain = backup(false);
    for (String field :
        new String[] {
          "format", "kind", "encrypted", "bookUid", "schemaVersion", "checks", "files"
        }) {
      assertRefused(Reason.INVALID, withManifest(plain, m -> m.remove(field)), null, null);
    }
    assertRefused(Reason.INVALID, withManifest(plain, m -> m.put("kind", "export")), null, null);
    assertRefused(Reason.INVALID, withManifest(plain, m -> m.put("encrypted", true)), null, null);
    Map<String, byte[]> notJson = open(plain);
    notJson.put(Backup.MANIFEST_ENTRY, "{\"CANARY_NOT_JSON".getBytes(UTF_8));
    assertRefused(Reason.INVALID, seal(notJson), null, null);
  }

  @Test
  void aDamagedCutOffOrExtendedBackupIsInvalid() throws Exception {
    byte[] plain = backup(false);
    // Cut off anywhere: in the header, in the book, and by its last byte only.
    for (int length : new int[] {0, 40, plain.length / 2, plain.length - 1}) {
      assertRefused(Reason.INVALID, Arrays.copyOf(plain, length), null, null);
    }
    byte[] flipped = plain.clone();
    flipped[plain.length / 2] ^= 1;
    assertRefused(Reason.INVALID, flipped, null, null);
    assertRefused(Reason.INVALID, "CANARY not a backup".getBytes(UTF_8), null, null);

    // Sealed properly, but not the bytes the manifest names.
    Map<String, byte[]> changed = open(plain);
    byte[] book = changed.get(Backup.BOOK_ENTRY).clone();
    book[book.length - 1] ^= 1;
    changed.put(Backup.BOOK_ENTRY, book);
    assertRefused(Reason.INVALID, seal(changed), null, null);
    Map<String, byte[]> longer = open(plain);
    longer.put(Backup.BOOK_ENTRY, Arrays.copyOf(book, book.length + 4096));
    assertRefused(Reason.INVALID, seal(longer), null, null);
    Map<String, byte[]> extra = open(plain);
    extra.put("../CANARY_EXTRA", new byte[] {1});
    assertRefused(Reason.INVALID, seal(extra), null, null);
  }

  @Test
  void aBackupLargerThanTheDiskIsRefusedBeforeItIsUnpacked() throws Exception {
    byte[] plain = backup(false);
    assertRefused(
        Reason.WRITE_FAILED,
        withManifest(plain, m -> ((ObjectNode) m.get("files").get(0)).put("size", Long.MAX_VALUE)),
        null,
        null);
  }

  // ---- what cannot be read, written or migrated ------------------------------------------------

  @Test
  void aBackupThatCannotBeWrittenLeavesNoFileAndNothingSecretInTheLog() throws Exception {
    Path from = folder("from").resolve("book.db");
    makeBook(from, CANARY_BACKED_UP, null);
    Path missing = from.resolveSibling("CANARY_MISSING_FOLDER");
    try (Book b = Book.open(from, log)) {
      BackupException e =
          assertThrows(
              BackupException.class,
              () -> Backup.make(b, null, BACKUP_PASSWORD, NO_LIMIT, missing, log));
      assertEquals(Reason.WRITE_FAILED, e.reason());
    }
    assertFalse(Files.exists(missing));
    assertTrue(out.toString(UTF_8).contains("book.backup_failed"));
    assertNothingSecret(out.toString(UTF_8));
  }

  @Test
  void aBackupLargerThanARestoreAcceptsIsNotMade() throws Exception {
    Path from = folder("from").resolve("book.db");
    makeBook(from, CANARY_BACKED_UP, null);
    Path spool = folder("spool");
    try (Book b = Book.open(from, log)) {
      Path made = Backup.make(b, null, BACKUP_PASSWORD, NO_LIMIT, spool, log);
      long size = Files.size(made);
      Files.delete(made);

      BackupException e =
          assertThrows(
              BackupException.class,
              () -> Backup.make(b, null, BACKUP_PASSWORD, size / 2, spool, log));
      assertEquals(Reason.TOO_LARGE, e.reason());
    }
    try (Stream<Path> left = Files.list(spool)) {
      assertEquals(List.of(), left.toList(), "no file is left");
    }
    assertNothingSecret(out.toString(UTF_8));
  }

  @Test
  void aBookThatFailsItsIntegrityCheckIsNotBackedUp() throws Exception {
    Path from = folder("from").resolve("book.db");
    makeBook(from, CANARY_BACKED_UP, null);
    Path spool = folder("spool");
    try (Book b = Book.open(from, log)) {
      try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + from);
          Statement st = c.createStatement()) {
        st.execute("create table damaged (x text check (x <> 'CANARY_BAD_VALUE')) strict");
        st.execute("pragma ignore_check_constraints = 1");
        st.execute("insert into damaged values ('CANARY_BAD_VALUE')");
      }
      BackupException e =
          assertThrows(
              BackupException.class,
              () -> Backup.make(b, null, BACKUP_PASSWORD, NO_LIMIT, spool, log));
      assertEquals(Reason.CHECK_FAILED, e.reason());
    }
    try (Stream<Path> left = Files.list(spool)) {
      assertEquals(List.of(), left.toList());
    }
    assertNothingSecret(out.toString(UTF_8));
  }

  @Test
  void aBookWithABrokenLinkIsNeitherBackedUpNorRestored() throws Exception {
    Path from = folder("from").resolve("book.db");
    makeBook(from, CANARY_BACKED_UP, null);
    byte[] sound = backupOf(from, null);
    // Written with foreign keys off, as the app never does.
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + from);
        Statement st = c.createStatement()) {
      st.execute("pragma foreign_keys = 0");
      st.execute(
          "insert into payee (uid, name, default_category_id) values ('"
              + Uid.next()
              + "', 'CANARY_PAYEE', 987654321)");
    }
    BackupException e = assertThrows(BackupException.class, () -> backupOf(from, null));
    assertEquals(Reason.CHECK_FAILED, e.reason());
    assertRefused(
        Reason.CHECK_FAILED,
        withEntry(sound, Backup.BOOK_ENTRY, Files.readAllBytes(from)),
        null,
        null);
  }

  /** Neither SQLite's checks nor Flyway's history shows that a table or a column is gone. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "drop table user_setting",
        "alter table user_setting rename column locale to language"
      })
  void aBookThatLacksWhatTheAppReadsReplacesNothing(String damage) throws Exception {
    Path from = folder("from").resolve("book.db");
    makeBook(from, CANARY_BACKED_UP, null);
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + from);
        Statement st = c.createStatement()) {
      st.execute(damage);
    }
    assertRefused(Reason.CHECK_FAILED, backupOf(from, null), null, null);
  }

  @Test
  void aBackupThatCannotBeUnpackedOrMigratedReplacesNothing() throws Exception {
    Path from = folder("from").resolve("book.db");
    makeBook(from, CANARY_BACKED_UP, null);
    // Its migration history is not this app's, which only Flyway's own check sees.
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + from);
        Statement st = c.createStatement()) {
      st.execute("update flyway_schema_history set checksum = 1 where version = '2'");
    }
    byte[] odd = withEntry(backup(false), Backup.BOOK_ENTRY, Files.readAllBytes(from));
    String uid;
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + from);
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("select uid from book")) {
      rs.next();
      uid = rs.getString(1);
    }
    byte[] container = withManifest(odd, m -> m.put("bookUid", uid));
    assertRefused(Reason.MIGRATION_FAILED, container, null, null);

    Path missing = folder("to").resolve("CANARY_MISSING_FOLDER").resolve("book.db");
    BackupException e =
        assertThrows(BackupException.class, () -> stage(container, null, null, missing));
    assertEquals(Reason.WRITE_FAILED, e.reason());
    assertNothingSecret(out.toString(UTF_8));
  }

  @Test
  void aKeyFileOfAnotherBookIsTheKeyFilesFaultAndTheRecoveryKeyStillRestores() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path from = folder("from").resolve("book.db");
    byte[] key = makeBook(from, CANARY_BACKED_UP, PASSWORD);
    byte[] otherKeys = KeyFile.create(BookUnlock.newDataKey(), PASSWORD, CHEAP).toJson();
    byte[] mixed = withEntry(backupOf(from, key), Backup.KEYS_ENTRY, otherKeys);

    assertRefused(Reason.KEY_FILE_INVALID, mixed, PASSWORD, null);
    assertRefused(
        Reason.BOOK_SECRET_WRONG, mixed, null, RecoveryKey.format(BookUnlock.newDataKey()));
    assertRefused(Reason.BOOK_SECRET_NEEDED, mixed, null, null);

    Backup.Staged staged =
        stage(mixed, null, RecoveryKey.format(key), folder("to").resolve("book.db"));
    assertArrayEquals(key, staged.dataKey());
  }

  @ParameterizedTest(name = "work factor {0} in a heap of {1} MiB: {2}")
  @CsvSource({
    "2, 128, true",
    "16, 128, true",
    "16, 80, true",
    "17, 128, false",
    "17, 512, true",
    "18, 512, false",
    "18, 1024, true",
    "30, 4096, false",
    "31, 1048576, false",
    "99, 1048576, false"
  })
  void aCostlierContainerIsOpenedOnlyWhenTheHeapCanHoldIt(int factor, long heapMib, boolean ok) {
    byte[] prefix =
        ("age-encryption.org/v1\n-> scrypt AAAAAAAAAAAAAAAAAAAAAA " + factor + "\nAAAA")
            .getBytes(US_ASCII);
    if (ok) {
      assertDoesNotThrow(() -> Backup.requireAffordable(prefix, heapMib << 20));
    } else {
      BackupException e =
          assertThrows(
              BackupException.class, () -> Backup.requireAffordable(prefix, heapMib << 20));
      assertEquals(Reason.INVALID, e.reason());
    }
  }

  // ---- an older schema -------------------------------------------------------------------------

  @Test
  void aBackupOfAnOlderSchemaIsBroughtUpToDateBeforeItReplacesAnything() throws Exception {
    // A book as an earlier version of the app left it: one migration behind.
    Path old = folder("from").resolve("book.db");
    String url = "jdbc:sqlite:" + old;
    int before = Book.latestSchemaVersion() - 1;
    Flyway.configure()
        .dataSource(url, null, null)
        .locations("classpath:db/migration")
        .target(String.valueOf(before))
        .load()
        .migrate();
    ObjectNode checks = JSON.createObjectNode();
    try (Connection c = DriverManager.getConnection(url);
        Statement st = c.createStatement()) {
      List<String> views = new ArrayList<>();
      try (ResultSet rs =
          st.executeQuery(
              "select name from sqlite_master where type = 'view' and name glob 'v_chk_*'")) {
        while (rs.next()) {
          views.add(rs.getString(1));
        }
      }
      for (String view : views) {
        try (ResultSet rs = st.executeQuery("select count(*) from " + view)) {
          rs.next();
          checks.put(view, rs.getLong(1));
        }
      }
    }
    byte[] container =
        withManifest(
            withEntry(backup(false), Backup.BOOK_ENTRY, Files.readAllBytes(old)),
            m -> {
              m.put("schemaVersion", before);
              m.putNull("bookUid");
              m.set("checks", checks);
            });

    Path to = folder("to").resolve("book.db");
    stage(container, null, null, to);

    assertFalse(Files.exists(to), "nothing is in place yet");
    Path copy = Rekey.copyPathFor(to);
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + copy);
        Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery(
                "select max(cast(version as integer)) from flyway_schema_history where success ="
                    + " 1")) {
      rs.next();
      assertEquals(before + 1, rs.getInt(1));
    }
  }

  // ---- crashes while it is put in place --------------------------------------------------------

  /** What is at the book's place when the backup is restored. */
  enum Live {
    NONE(null),
    PLAIN(KeptBook.Kind.OPEN),
    ENCRYPTED(KeptBook.Kind.OPEN);

    private final KeptBook.Kind replaced;

    Live(KeptBook.Kind replaced) {
      this.replaced = replaced;
    }
  }

  static Stream<Arguments> crashCases() {
    List<Arguments> cases = new ArrayList<>();
    for (Live live : Live.values()) {
      for (boolean encrypted : new boolean[] {false, true}) {
        for (Step step :
            new Step[] {
              Step.NEW_KEY_FILE_WRITTEN,
              Step.BOOK_KEPT,
              Step.BOOK_LINKED,
              Step.BOOK_REPLACED,
              Step.KEY_FILE_REPLACED
            }) {
          if ((encrypted || step != Step.NEW_KEY_FILE_WRITTEN)
              && step != (live == Live.NONE ? Step.BOOK_KEPT : Step.BOOK_LINKED)) {
            cases.add(Arguments.of(live, encrypted, step));
          }
        }
      }
    }
    return cases.stream();
  }

  @ParameterizedTest(name = "over {0}, encrypted backup {1}, crashed after {2}")
  @MethodSource("crashCases")
  void aCrashWhileARestoredBookIsPutInPlaceLeavesOneBookThatOpens(
      Live live, boolean encrypted, Step crashAfter) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path from = folder("from").resolve("book.db");
    byte[] backedUpKey = makeBook(from, CANARY_BACKED_UP, encrypted ? PASSWORD : null);
    byte[] container = backupOf(from, backedUpKey);
    Path to = folder("to").resolve("book.db");
    byte[] liveKey =
        live == Live.NONE
            ? null
            : makeBook(to, CANARY_LIVE, live == Live.ENCRYPTED ? LIVE_PASSWORD : null);
    Backup.Staged staged = stage(container, encrypted ? PASSWORD : null, null, to);
    RekeyCrash.Crash crash = null;
    try {
      Rekey.putInPlace(
          to,
          staged.keys(),
          live.replaced,
          log,
          step -> {
            if (step == crashAfter) {
              throw new RekeyCrash.Crash();
            }
          });
      fail("the step was never reached");
    } catch (RekeyCrash.Crash e) {
      crash = e;
    }
    assertTrue(crash != null);

    Rekey.recover(to, log);

    if (crashAfter == Step.NEW_KEY_FILE_WRITTEN || crashAfter == Step.BOOK_KEPT) {
      // Before the rename: as if there had been no restore.
      assertEquals(List.of(), KeptBook.all(to, KeptBook.Kind.OPEN));
      if (live == Live.NONE) {
        assertFalse(Files.exists(to));
        assertFalse(Files.exists(KeyFile.pathFor(to)));
      } else {
        assertEquals(CANARY_LIVE, bookName(to, liveKey));
        assertEquals(live == Live.ENCRYPTED, Files.exists(KeyFile.pathFor(to)));
      }
    } else {
      assertEquals(encrypted, Book.encryptedOnDisk(to));
      assertEquals(encrypted, Files.exists(KeyFile.pathFor(to)));
      if (encrypted) {
        BookUnlock.withPassword(to, PASSWORD, log).close();
      }
      assertEquals(CANARY_BACKED_UP, bookName(to, backedUpKey));
      if (live != Live.NONE) {
        Path kept = KeptBook.all(to, KeptBook.Kind.OPEN).get(0);
        assertEquals(live == Live.ENCRYPTED, Files.exists(KeyFile.pathFor(kept)));
        assertEquals(CANARY_LIVE, bookName(kept, liveKey));
      }
    }
    assertFalse(Files.exists(Rekey.copyPathFor(to)));
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(to)));
    assertEquals(Recovery.NOTHING, Rekey.recover(to, log));
    assertNothingSecret(out.toString(UTF_8));
  }

  // ---- the replaced book (issue #375) ----------------------------------------------------------

  private static final byte[] WAL = "CANARY_WAL_0f4c".getBytes(UTF_8);

  private static Path wal(Path book) {
    return book.resolveSibling(book.getFileName() + "-wal");
  }

  /** A locked book was perhaps not closed: what is in its log is not to be lost with a crash. */
  @ParameterizedTest(name = "crashed after {0}")
  @CsvSource({"NEW_KEY_FILE_WRITTEN", "BOOK_KEPT", "BOOK_REPLACED", "KEY_FILE_REPLACED"})
  void aCrashWhileALockedBookIsSetAsideLosesNothingOfIt(Step crashAfter) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] container = backup(true);
    Path to = folder("to").resolve("book.db");
    makeBook(to, CANARY_LIVE, LIVE_PASSWORD);
    Files.write(wal(to), WAL);
    byte[] book = Files.readAllBytes(to);
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(to));
    Backup.Staged staged = stage(container, PASSWORD, null, to);

    assertThrows(
        RekeyCrash.Crash.class,
        () ->
            Rekey.putInPlace(
                to,
                staged.keys(),
                KeptBook.Kind.UNOPENED,
                log,
                step -> {
                  if (step == crashAfter) {
                    throw new RekeyCrash.Crash();
                  }
                }));
    Rekey.recover(to, log);

    List<Path> aside = KeptBook.all(to, KeptBook.Kind.UNOPENED);
    boolean replaced = crashAfter == Step.BOOK_REPLACED || crashAfter == Step.KEY_FILE_REPLACED;
    assertEquals(replaced ? 1 : 0, aside.size());
    Path was = replaced ? aside.get(0) : to;
    assertArrayEquals(book, Files.readAllBytes(was));
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(was)));
    assertArrayEquals(WAL, Files.readAllBytes(wal(was)));
    if (replaced) {
      assertFalse(Files.exists(wal(to)), "the old log is not left for the new book");
      BookUnlock.withPassword(to, PASSWORD, log).close();
    }
    assertEquals(Recovery.NOTHING, Rekey.recover(to, log));
    assertNothingSecret(out.toString(UTF_8));
  }

  @Test
  void aBookThatCannotBeKeptIsNotReplaced() throws Exception {
    byte[] container = backup(false);
    Path to = folder("to").resolve("book.db");
    makeBook(to, CANARY_LIVE, null);
    Backup.Staged staged = stage(container, null, null, to);

    RekeyException e =
        assertThrows(
            RekeyException.class,
            () ->
                Rekey.putInPlace(
                    to,
                    staged.keys(),
                    KeptBook.Kind.OPEN,
                    log,
                    book -> {
                      throw new IOException();
                    },
                    step -> {}));

    assertEquals(RekeyException.Reason.SWAP_FAILED, e.reason());
    assertEquals(CANARY_LIVE, bookName(to, null));
    assertEquals(List.of(), KeptBook.all(to, KeptBook.Kind.OPEN));
    assertFalse(Files.exists(Rekey.copyPathFor(to)));
  }

  /** What was moved before the app stopped, while an earlier replaced book was kept for good. */
  enum Moved {
    BOOK,
    BOOK_AND_LOG
  }

  @ParameterizedTest(name = "stopped after {0}")
  @EnumSource(Moved.class)
  void anEarlierBookKeptForGoodGetsItsKeyFileAfterACrash(Moved moved) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path to = folder("to").resolve("book.db");
    makeBook(to, CANARY_BACKED_UP, PASSWORD);
    Path earlier = to.resolveSibling("book.db.replaced-20261224T010203004Z");
    byte[] earlierKey = makeBook(earlier, CANARY_LIVE, LIVE_PASSWORD);
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(earlier));
    Files.write(wal(earlier), WAL);
    assertThrows(
        RekeyCrash.Crash.class,
        () ->
            KeptBook.keep(
                to,
                KeptBook.Kind.UNOPENED,
                true,
                book -> {
                  throw new RekeyCrash.Crash();
                },
                log));
    Path forGood = to.resolveSibling("book.db.set-aside-20261224T010203004Z");
    assertFalse(Files.exists(earlier));
    assertTrue(Files.exists(KeyFile.pathFor(earlier)), "the crash came before its key file");
    if (moved == Moved.BOOK_AND_LOG) {
      Files.move(wal(earlier), wal(forGood));
    }

    Rekey.recover(to, log);

    assertEquals(List.of(forGood.toAbsolutePath()), absolute(to, KeptBook.Kind.UNOPENED));
    assertFalse(Files.exists(KeyFile.pathFor(earlier)));
    assertFalse(Files.exists(wal(earlier)));
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(forGood)));
    assertArrayEquals(WAL, Files.readAllBytes(wal(forGood)));
    Files.delete(wal(forGood));
    BookUnlock.withPassword(forGood, LIVE_PASSWORD, log).close();
    assertEquals(CANARY_LIVE, bookName(forGood, earlierKey));
    assertNothingSecret(out.toString(UTF_8));
  }

  private static List<Path> absolute(Path book, KeptBook.Kind kind) throws IOException {
    return KeptBook.all(book, kind).stream().map(Path::toAbsolutePath).toList();
  }

  /** The restore replaces the link, so what it leads to is kept with the book. */
  @ParameterizedTest(name = "{0}")
  @EnumSource(KeptBook.Kind.class)
  void aKeyFileThatIsASymbolicLinkIsKept(KeptBook.Kind kind) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] container = backup(true);
    Path to = folder("to").resolve("book.db");
    byte[] liveKey = makeBook(to, CANARY_LIVE, LIVE_PASSWORD);
    Path elsewhere = folder("elsewhere").resolve("the.keys");
    linkKeyFile(to, elsewhere);
    byte[] keys = Files.readAllBytes(elsewhere);

    Path kept =
        Rekey.putInPlace(to, stage(container, PASSWORD, null, to).keys(), kind, log, step -> {});

    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(kept)));
    assertFalse(Files.isSymbolicLink(KeyFile.pathFor(kept)));
    assertArrayEquals(keys, Files.readAllBytes(elsewhere), "the link's target is not touched");
    BookUnlock.withPassword(kept, LIVE_PASSWORD, log).close();
    assertEquals(CANARY_LIVE, bookName(kept, liveKey));
    BookUnlock.withPassword(to, PASSWORD, log).close();
    assertNothingSecret(out.toString(UTF_8));
  }

  @Test
  void aBookWhoseLinkedKeyFileIsNotThereIsNotReplaced() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] container = backup(true);
    Path to = folder("to").resolve("book.db");
    makeBook(to, CANARY_LIVE, LIVE_PASSWORD);
    Path elsewhere = folder("elsewhere").resolve("the.keys");
    linkKeyFile(to, elsewhere);
    Files.delete(elsewhere);
    byte[] book = Files.readAllBytes(to);
    Backup.Staged staged = stage(container, PASSWORD, null, to);

    RekeyException e =
        assertThrows(RekeyException.class, () -> Rekey.replaceUnopened(to, staged.keys(), log));

    assertEquals(RekeyException.Reason.SWAP_FAILED, e.reason());
    assertArrayEquals(book, Files.readAllBytes(to));
    assertTrue(Files.isSymbolicLink(KeyFile.pathFor(to)));
    assertEquals(List.of(), KeptBook.all(to, KeptBook.Kind.UNOPENED));
    assertNothingSecret(out.toString(UTF_8));
  }

  /** Neither file is lost, the live book is not held up, and the log names no file. */
  @Test
  void aKeyFileThatCannotFollowItsBookIsReportedAndLeft() throws Exception {
    Path to = folder("to").resolve("book.db");
    makeBook(to, CANARY_LIVE, null);
    Path forGood = to.resolveSibling("book.db.set-aside-20261224T010203004Z");
    Path left = KeyFile.pathFor(to.resolveSibling("book.db.replaced-20261224T010203004Z"));
    Files.write(forGood, WAL);
    Files.writeString(KeyFile.pathFor(forGood), "synthetic, in the way");
    Files.writeString(left, "synthetic, left behind");

    assertEquals(Recovery.NOTHING, Rekey.recover(to, log));

    assertEquals("synthetic, in the way", Files.readString(KeyFile.pathFor(forGood)));
    assertEquals("synthetic, left behind", Files.readString(left));
    assertTrue(out.toString(UTF_8).contains("book.cleanup_failed"));
    assertNothingSecret(out.toString(UTF_8));
  }

  private static void linkKeyFile(Path book, Path elsewhere) throws IOException {
    Files.move(KeyFile.pathFor(book), elsewhere);
    try {
      Files.createSymbolicLink(KeyFile.pathFor(book), elsewhere.toAbsolutePath());
    } catch (IOException | UnsupportedOperationException e) {
      assumeTrue(false, "no symbolic links here");
    }
  }

  /** Only the names this app gives are its own to delete. */
  @Test
  void aFileTheUserNamedLikeAKeptBookIsNotDeleted() throws Exception {
    byte[] container = backup(false);
    Path to = folder("to").resolve("book.db");
    makeBook(to, CANARY_LIVE, null);
    Path theirs = to.resolveSibling("book.db.replaced-mine");
    Path earlier = to.resolveSibling("book.db.replaced-20261224T010203004Z");
    Files.write(theirs, WAL);
    Files.write(earlier, WAL);

    Path kept = Rekey.replaceOpen(to, stage(container, null, null, to).keys(), log);
    Rekey.deleteEarlierKept(to, kept, log);

    assertTrue(Files.exists(theirs));
    assertFalse(Files.exists(earlier));
    assertEquals(
        List.of(kept.getFileName()),
        KeptBook.all(to, KeptBook.Kind.OPEN).stream().map(Path::getFileName).toList());
    assertTrue(out.toString(UTF_8).contains("book.kept_deleted"));
  }

  /** What a file system without hard links gets instead of the second name. */
  @Test
  void theCopyMadeWhereThereAreNoHardLinksIsWholeAndLeavesNoTemporaryFile() throws Exception {
    Path from = folder("from").resolve("book.db");
    makeBook(from, CANARY_LIVE, null);
    Path to = from.resolveSibling("copy.db");
    Path temp = from.resolveSibling("copy.tmp");
    Files.write(temp, WAL);

    KeptBook.copy(from, to, temp);

    assertArrayEquals(Files.readAllBytes(from), Files.readAllBytes(to));
    assertFalse(Files.exists(temp));
  }

  /** Issue #316: a power cut may still undo the restored book's rename or link. */
  @ParameterizedTest(name = "with a key file {0}")
  @ValueSource(booleans = {false, true})
  void aPlainBackupOverADamagedBookWaitsForAKeyFileOnlyIfThereIsOne(boolean hasKeyFile)
      throws Exception {
    Path from = folder("from").resolve("book.db");
    byte[] container = backupOf(from, makeBook(from, CANARY_BACKED_UP, null));
    Path to = folder("to").resolve("book.db");
    Files.writeString(to, "CANARY_DAMAGED_81c3");
    if (hasKeyFile) {
      Files.writeString(KeyFile.pathFor(to), "CANARY_KEYS_81c3");
    }
    Backup.Staged staged = stage(container, null, null, to);
    AtomicInteger syncs = new AtomicInteger();

    RekeyException e =
        assertThrows(
            RekeyException.class,
            () ->
                Rekey.putInPlace(
                    to,
                    staged.keys(),
                    KeptBook.Kind.UNOPENED,
                    log,
                    book -> {
                      // The first is of the name the damaged book is kept under.
                      if (syncs.incrementAndGet() == 2) {
                        throw new IOException();
                      }
                    },
                    step -> {}));

    assertEquals(
        hasKeyFile ? RekeyException.Reason.KEY_FILE_PENDING : RekeyException.Reason.SYNC_FAILED,
        e.reason());
    assertTrue(e.bookReplaced());
    assertEquals(hasKeyFile, Files.exists(KeyFile.pathFor(to)));
    assertEquals(CANARY_BACKED_UP, bookName(to, null));
  }

  @ParameterizedTest(name = "over {0}, encrypted backup {1}, a power cut undoes it {2}")
  @CsvSource({
    "NONE,false,false",
    "NONE,false,true",
    "NONE,true,false",
    "NONE,true,true",
    "PLAIN,false,false",
    "PLAIN,true,false",
    "PLAIN,true,true",
    "ENCRYPTED,false,false",
    "ENCRYPTED,false,true",
    "ENCRYPTED,true,false",
    "ENCRYPTED,true,true"
  })
  void aRestoredBookThatMayNotBeDurableLeavesTheKeyFilesForAStart(
      Live live, boolean encrypted, boolean undone) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path from = folder("from").resolve("book.db");
    byte[] backedUpKey = makeBook(from, CANARY_BACKED_UP, encrypted ? PASSWORD : null);
    byte[] container = backupOf(from, backedUpKey);
    Path to = folder("to").resolve("book.db");
    byte[] liveKey =
        live == Live.NONE
            ? null
            : makeBook(to, CANARY_LIVE, live == Live.ENCRYPTED ? LIVE_PASSWORD : null);
    byte[] liveBook = live == Live.NONE ? null : Files.readAllBytes(to);
    byte[] liveKeys = live == Live.ENCRYPTED ? Files.readAllBytes(KeyFile.pathFor(to)) : null;
    Backup.Staged staged = stage(container, encrypted ? PASSWORD : null, null, to);
    AtomicInteger syncs = new AtomicInteger();

    RekeyException e =
        assertThrows(
            RekeyException.class,
            () ->
                Rekey.putInPlace(
                    to,
                    staged.keys(),
                    live.replaced,
                    log,
                    book -> {
                      // The first sync over a live book is of the name it is kept under.
                      if (syncs.incrementAndGet() == (live == Live.NONE ? 1 : 2)) {
                        throw new IOException();
                      }
                    },
                    step -> {}));

    // With no key file to change, there is nothing to wait for.
    boolean pending = encrypted || live == Live.ENCRYPTED;
    assertEquals(
        pending ? RekeyException.Reason.KEY_FILE_PENDING : RekeyException.Reason.SYNC_FAILED,
        e.reason());
    assertTrue(e.bookReplaced());
    assertEquals(encrypted, Files.exists(Rekey.newKeyFilePathFor(to)));
    assertEquals(live == Live.ENCRYPTED, Files.exists(KeyFile.pathFor(to)));
    if (live == Live.ENCRYPTED) {
      assertArrayEquals(liveKeys, Files.readAllBytes(KeyFile.pathFor(to)));
    }
    if (undone && live == Live.NONE) {
      // The copy kept its own name, unless the file system has no hard links.
      assumeTrue(Files.exists(Rekey.copyPathFor(to)), "needs hard links");
      Files.delete(to);
    } else if (undone) {
      Files.move(to, Rekey.copyPathFor(to));
      Files.write(to, liveBook);
    }

    Rekey.recover(to, log);

    if (!undone) {
      assertEquals(encrypted, Files.exists(KeyFile.pathFor(to)));
      if (encrypted) {
        BookUnlock.withPassword(to, PASSWORD, log).close();
      }
      assertEquals(CANARY_BACKED_UP, bookName(to, backedUpKey));
    } else if (live == Live.NONE) {
      assertFalse(Files.exists(to));
      assertFalse(Files.exists(KeyFile.pathFor(to)));
    } else {
      assertEquals(CANARY_LIVE, bookName(to, liveKey));
      if (live == Live.ENCRYPTED) {
        BookUnlock.withPassword(to, LIVE_PASSWORD, log).close();
      }
    }
    assertFalse(Files.exists(Rekey.copyPathFor(to)));
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(to)));
    assertEquals(Recovery.NOTHING, Rekey.recover(to, log));
    assertNothingSecret(out.toString(UTF_8));
  }

  @Test
  void aKeyFileLeftWithoutItsBookIsSetAsideNotReplaced() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] container = backup(true);
    Path to = folder("to").resolve("book.db");
    byte[] stray = KeyFile.create(BookUnlock.newDataKey(), LIVE_PASSWORD, CHEAP).toJson();
    Files.write(KeyFile.pathFor(to), stray);

    Rekey.publish(to, stage(container, PASSWORD, null, to).keys(), log);

    assertArrayEquals(stray, Files.readAllBytes(Rekey.unusedKeyFilePathFor(to)));
    BookUnlock.withPassword(to, PASSWORD, log).close();
  }

  /** Issue #429: a plain book has no key file, so one at that name is not the restore's to lose. */
  @ParameterizedTest(name = "over {0}, encrypted backup {1}, appears after {2}")
  @CsvSource({
    "PLAIN,true,",
    "PLAIN,true,NEW_KEY_FILE_WRITTEN",
    "PLAIN,true,BOOK_REPLACED",
    "PLAIN,false,",
    "PLAIN,false,BOOK_REPLACED",
    "NONE,true,NEW_KEY_FILE_WRITTEN",
    "NONE,true,BOOK_REPLACED",
    "NONE,false,BOOK_REPLACED"
  })
  void aFileAtTheKeyFilesNameIsSetAsideWhenTheOldBookHadNoKeyFile(
      Live live, boolean encrypted, Step appears) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] container = backup(encrypted);
    Path to = folder("to").resolve("book.db");
    if (live == Live.PLAIN) {
      makeBook(to, CANARY_LIVE, null);
    }
    Backup.Staged staged = stage(container, encrypted ? PASSWORD : null, null, to);
    byte[] stray = KeyFile.create(BookUnlock.newDataKey(), LIVE_PASSWORD, CHEAP).toJson();
    if (appears == null) {
      Files.write(KeyFile.pathFor(to), stray);
    }

    Rekey.putInPlace(
        to,
        staged.keys(),
        live.replaced,
        log,
        step -> {
          if (step == appears) {
            try {
              Files.write(KeyFile.pathFor(to), stray);
            } catch (IOException e) {
              throw new AssertionError(e);
            }
          }
        });

    assertArrayEquals(stray, Files.readAllBytes(Rekey.unusedKeyFilePathFor(to)));
    assertEquals(encrypted, Files.exists(KeyFile.pathFor(to)));
    if (encrypted) {
      BookUnlock.withPassword(to, PASSWORD, log).close();
    } else {
      assertEquals(CANARY_BACKED_UP, bookName(to, null));
    }
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(to)));
    assertEquals(Recovery.NOTHING, Rekey.recover(to, log));
    String logged = out.toString(UTF_8);
    assertTrue(logged.contains("book.key_file_unused"));
    assertNothingSecret(logged);
  }

  @ParameterizedTest(name = "encrypted backup {0}")
  @CsvSource({"true", "false"})
  void restoringOverAnEncryptedBookLeavesNoCopyOfItsKeyFile(boolean encrypted) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] container = backup(encrypted);
    Path to = folder("to").resolve("book.db");
    makeBook(to, CANARY_LIVE, LIVE_PASSWORD);

    Rekey.replaceOpen(to, stage(container, encrypted ? PASSWORD : null, null, to).keys(), log);

    assertEquals(encrypted, Files.exists(KeyFile.pathFor(to)));
    assertFalse(Files.exists(Rekey.unusedKeyFilePathFor(to)));
    assertFalse(out.toString(UTF_8).contains("book.key_file_unused"));
  }

  /** Both ways a book can be there: seen at once, or only by the link that takes the name. */
  @ParameterizedTest(name = "encrypted backup {0}, only once the key file is written {1}")
  @CsvSource({"false,false", "true,false", "true,true"})
  void aBookThatAppearsInTheEmptyPlaceMeanwhileIsNotReplaced(boolean encrypted, boolean late)
      throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] container = backup(encrypted);
    Path to = folder("to").resolve("book.db");
    Backup.Staged staged = stage(container, encrypted ? PASSWORD : null, null, to);
    if (!late) {
      makeBook(to, CANARY_LIVE, null);
    }

    RekeyException e =
        assertThrows(
            RekeyException.class,
            () ->
                Rekey.putInPlace(
                    to,
                    staged.keys(),
                    null,
                    log,
                    step -> {
                      if (late && step == Step.NEW_KEY_FILE_WRITTEN) {
                        try {
                          makeBook(to, CANARY_LIVE, null);
                        } catch (Exception x) {
                          throw new AssertionError(x);
                        }
                      }
                    }));

    assertEquals(RekeyException.Reason.BOOK_EXISTS, e.reason());
    assertFalse(e.bookReplaced());
    assertEquals(CANARY_LIVE, bookName(to, null));
    assertFalse(Files.exists(KeyFile.pathFor(to)));
    assertFalse(Files.exists(Rekey.copyPathFor(to)));
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(to)));
    assertNothingSecret(out.toString(UTF_8));
  }

  /** The copy's name could not be dropped, and the app went on: the next copy must not undo it. */
  @Test
  void aSecondLinkLeftToTheBookDoesNotUndoItsPendingKeyFile() throws Exception {
    Path to = folder("to").resolve("book.db");
    makeBook(to, CANARY_LIVE, null);
    try {
      Files.createLink(Rekey.copyPathFor(to), to);
    } catch (IOException | UnsupportedOperationException e) {
      assumeTrue(false, "needs hard links");
    }
    Files.write(Rekey.newKeyFilePathFor(to), new byte[] {1});

    assertThrows(IOException.class, () -> Rekey.clearCopy(to));

    assertTrue(Files.exists(Rekey.newKeyFilePathFor(to)));
    assertFalse(Files.exists(Rekey.copyPathFor(to)));
    assertEquals(CANARY_LIVE, bookName(to, null));
  }

  @Test
  void theBackupsStreamIsClosed() throws Exception {
    byte[] container = backup(false);
    Path to = folder("to").resolve("book.db");
    boolean[] closed = new boolean[1];
    InputStream in =
        new ByteArrayInputStream(container) {
          @Override
          public void close() {
            closed[0] = true;
          }
        };

    Backup.stage(() -> in, BACKUP_PASSWORD, null, null, to, log);

    assertTrue(closed[0]);
  }

  // ---- the smallest heap -----------------------------------------------------------------------

  /** As {@link DefaultUnlockHeapTest}: the container and the key file both at their own cost. */
  @Test
  void aBackupAndAnExportAreMadeAndRestoredInTheSmallestSupportedHeap() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path output = tmp.resolve("child.txt");
    Process p =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + DefaultUnlockHeapTest.HEAP,
                "-cp",
                System.getProperty("java.class.path"),
                Child.class.getName(),
                folder("child").toString())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    boolean finished = p.waitFor(120, TimeUnit.SECONDS);
    if (!finished) {
      p.destroyForcibly();
    }
    String text = Files.readString(output, UTF_8);
    assertTrue(finished, "the child JVM did not finish");
    assertEquals(0, p.exitValue(), text);
    assertTrue(text.contains(Child.OK), text);
  }

  /** Runs in the child JVM. Prints only a fixed marker. */
  static final class Child {
    private static final String OK = "BACKUP_RESTORE_OK";

    public static void main(String[] args) throws IOException {
      Log log = Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, UTF_8));
      Path folder = Path.of(args[0]);
      Path from = folder.resolve("from.db");
      byte[] key = BookUnlock.newDataKey();
      KeyFile keys = KeyFile.create(key, PASSWORD);
      List<Path> made;
      try (Book b = Book.create(from, key, log)) {
        BookSetup.create(b.dsl(), CANARY_BACKED_UP, "AUD", "en");
        made =
            List.of(
                Backup.make(b, keys, BACKUP_PASSWORD, NO_LIMIT, folder, log),
                Backup.export(b, keys, BACKUP_PASSWORD, NO_LIMIT, folder, log));
      }
      for (Path file : made) {
        Path to = folder.resolve("to-" + file.getFileName());
        Backup.Source source = () -> Files.newInputStream(file);
        Rekey.publish(
            to, Backup.stage(source, BACKUP_PASSWORD, PASSWORD, null, to, log).keys(), log);
        if (!Book.keyOpens(to, key)) {
          System.exit(2);
        }
      }
      System.out.println(OK);
    }
  }
}

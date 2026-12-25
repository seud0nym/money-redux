package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import com.exceptionfactory.jagged.FileKey;
import com.exceptionfactory.jagged.RecipientStanza;
import com.exceptionfactory.jagged.RecipientStanzaReader;
import com.exceptionfactory.jagged.RecipientStanzaWriter;
import com.exceptionfactory.jagged.UnsupportedRecipientStanzaException;
import com.exceptionfactory.jagged.framework.stream.StandardDecryptingChannelFactory;
import com.exceptionfactory.jagged.framework.stream.StandardEncryptingChannelFactory;
import com.exceptionfactory.jagged.scrypt.ScryptRecipientStanzaReaderFactory;
import com.exceptionfactory.jagged.scrypt.ScryptRecipientStanzaWriterFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.db.DefaultSchema;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.CharBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.crypto.AEADBadTagException;
import javax.sql.DataSource;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * A full backup or a portable export of a book, and the restore of either (docs/schema-design.md
 * D13, D18.7).
 *
 * <p>A backup is an {@code age} v1 file with a passphrase (scrypt) recipient, the backup password.
 * Inside is a zip of, in this order: {@code manifest.json}; for an encrypted book {@code
 * book.keys}, its key file; and {@code book.db}, the book's file byte for byte ({@link
 * Book#copyTo}), still encrypted with its own key. So the backup password opens the container, and
 * the book password or the recovery key opens the book.
 *
 * <p>An export is the same container, but instead of the book's file it holds the rows as JSON, one
 * file for each table ({@link ExportTables}). So the export password alone protects them, also
 * those of an encrypted book, and other programs can read them. A restore makes a new book of them:
 * an encrypted book's with the data key it had, which its password or recovery key gives, so that
 * its key file and what is encrypted under that key (D11) still work.
 *
 * <p>{@link #stage} opens either, checks all of it and leaves the book, brought up to the current
 * schema, at {@code <book>.rekey}: the live book is not touched. {@link Rekey#replaceOpen} then
 * puts it in place with the re-key's swap, so a crash at any step is recovered at the next start.
 *
 * <p>Passwords and keys are only read; the caller zeroes them.
 */
public final class Backup {

  /** The version of what is inside the container. */
  static final int FORMAT_VERSION = 1;

  /** What a container holds, by its name in the manifest. */
  enum Kind {
    /** The book's file. */
    FULL("full"),
    /** Its rows, as JSON. */
    EXPORT("export");

    private final String text;

    Kind(String text) {
      this.text = text;
    }
  }

  static final String MANIFEST_ENTRY = "manifest.json";
  static final String KEYS_ENTRY = "book.keys";
  static final String BOOK_ENTRY = "book.db";

  /** A table's file in an export: {@code tables/<table>.json}. */
  private static final Pattern TABLE_ENTRY = Pattern.compile("tables/([a-z0-9_]+)\\.json");

  /**
   * scrypt's cost, as a power of two: 64 MiB of memory, as much as Argon2id takes for the book
   * password. The {@code age} program's own default, 18, takes 256 MiB: a backup made on a large
   * machine could then not be restored on a server with the smallest heap the app supports (D18.2).
   */
  static final int WORK_FACTOR = 16;

  /** scrypt's memory is 128 × r × N bytes, with age's r of 8. */
  private static final long SCRYPT_BYTES_PER_N = 1024;

  /** A costlier container (made by another program) must fit in this share of the heap. */
  private static final int HEAP_SHARE = 4;

  /** An age file with one passphrase recipient, up to its work factor. */
  private static final Pattern AGE_SCRYPT =
      Pattern.compile("\\Aage-encryption\\.org/v1\n-> scrypt [A-Za-z0-9+/]{22} ([1-9][0-9]?)\n");

  /** What a restore leaves free on the book's disk, whatever size a backup says its book has. */
  private static final long DISK_MARGIN_BYTES = 64L * 1024 * 1024;

  /** SQLite's own limit to a database, 2^32 - 2. */
  private static final long MAX_PAGES = 4_294_967_294L;

  private static final int AGE_PREFIX_BYTES = 128;
  private static final int MAX_SMALL_ENTRY_BYTES = 64 * 1024;
  private static final int BUFFER_BYTES = 64 * 1024;

  private static final ObjectMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private Backup() {}

  /**
   * What a book says of itself, the same before a backup and after: its id (null before it has a
   * {@code book} row), its schema version, and the rows of each {@code v_chk_*} view. A view may
   * hold rows in a sound book (an import's known differences), so a restore compares, not refuses.
   */
  record Summary(String bookUid, int schemaVersion, Map<String, Long> checks) {}

  /**
   * @param rows how many rows a table's file has; null for any other file
   */
  private record FileEntry(long size, String sha256, Long rows) {}

  /**
   * @param keyCheck {@link KeyFile#keyCheck} of an encrypted book's data key, in an export; else
   *     null
   * @param files in the container's order
   */
  private record Manifest(
      Kind kind,
      boolean encrypted,
      byte[] keyCheck,
      Summary summary,
      Map<String, FileEntry> files) {}

  /** A backup or an export to restore. Opened again for each reading: an export is read twice. */
  @FunctionalInterface
  public interface Source {
    InputStream open() throws IOException;
  }

  /** Writes what comes after the manifest and the key file. */
  @FunctionalInterface
  private interface Contents {
    void writeTo(ZipOutputStream zip) throws IOException;
  }

  /**
   * A checked book from a backup, waiting at {@code <book>.rekey}.
   *
   * @param dataKey the book's data key, the caller's to zero; null for a plain book
   * @param keys its key file; null for a plain book
   */
  public record Staged(byte[] dataKey, KeyFile keys) {
    @Override
    public String toString() {
      return "Staged[]";
    }
  }

  // ---- make a backup ----------------------------------------------------------------------------

  /**
   * Makes a full backup of the open book as a new, owner-only file in {@code folder}. The copy of
   * the book is made in the same folder, checked (a damaged book is not backed up as if it were
   * sound), and deleted once it is in the container.
   *
   * @param keys the book's key file, or null for a plain book
   * @param password the backup password, as {@link PasswordKey#utf8Nfc}
   * @param maxBytes the largest backup a restore accepts
   * @return the backup, the caller's to delete
   * @throws BackupException {@code CHECK_FAILED}, {@code TOO_LARGE} or {@code WRITE_FAILED}; no
   *     file is left
   */
  public static Path make(
      Book book, KeyFile keys, byte[] password, long maxBytes, Path folder, Log log) {
    return make(Kind.FULL, book, keys, password, maxBytes, folder, log);
  }

  /** Makes a portable export of the open book: as {@link #make}, with the export password. */
  public static Path export(
      Book book, KeyFile keys, byte[] password, long maxBytes, Path folder, Log log) {
    return make(Kind.EXPORT, book, keys, password, maxBytes, folder, log);
  }

  private static Path make(
      Kind kind, Book book, KeyFile keys, byte[] password, long maxBytes, Path folder, Log log) {
    String name = "backup-" + UUID.randomUUID();
    Path copy = folder.resolve(name + ".db");
    Path target = folder.resolve(name + ".age");
    boolean done = false;
    try {
      book.copyTo(copy);
      // Without the users' wraps: a backup is kept for years, and would let the sign-in password of
      // someone removed since, or one they have replaced, be guessed at.
      byte[] keyJson = keys == null ? null : keys.keepingUsers(Set.of()).toJson();
      DataSource check = book.checkOfCopy(copy);
      try {
        Summary summary = summarise(check);
        if (kind == Kind.FULL) {
          writeBook(target, password, summary, keyJson, copy);
        } else {
          writeTables(target, password, summary, keyJson, check);
        }
      } finally {
        ConnectionFactory.forget(check);
      }
      if (Files.size(target) > maxBytes) {
        throw new BackupException(BackupException.Reason.TOO_LARGE);
      }
      done = true;
      log.event(kind == Kind.FULL ? Code.BOOK_BACKED_UP : Code.BOOK_EXPORTED).emit();
      return target;
    } catch (BackupException e) {
      throw fail(log, Code.BOOK_BACKUP_FAILED, e);
    } catch (IOException | GeneralSecurityException | SQLException | RuntimeException e) {
      throw fail(
          log,
          Code.BOOK_BACKUP_FAILED,
          new BackupException(BackupException.Reason.WRITE_FAILED, e));
    } finally {
      // The copy, and what the check of it may have left beside it.
      Book.discard(copy, log);
      if (!done) {
        discard(target, log);
      }
    }
  }

  private static void writeBook(
      Path target, byte[] password, Summary summary, byte[] keyJson, Path copy)
      throws IOException, GeneralSecurityException {
    Map<String, FileEntry> files = new LinkedHashMap<>();
    files.put(BOOK_ENTRY, entry(out -> Files.copy(copy, out)));
    byte[] manifest = manifest(Kind.FULL, summary, keyJson, null, files);
    // An encrypted book does not compress.
    int level = keyJson != null ? Deflater.NO_COMPRESSION : Deflater.BEST_SPEED;
    writeContainer(
        target,
        password,
        manifest,
        keyJson,
        level,
        zip -> {
          zip.putNextEntry(new ZipEntry(BOOK_ENTRY));
          Files.copy(copy, zip);
        });
  }

  /**
   * The rows are read twice, first for the manifest, which comes before them: nothing changes the
   * copy meanwhile, and so the JSON is never in a file in clear.
   */
  private static void writeTables(
      Path target, byte[] password, Summary summary, byte[] keyJson, DataSource copy)
      throws IOException, GeneralSecurityException, SQLException {
    byte[] keyCheck = null;
    byte[] dataKey = ConnectionFactory.keyOf(copy);
    if (dataKey != null) {
      try {
        keyCheck = KeyFile.keyCheck(dataKey);
      } finally {
        Arrays.fill(dataKey, (byte) 0);
      }
    }
    try (Connection connection = copy.getConnection()) {
      DSLContext dsl = DSL.using(connection, SQLDialect.SQLITE);
      List<ExportTables.Table> tables = ExportTables.of(dsl);
      Map<String, FileEntry> files = new LinkedHashMap<>();
      for (ExportTables.Table table : tables) {
        long[] rows = new long[1];
        FileEntry file = entry(out -> rows[0] = ExportTables.write(dsl, table, out));
        files.put(tableEntry(table.name()), new FileEntry(file.size(), file.sha256(), rows[0]));
      }
      writeContainer(
          target,
          password,
          manifest(Kind.EXPORT, summary, keyJson, keyCheck, files),
          keyJson,
          Deflater.BEST_SPEED,
          zip -> {
            for (ExportTables.Table table : tables) {
              zip.putNextEntry(new ZipEntry(tableEntry(table.name())));
              ExportTables.write(dsl, table, zip);
            }
          });
    }
  }

  private static String tableEntry(String table) {
    return "tables/" + table + ".json";
  }

  private static void writeContainer(
      Path target, byte[] password, byte[] manifest, byte[] keyJson, int level, Contents contents)
      throws IOException, GeneralSecurityException {
    var recipient =
        ScryptRecipientStanzaWriterFactory.newRecipientStanzaWriter(password, WORK_FACTOR);
    try (var file = OwnerOnly.createAndOpen(target);
        var age = encrypting(file, recipient);
        var zip = new ZipOutputStream(Channels.newOutputStream(age), StandardCharsets.UTF_8)) {
      zip.setLevel(level);
      zip.putNextEntry(new ZipEntry(MANIFEST_ENTRY));
      zip.write(manifest);
      if (keyJson != null) {
        zip.putNextEntry(new ZipEntry(KEYS_ENTRY));
        zip.write(keyJson);
      }
      contents.writeTo(zip);
      zip.closeEntry();
    }
  }

  /** Writes the container's header, which is where scrypt takes its memory: one at a time. */
  private static WritableByteChannel encrypting(
      WritableByteChannel file, RecipientStanzaWriter recipient)
      throws IOException, GeneralSecurityException {
    PasswordKey.MEMORY.lock();
    try {
      return new StandardEncryptingChannelFactory().newEncryptingChannel(file, List.of(recipient));
    } finally {
      PasswordKey.MEMORY.unlock();
    }
  }

  // ---- open a backup ----------------------------------------------------------------------------

  /**
   * Opens a backup or an export, checks all of it, and leaves its book at {@code <book>.rekey},
   * brought up to the current schema, ready for {@link Rekey#replaceOpen}. Nothing else changes. On
   * any failure the copy is deleted.
   *
   * <p>An export is read to its end, and its hashes and rows checked, before the first row is
   * stored. The second reading stores them, and by then the id of every row is known.
   *
   * @param source the backup or export; every stream it gives is closed
   * @param backupPassword as {@link PasswordKey#utf8Nfc}
   * @param bookPassword the password of the book in the backup, likewise, or null
   * @param recoveryKey its typed recovery key, or null; neither is looked at for a plain book
   * @throws BackupException with its reason
   */
  public static Staged stage(
      Source source,
      byte[] backupPassword,
      byte[] bookPassword,
      char[] recoveryKey,
      Path bookFile,
      Log log) {
    Path copy = Rekey.copyPathFor(bookFile);
    byte[] dataKey = null;
    boolean copying = false;
    boolean done = false;
    try (Opener opener = new Opener(backupPassword)) {
      Manifest manifest;
      KeyFile keys = null;
      try (Container in = open(source, opener)) {
        ZipInputStream zip = in.zip();
        manifest = parseManifest(smallEntry(zip, MANIFEST_ENTRY));
        if (manifest.summary().schemaVersion() > Book.latestSchemaVersion()) {
          throw new BackupException(BackupException.Reason.TOO_NEW);
        }
        if (manifest.encrypted()) {
          byte[] json = smallEntry(zip, KEYS_ENTRY);
          requireMatch(manifest, KEYS_ENTRY, json.length, sha256().digest(json));
          keys = parseKeys(json);
          dataKey = dataKey(keys, bookPassword, recoveryKey);
          if (manifest.kind() == Kind.EXPORT
              && !MessageDigest.isEqual(KeyFile.keyCheck(dataKey), manifest.keyCheck())) {
            throw new BackupException(otherKey(recoveryKey != null));
          }
        }
        try {
          Rekey.clearCopy(bookFile);
          Book.createRekeyFile(copy);
          copying = true;
          long free = Files.getFileStore(copy).getUsableSpace();
          // Before it fills the disk for the live book too. A file system may not know: 0. What an
          // export's rows will take is not known yet: see limit.
          if (manifest.kind() == Kind.FULL
              && free > 0
              && !fits(manifest, free - DISK_MARGIN_BYTES)) {
            throw new BackupException(BackupException.Reason.WRITE_FAILED);
          }
        } catch (IOException e) {
          throw new BackupException(BackupException.Reason.WRITE_FAILED, e);
        }
        if (manifest.kind() == Kind.FULL) {
          unpackBook(zip, manifest, copy);
          requireEnd(in);
        } else {
          makeBook(in, () -> open(source, opener), manifest, copy, dataKey, log);
        }
      }
      check(copy, manifest, dataKey, recoveryKey != null);
      migrate(copy, dataKey, log);
      done = true;
      return new Staged(dataKey, keys);
    } catch (BackupException e) {
      throw fail(log, Code.BOOK_RESTORE_FAILED, e);
    } catch (RuntimeException e) {
      // jagged, java.util.zip or a check over a file that is not what it says it is.
      throw fail(
          log, Code.BOOK_RESTORE_FAILED, new BackupException(BackupException.Reason.INVALID, e));
    } finally {
      if (!done) {
        if (dataKey != null) {
          Arrays.fill(dataKey, (byte) 0);
        }
        if (copying) {
          Rekey.removeCopy(copy, log);
        }
      }
    }
  }

  /** Deletes the copy {@link #stage} left, when it is not to be put in place after all. */
  public static void unstage(Path bookFile, Log log) {
    Rekey.removeCopy(Rekey.copyPathFor(bookFile), log);
  }

  private static boolean fits(Manifest manifest, long room) {
    long left = room;
    for (FileEntry file : manifest.files().values()) {
      if (file.size() > left) {
        return false;
      }
      left -= file.size();
    }
    return true;
  }

  /**
   * Opens one container, as often as it is read, with its password. scrypt runs for the first
   * opening only, since it is slow by design and takes much memory.
   */
  private static final class Opener implements RecipientStanzaReader, AutoCloseable {
    private final byte[] password;
    private byte[] fileKey;

    Opener(byte[] password) {
      this.password = password;
    }

    /** jagged destroys the key it is given, so it always gets one of its own. */
    @Override
    public FileKey getFileKey(Iterable<RecipientStanza> stanzas) throws GeneralSecurityException {
      if (fileKey == null) {
        FileKey derived =
            ScryptRecipientStanzaReaderFactory.newRecipientStanzaReader(password)
                .getFileKey(stanzas);
        fileKey = derived.getEncoded();
        derived.destroy();
      }
      return new FileKey(fileKey.clone());
    }

    @Override
    public void close() {
      if (fileKey != null) {
        Arrays.fill(fileKey, (byte) 0);
      }
    }
  }

  /**
   * An opened container.
   *
   * @param plain what is inside it
   */
  private record Container(InputStream plain, ZipInputStream zip) implements AutoCloseable {
    /** Closes the source's stream too. A failure is that stream's: the server's own file. */
    @Override
    public void close() {
      try {
        zip.close();
      } catch (IOException e) {
        throw new BackupException(BackupException.Reason.WRITE_FAILED, e);
      }
    }
  }

  private static Container open(Source source, Opener opener) {
    InputStream in;
    try {
      in = source.open();
    } catch (IOException e) {
      throw new BackupException(BackupException.Reason.WRITE_FAILED, e);
    }
    try {
      InputStream plain = decrypt(in, opener);
      return new Container(plain, new ZipInputStream(plain, StandardCharsets.UTF_8));
    } catch (RuntimeException e) {
      try {
        in.close();
      } catch (IOException closing) {
        e.addSuppressed(closing);
      }
      throw e;
    }
  }

  private static InputStream decrypt(InputStream in, Opener opener) {
    try {
      BufferedInputStream buffered = new BufferedInputStream(in, BUFFER_BYTES);
      buffered.mark(AGE_PREFIX_BYTES);
      byte[] prefix = buffered.readNBytes(AGE_PREFIX_BYTES);
      buffered.reset();
      requireAffordable(prefix, Runtime.getRuntime().maxMemory());
      // Reads the header, which is where scrypt takes its memory: one at a time.
      PasswordKey.MEMORY.lock();
      try {
        return Channels.newInputStream(
            new StandardDecryptingChannelFactory()
                .newDecryptingChannel(Channels.newChannel(buffered), List.of(opener)));
      } finally {
        PasswordKey.MEMORY.unlock();
      }
    } catch (UnsupportedRecipientStanzaException e) {
      // The one recipient is there (checked above), so a failed tag is the password.
      boolean wrong =
          Arrays.stream(e.getSuppressed()).anyMatch(s -> s instanceof AEADBadTagException);
      throw new BackupException(
          wrong ? BackupException.Reason.PASSWORD_WRONG : BackupException.Reason.INVALID, e);
    } catch (IOException | GeneralSecurityException e) {
      throw new BackupException(BackupException.Reason.INVALID, e);
    }
  }

  /**
   * The file must be an age file with a passphrase, whose scrypt cost this heap can hold: checked
   * before anything is derived, so a file cannot make a restore run out of memory. The app's own
   * cost is always tried, as for {@link PasswordKey.Params#affordable}.
   */
  static void requireAffordable(byte[] prefix, long maxHeapBytes) {
    Matcher m = AGE_SCRYPT.matcher(new String(prefix, StandardCharsets.US_ASCII));
    if (!m.find()) {
      throw new BackupException(BackupException.Reason.INVALID);
    }
    int workFactor = Integer.parseInt(m.group(1));
    if (workFactor > WORK_FACTOR
        && (workFactor > 30 || (SCRYPT_BYTES_PER_N << workFactor) > maxHeapBytes / HEAP_SHARE)) {
      throw new BackupException(BackupException.Reason.INVALID);
    }
  }

  private static byte[] smallEntry(ZipInputStream zip, String name) {
    try {
      requireEntry(zip, name);
      byte[] bytes = zip.readNBytes(MAX_SMALL_ENTRY_BYTES + 1);
      if (bytes.length > MAX_SMALL_ENTRY_BYTES) {
        throw new BackupException(BackupException.Reason.INVALID);
      }
      return bytes;
    } catch (IOException e) {
      throw new BackupException(BackupException.Reason.INVALID, e);
    }
  }

  private static void requireEntry(ZipInputStream zip, String name) throws IOException {
    ZipEntry entry = zip.getNextEntry();
    if (entry == null || !name.equals(entry.getName())) {
      throw new BackupException(BackupException.Reason.INVALID);
    }
  }

  private static KeyFile parseKeys(byte[] json) {
    try {
      return KeyFile.parse(json);
    } catch (BookKeyException e) {
      throw new BackupException(BackupException.Reason.INVALID, e);
    }
  }

  /** The book's data key: from the backup's own key file, or the recovery key itself (D18.3). */
  private static byte[] dataKey(KeyFile keys, byte[] bookPassword, char[] recoveryKey) {
    if (bookPassword == null && recoveryKey == null) {
      throw new BackupException(BackupException.Reason.BOOK_SECRET_NEEDED);
    }
    try {
      return bookPassword != null
          ? keys.unwrap(KeyFile.PASSWORD, bookPassword)
          : RecoveryKey.parse(CharBuffer.wrap(recoveryKey));
    } catch (BookKeyException e) {
      throw new BackupException(
          switch (e.reason()) {
            case UNLOCK_FAILED -> BackupException.Reason.BOOK_SECRET_WRONG;
            case RECOVERY_KEY_INVALID -> BackupException.Reason.RECOVERY_KEY_INVALID;
            default -> BackupException.Reason.KEY_FILE_INVALID;
          },
          e);
    }
  }

  /** A right secret, by its own check, whose key is another book's: which of the two is wrong. */
  private static BackupException.Reason otherKey(boolean byRecoveryKey) {
    return byRecoveryKey
        ? BackupException.Reason.BOOK_SECRET_WRONG
        : BackupException.Reason.KEY_FILE_INVALID;
  }

  /** What is done with each table's file of an export. */
  @FunctionalInterface
  private interface TableReader {
    void read(String table, InputStream file) throws IOException;
  }

  /** Reads every table's file, in the manifest's order, and checks its size and hash. */
  private static void readTables(ZipInputStream zip, Manifest manifest, TableReader reader) {
    try {
      for (Map.Entry<String, FileEntry> file : manifest.files().entrySet()) {
        Matcher name = TABLE_ENTRY.matcher(file.getKey());
        if (!name.matches()) {
          // The key file, already read.
          continue;
        }
        requireEntry(zip, file.getKey());
        Measured measured = new Measured(zip, file.getValue().size());
        reader.read(name.group(1), measured);
        measured.transferTo(OutputStream.nullOutputStream());
        requireMatch(manifest, file.getKey(), measured.size, measured.digest.digest());
      }
    } catch (IOException e) {
      throw new BackupException(BackupException.Reason.INVALID, e);
    }
  }

  /**
   * An entry's bytes, hashed and counted as they are read, and no more of them than it should have.
   */
  private static final class Measured extends InputStream {
    private final InputStream in;
    private final long limit;
    private final MessageDigest digest = sha256();
    private long size;

    Measured(InputStream in, long limit) {
      this.in = in;
      this.limit = limit;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      int n = in.read(buffer, offset, length);
      if (n > 0) {
        size += n;
        if (size > limit) {
          throw new BackupException(BackupException.Reason.INVALID);
        }
        digest.update(buffer, offset, n);
      }
      return n;
    }
  }

  /**
   * Makes the book of an export in its empty, owner-only copy: the tables of the schema version it
   * was exported from, then its rows, all or none. Its triggers and constraints check them as they
   * check the app's own.
   *
   * @param first the export, read up to its tables' files; read to its end here
   * @param again opens it a second time
   */
  private static void makeBook(
      Container first,
      Supplier<Container> again,
      Manifest manifest,
      Path copy,
      byte[] dataKey,
      Log log) {
    try {
      Book.createAt(copy, dataKey, manifest.summary().schemaVersion(), log).close();
      Path ids = Rekey.idsPathFor(copy);
      try {
        Book.createRekeyFile(ids);
      } catch (IOException e) {
        throw new BackupException(BackupException.Reason.WRITE_FAILED, e);
      }
      try (Connection connection = ConnectionFactory.forLoading(copy, dataKey)) {
        DSLContext dsl = DSL.using(connection, SQLDialect.SQLITE);
        Map<String, ExportTables.Table> tables = new HashMap<>();
        ExportTables.of(dsl).forEach(t -> tables.put(tableEntry(t.name()), t));
        Set<String> files = new HashSet<>(manifest.files().keySet());
        files.remove(KEYS_ENTRY);
        if (!tables.keySet().equals(files)) {
          throw new BackupException(BackupException.Reason.INVALID);
        }
        ExportTables.attachIds(dsl, ids);
        limit(dsl, "ids", copy);
        dsl.transaction(tx -> scan(tx.dsl(), first, manifest));
        limit(dsl, "main", copy);
        try (Container in = again.get()) {
          smallEntry(in.zip(), MANIFEST_ENTRY);
          if (manifest.encrypted()) {
            smallEntry(in.zip(), KEYS_ENTRY);
          }
          dsl.transaction(
              tx -> {
                // Raw SQL: jOOQ has no PRAGMA. Until the commit, a row may refer to a later one.
                tx.dsl().execute("pragma defer_foreign_keys = on");
                readTables(
                    in.zip(),
                    manifest,
                    (table, file) ->
                        ExportTables.load(tx.dsl(), tables.get(tableEntry(table)), file));
              });
        }
        for (Map.Entry<String, ExportTables.Table> table : tables.entrySet()) {
          long rows = dsl.fetchCount(DSL.table(DSL.name(table.getValue().name())));
          if (rows != manifest.files().get(table.getKey()).rows()) {
            throw new BackupException(BackupException.Reason.CHECK_FAILED);
          }
        }
      }
      Rekey.removeCopySidecars(copy);
    } catch (DataAccessException e) {
      throw new BackupException(
          diskFailed(e) ? BackupException.Reason.WRITE_FAILED : BackupException.Reason.CHECK_FAILED,
          e);
    } catch (BookException | IOException | SQLException e) {
      throw new BackupException(BackupException.Reason.MIGRATION_FAILED, e);
    }
  }

  /** The first reading: checks every file, and notes the id each row will have. */
  private static void scan(DSLContext tx, Container in, Manifest manifest) {
    readTables(
        in.zip(),
        manifest,
        (table, file) -> {
          if (ExportTables.scan(tx, table, file)
              != manifest.files().get(tableEntry(table)).rows()) {
            throw new BackupException(BackupException.Reason.INVALID);
          }
        });
    requireEnd(in);
  }

  /**
   * Lets a database of the connection grow no further than leaves the live book its margin on the
   * disk. The rows' sizes in a database are not known from those in the export, so SQLite keeps to
   * it as it writes, and fails with {@code SQLITE_FULL}.
   */
  private static void limit(DSLContext dsl, String schema, Path copy) throws IOException {
    long free = Files.getFileStore(copy).getUsableSpace();
    // A file system may not know: 0.
    if (free > 0) {
      limit(dsl, schema, free - DISK_MARGIN_BYTES);
    }
  }

  static void limit(DSLContext dsl, String schema, long room) {
    if (room <= 0) {
      throw new BackupException(BackupException.Reason.WRITE_FAILED);
    }
    // Raw SQL: jOOQ has no PRAGMA.
    long pageSize = ((Number) dsl.fetchValue("pragma " + schema + ".page_size")).longValue();
    long pages = ((Number) dsl.fetchValue("pragma " + schema + ".page_count")).longValue();
    long most = Math.min(pages + room / pageSize, MAX_PAGES);
    dsl.fetch("pragma " + schema + ".max_page_count = " + most);
  }

  /** SQLite's result codes for a failure to read or write the file, and for a full disk. */
  private static final Set<Integer> DISK_CODES = Set.of(10, 13);

  static boolean diskFailed(DataAccessException e) {
    // A batch's failure wraps that of its statement.
    for (Throwable t = e; t != null; t = t.getCause()) {
      // The low byte is the result code; the rest says more of it.
      if (t instanceof SQLException s && DISK_CODES.contains(s.getErrorCode() & 0xff)) {
        return true;
      }
    }
    return false;
  }

  /** Writes the book into its empty, owner-only copy, no further than the size it should have. */
  private static void unpackBook(ZipInputStream zip, Manifest manifest, Path copy) {
    MessageDigest digest = sha256();
    long limit = manifest.files().get(BOOK_ENTRY).size();
    long size = 0;
    try (OutputStream out =
        Files.newOutputStream(copy, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
      try {
        requireEntry(zip, BOOK_ENTRY);
      } catch (IOException e) {
        throw new BackupException(BackupException.Reason.INVALID, e);
      }
      byte[] buffer = new byte[BUFFER_BYTES];
      while (true) {
        int n;
        try {
          n = zip.read(buffer);
        } catch (IOException e) {
          throw new BackupException(BackupException.Reason.INVALID, e);
        }
        if (n < 0) {
          break;
        }
        size += n;
        if (size > limit) {
          throw new BackupException(BackupException.Reason.INVALID);
        }
        digest.update(buffer, 0, n);
        out.write(buffer, 0, n);
      }
    } catch (IOException e) {
      throw new BackupException(BackupException.Reason.WRITE_FAILED, e);
    }
    requireMatch(manifest, BOOK_ENTRY, size, digest.digest());
  }

  /** To the end: the container's last chunk says that nothing was cut off. */
  private static void requireEnd(Container in) {
    try {
      if (in.zip().getNextEntry() != null) {
        throw new BackupException(BackupException.Reason.INVALID);
      }
      in.plain().transferTo(OutputStream.nullOutputStream());
    } catch (IOException e) {
      throw new BackupException(BackupException.Reason.INVALID, e);
    }
  }

  /** The unpacked book opens with its key and says of itself what the manifest says. */
  private static void check(Path copy, Manifest manifest, byte[] dataKey, boolean byRecoveryKey) {
    try {
      if (Book.encryptedOnDisk(copy) != manifest.encrypted()) {
        throw new BackupException(BackupException.Reason.INVALID);
      }
      if (dataKey != null && !Book.keyOpens(copy, dataKey)) {
        // The hash is right, so the book is not damaged: it is the key that is another book's.
        throw new BackupException(otherKey(byRecoveryKey));
      }
    } catch (BookException e) {
      throw new BackupException(BackupException.Reason.INVALID, e);
    }
    DataSource check = ConnectionFactory.checkOf(copy, dataKey);
    try {
      if (!summarise(check).equals(manifest.summary())) {
        throw new BackupException(BackupException.Reason.CHECK_FAILED);
      }
    } finally {
      ConnectionFactory.forget(check);
    }
  }

  /** Before the live book is replaced, so a book that cannot be migrated never replaces it. */
  private static void migrate(Path copy, byte[] dataKey, Log log) {
    try {
      try (Book migrated = Book.open(copy, dataKey, log)) {
        requireEveryTable(migrated.dsl());
      }
      Rekey.removeCopySidecars(copy);
    } catch (BookException | IOException e) {
      throw new BackupException(BackupException.Reason.MIGRATION_FAILED, e);
    }
  }

  /**
   * Flyway goes by its history, not by what is in the file: a book that lacks a table or a column
   * the app reads would only fail once it is in place.
   */
  private static void requireEveryTable(DSLContext dsl) {
    try {
      for (Table<?> table : DefaultSchema.DEFAULT_SCHEMA.getTables()) {
        dsl.select(table.fields()).from(table).limit(0).fetch();
      }
    } catch (DataAccessException e) {
      throw new BackupException(BackupException.Reason.CHECK_FAILED, e);
    }
  }

  // ---- shared -----------------------------------------------------------------------------------

  /** Checks the book's integrity, then reads its {@link Summary}. */
  private static Summary summarise(DataSource copy) {
    try {
      DSLContext dsl = DSL.using(copy, SQLDialect.SQLITE);
      // Raw SQL where it must be: jOOQ has no PRAGMA, and its generated classes leave out Flyway's
      // history and SQLite's own tables.
      if (!"ok".equals(dsl.fetchValue("pragma integrity_check(1)"))) {
        throw new BackupException(BackupException.Reason.CHECK_FAILED);
      }
      // Every connection of the app enforces these, so a broken one is damage too.
      if (!dsl.fetch("pragma foreign_key_check").isEmpty()) {
        throw new BackupException(BackupException.Reason.CHECK_FAILED);
      }
      Object version =
          dsl.fetchValue(
              "select max(cast(version as integer)) from flyway_schema_history where success = 1");
      if (!(version instanceof Number n)) {
        throw new BackupException(BackupException.Reason.CHECK_FAILED);
      }
      String uid = dsl.select(DSL.max(BOOK.UID)).from(BOOK).fetchSingle().value1();
      Map<String, Long> checks = new TreeMap<>();
      for (Object view :
          dsl.fetchValues(
              "select name from sqlite_master where type = 'view' and name glob 'v_chk_*'")) {
        String name = (String) view;
        checks.put(name, (long) dsl.fetchCount(DSL.table(DSL.name(name))));
      }
      return new Summary(uid, n.intValue(), checks);
    } catch (BackupException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new BackupException(BackupException.Reason.CHECK_FAILED, e);
    }
  }

  /** Writes something once, to be measured and hashed. */
  @FunctionalInterface
  private interface Written {
    void writeTo(OutputStream out) throws IOException;
  }

  private static FileEntry entry(Written file) throws IOException {
    MessageDigest digest = sha256();
    long[] size = new long[1];
    try (OutputStream out =
        new OutputStream() {
          @Override
          public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
          }

          @Override
          public void write(byte[] bytes, int offset, int length) {
            digest.update(bytes, offset, length);
            size[0] += length;
          }
        }) {
      file.writeTo(out);
    }
    return new FileEntry(size[0], HexFormat.of().formatHex(digest.digest()), null);
  }

  private static byte[] manifest(
      Kind kind, Summary summary, byte[] keyJson, byte[] keyCheck, Map<String, FileEntry> contents)
      throws IOException {
    ObjectNode root = JSON.createObjectNode();
    root.put("format", FORMAT_VERSION);
    root.put("kind", kind.text);
    root.put("createdAtMs", System.currentTimeMillis());
    root.put("encrypted", keyJson != null);
    if (keyCheck != null) {
      root.put("keyCheck", HexFormat.of().formatHex(keyCheck));
    }
    root.put("bookUid", summary.bookUid());
    root.put("schemaVersion", summary.schemaVersion());
    ObjectNode checks = root.putObject("checks");
    summary.checks().forEach(checks::put);
    ArrayNode files = root.putArray("files");
    if (keyJson != null) {
      addFile(files, KEYS_ENTRY, entry(out -> out.write(keyJson)));
    }
    contents.forEach((name, file) -> addFile(files, name, file));
    return JSON.writeValueAsBytes(root);
  }

  private static void addFile(ArrayNode files, String name, FileEntry file) {
    ObjectNode f = files.addObject();
    f.put("name", name);
    f.put("size", file.size());
    f.put("sha256", file.sha256());
    if (file.rows() != null) {
      f.put("rows", file.rows());
    }
  }

  /** Reads the manifest; anything missing or of the wrong kind is {@code INVALID}. */
  private static Manifest parseManifest(byte[] json) {
    try {
      JsonNode root = JSON.readTree(json);
      int format = root.required("format").intValue();
      if (format > FORMAT_VERSION) {
        throw new BackupException(BackupException.Reason.TOO_NEW);
      }
      JsonNode encrypted = root.required("encrypted");
      JsonNode schemaVersion = root.required("schemaVersion");
      JsonNode uid = root.required("bookUid");
      String kindText = root.required("kind").textValue();
      Kind kind =
          Arrays.stream(Kind.values())
              .filter(k -> k.text.equals(kindText))
              .findFirst()
              .orElseThrow(() -> new BackupException(BackupException.Reason.INVALID));
      if (format != FORMAT_VERSION
          || !encrypted.isBoolean()
          || !schemaVersion.isInt()
          || !(uid.isNull() || uid.isTextual())) {
        throw new BackupException(BackupException.Reason.INVALID);
      }
      Map<String, Long> checks = new TreeMap<>();
      for (Map.Entry<String, JsonNode> e : root.required("checks").properties()) {
        checks.put(e.getKey(), e.getValue().longValue());
      }
      Map<String, FileEntry> files = new LinkedHashMap<>();
      for (JsonNode f : root.required("files")) {
        String name = f.required("name").textValue();
        boolean table = kind == Kind.EXPORT && TABLE_ENTRY.matcher(name).matches();
        if (!table && !name.equals(KEYS_ENTRY) && (kind != Kind.FULL || !name.equals(BOOK_ENTRY))) {
          throw new BackupException(BackupException.Reason.INVALID);
        }
        files.put(
            name,
            new FileEntry(
                f.required("size").longValue(),
                f.required("sha256").textValue(),
                table ? f.required("rows").longValue() : null));
      }
      if (files.containsKey(BOOK_ENTRY) != (kind == Kind.FULL)
          || files.containsKey(KEYS_ENTRY) != encrypted.booleanValue()) {
        throw new BackupException(BackupException.Reason.INVALID);
      }
      byte[] keyCheck =
          kind == Kind.EXPORT && encrypted.booleanValue()
              ? HexFormat.of().parseHex(root.required("keyCheck").asText())
              : null;
      return new Manifest(
          kind,
          encrypted.booleanValue(),
          keyCheck,
          new Summary(uid.textValue(), schemaVersion.intValue(), checks),
          files);
    } catch (IOException | IllegalArgumentException e) {
      throw new BackupException(BackupException.Reason.INVALID, e);
    }
  }

  private static void requireMatch(Manifest manifest, String name, long size, byte[] sha256) {
    FileEntry expected = manifest.files().get(name);
    if (expected.size() != size
        || !HexFormat.of().formatHex(sha256).equalsIgnoreCase(expected.sha256())) {
      throw new BackupException(BackupException.Reason.INVALID);
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      // Every JDK has it; reported by class name only.
      throw new IllegalStateException(e.getClass().getName());
    }
  }

  /** Deletes a backup {@link #make} made; a failure is logged, not thrown. */
  public static void discard(Path file, Log log) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  private static BackupException fail(Log log, Code code, BackupException e) {
    log.event(code).with(Field.BACKUP_REASON, e.reason()).with(Field.EXCEPTION, e).emit();
    return e;
  }
}

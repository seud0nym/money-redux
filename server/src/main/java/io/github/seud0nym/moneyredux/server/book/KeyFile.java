package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeType;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The book's key file, {@code <book file name>.keys} beside the book: the wraps of the book's data
 * key (docs/schema-design.md D18.2). A wrap is the data key encrypted with AES-256-GCM under a
 * holder's key, with a random 12-byte nonce; its associated data is the format version (4 bytes,
 * big endian), the holder (UTF-8) and the data key's {@code file_key_id} (16 bytes), so a wrap
 * cannot be moved to another holder or another key.
 *
 * <p>Holders: {@link #PASSWORD} (the book password, through Argon2id), a user's (their sign-in
 * password, the same way: {@link #userHolder}), and {@link #MACHINE} (a 32-byte machine key, used
 * directly as the AES key). The recovery key needs no wrap: it is the data key (D18.3).
 *
 * <p>The file is JSON:
 *
 * <pre>{@code
 * {"format":1,"fileKeyId":"<base64>","wraps":[
 *   {"holder":"password","kdf":"argon2id","memoryKib":65536,"iterations":3,"parallelism":4,
 *    "salt":"<base64>","nonce":"<base64>","wrappedKey":"<base64>"},
 *   {"holder":"machine","kdf":"none","nonce":"<base64>","wrappedKey":"<base64>"}]}
 * }</pre>
 *
 * <p>A key file is immutable: each change returns a new one, which {@link #writeFirst} or {@link
 * #replace} saves. Every byte array a method returns is new and the caller's to zero; every key
 * this class derives or unwraps on the way is zeroed before it returns. Nothing here logs or throws
 * key material, a salt, a nonce, a wrap or a path.
 */
public final class KeyFile {

  public static final int FORMAT_VERSION = 1;
  public static final int FILE_KEY_ID_BYTES = 16;
  public static final int NONCE_BYTES = 12;

  /** The book password's holder. */
  public static final String PASSWORD = "password";

  /** The machine key's holder (D18.5). */
  public static final String MACHINE = "machine";

  static final String KDF_ARGON2ID = "argon2id";
  static final String KDF_NONE = "none";

  private static final int TAG_BITS = 128;
  private static final int WRAPPED_BYTES = ConnectionFactory.DATA_KEY_BYTES + TAG_BITS / 8;

  /** The largest key file read or written: a wrap is about 350 bytes, so this is room for 180. */
  private static final long MAX_FILE_BYTES = 64 * 1024;

  /**
   * Held while a book's key file, or its temporary file, is written, renamed or cleaned up. One for
   * all books: a process serves one book, and a book can have two names.
   */
  static final Object WRITES = new Object();

  private static final SecureRandom RANDOM = new SecureRandom();

  /** Strict: a name repeated in an object, or anything after the document, makes it invalid. */
  private static final ObjectMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private static final Set<String> TOP_FIELDS = Set.of("format", "fileKeyId", "wraps");
  private static final Set<String> ARGON2_FIELDS =
      Set.of(
          "holder", "kdf", "memoryKib", "iterations", "parallelism", "salt", "nonce", "wrappedKey");
  private static final Set<String> NONE_FIELDS = Set.of("holder", "kdf", "nonce", "wrappedKey");

  /** One wrap of the data key. {@code params} and {@code salt} are null for {@link #KDF_NONE}. */
  private record Wrap(
      String holder,
      String kdf,
      PasswordKey.Params params,
      byte[] salt,
      byte[] nonce,
      byte[] wrapped) {}

  private final byte[] fileKeyId;
  private final List<Wrap> wraps;

  private KeyFile(byte[] fileKeyId, List<Wrap> wraps) {
    this.fileKeyId = fileKeyId;
    this.wraps = List.copyOf(wraps);
  }

  /**
   * A user's holder: a uid made for their account in server mode's accounts file, so that the key
   * file does not say whose it is, and an account made later with the same name is another holder.
   *
   * @throws IllegalArgumentException if it is not a uid
   */
  public static String userHolder(String uid) {
    if (uid == null || !Uid.isValid(uid)) {
      throw new IllegalArgumentException("not a uid");
    }
    return uid;
  }

  /** The key file of a book: {@code <book file name>.keys}, beside it. */
  public static Path pathFor(Path bookFile) {
    return bookFile.resolveSibling(bookFile.getFileName() + ".keys");
  }

  /** Where a write puts the new key file before it takes the key file's name. */
  public static Path tempPathFor(Path bookFile) {
    return bookFile.resolveSibling(bookFile.getFileName() + ".keys.tmp");
  }

  /**
   * A new key file for a new data key: a random {@code file_key_id} and one {@link #PASSWORD} wrap
   * with {@link PasswordKey.Params#DEFAULT}.
   *
   * @param password the book password as {@link PasswordKey#utf8Nfc}; not changed
   */
  public static KeyFile create(byte[] dataKey, byte[] password) {
    return create(dataKey, password, PasswordKey.Params.DEFAULT);
  }

  static KeyFile create(byte[] dataKey, byte[] password, PasswordKey.Params params) {
    byte[] id = new byte[FILE_KEY_ID_BYTES];
    RANDOM.nextBytes(id);
    return new KeyFile(id, List.of()).withPasswordWrap(PASSWORD, password, dataKey, params);
  }

  /**
   * This key file with the holder's wrap made from a password ({@link #PASSWORD} or a user's
   * holder), replacing any wrap the holder had, with {@link PasswordKey.Params#DEFAULT} and a new
   * salt.
   */
  public KeyFile withPasswordWrap(String holder, byte[] password, byte[] dataKey) {
    return withPasswordWrap(holder, password, dataKey, PasswordKey.Params.DEFAULT);
  }

  KeyFile withPasswordWrap(
      String holder, byte[] password, byte[] dataKey, PasswordKey.Params params) {
    if (!PASSWORD.equals(holder)) {
      userHolder(holder);
    }
    requireDataKey(dataKey);
    byte[] salt = random(PasswordKey.SALT_BYTES);
    byte[] key = PasswordKey.derive(password, salt, params);
    try {
      byte[] nonce = random(NONCE_BYTES);
      byte[] wrapped = seal(key, nonce, aad(holder), dataKey);
      return with(new Wrap(holder, KDF_ARGON2ID, params, salt, nonce, wrapped));
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  /**
   * This key file with a {@link #MACHINE} wrap under the machine key, replacing any it had.
   *
   * @param machineKey 32 random bytes, used directly as the AES key; not changed
   */
  public KeyFile withMachineWrap(byte[] machineKey, byte[] dataKey) {
    if (machineKey.length != ConnectionFactory.DATA_KEY_BYTES) {
      throw new IllegalArgumentException(
          "machine key must be " + ConnectionFactory.DATA_KEY_BYTES + " bytes");
    }
    requireDataKey(dataKey);
    byte[] nonce = random(NONCE_BYTES);
    byte[] wrapped = seal(machineKey, nonce, aad(MACHINE), dataKey);
    return with(new Wrap(MACHINE, KDF_NONE, null, null, nonce, wrapped));
  }

  /** This key file without the holder's wrap. */
  public KeyFile without(String holder) {
    List<Wrap> kept = new ArrayList<>(wraps);
    kept.removeIf(w -> w.holder().equals(holder));
    return new KeyFile(fileKeyId, kept);
  }

  /** This key file without the wraps of users other than these holders. */
  public KeyFile keepingUsers(Set<String> holders) {
    List<Wrap> kept = new ArrayList<>(wraps);
    kept.removeIf(w -> isUser(w.holder()) && !holders.contains(w.holder()));
    return new KeyFile(fileKeyId, kept);
  }

  /** Whether any user has a wrap. */
  public boolean hasUsers() {
    return wraps.stream().anyMatch(w -> isUser(w.holder()));
  }

  private static boolean isUser(String holder) {
    return !PASSWORD.equals(holder) && !MACHINE.equals(holder);
  }

  /** The holders that have a wrap, in the file's order. */
  public List<String> holders() {
    return wraps.stream().map(Wrap::holder).toList();
  }

  public byte[] fileKeyId() {
    return fileKeyId.clone();
  }

  /**
   * The data key, unwrapped with the holder's secret: its password as {@link PasswordKey#utf8Nfc},
   * or the machine key. The secret is not changed; the caller zeroes it and the key returned.
   *
   * @throws BookKeyException {@code UNLOCK_FAILED} if the holder has no wrap or the secret does not
   *     pass the wrap's check; {@code BOOK_KEY_FILE_INVALID} if the wrap asks for more Argon2id
   *     memory than this JVM's heap allows ({@link PasswordKey.Params#affordable})
   */
  public byte[] unwrap(String holder, byte[] secret) {
    return unwrap(holder, secret, Runtime.getRuntime().maxMemory());
  }

  /**
   * The one of these machine keys that is this book's: a server's file can hold a key for each of
   * several books.
   *
   * @return that element itself, not a copy
   * @throws BookKeyException {@code UNLOCK_FAILED} if there is no machine wrap or none opens it
   */
  public byte[] ownMachineKey(List<byte[]> machineKeys) {
    for (byte[] machineKey : machineKeys) {
      try {
        Arrays.fill(unwrap(MACHINE, machineKey), (byte) 0);
        return machineKey;
      } catch (BookKeyException e) {
        if (e.reason() != BookKeyException.Reason.UNLOCK_FAILED) {
          throw e;
        }
        // Another book's: the next may be this one's.
      }
    }
    throw new BookKeyException(BookKeyException.Reason.UNLOCK_FAILED);
  }

  byte[] unwrap(String holder, byte[] secret, long maxHeapBytes) {
    Wrap wrap =
        wraps.stream()
            .filter(w -> w.holder().equals(holder))
            .findFirst()
            .orElseThrow(() -> new BookKeyException(BookKeyException.Reason.UNLOCK_FAILED));
    if (KDF_NONE.equals(wrap.kdf())) {
      if (secret.length != ConnectionFactory.DATA_KEY_BYTES) {
        throw new BookKeyException(BookKeyException.Reason.UNLOCK_FAILED);
      }
      return open(secret, wrap);
    }
    // Before any memory is allocated: a key file must not make unlock run out of heap.
    if (!wrap.params().affordable(maxHeapBytes)) {
      throw invalid();
    }
    byte[] key = PasswordKey.derive(secret, wrap.salt(), wrap.params());
    try {
      return open(key, wrap);
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  /**
   * What an export says of its book's data key (D13), so that a restore can tell another book's key
   * from it: there is no encrypted file to try the key on. An HMAC-SHA256 under the data key, which
   * is random and as long as the hash, so it gives nothing of the key away and no guess is easier
   * for it.
   */
  static byte[] keyCheck(byte[] dataKey) {
    requireDataKey(dataKey);
    RawKey k = new RawKey(dataKey);
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(k);
      return mac.doFinal("money-redux export key check".getBytes(UTF_8));
    } catch (GeneralSecurityException e) {
      // Every JDK has it; reported by class name only.
      throw new IllegalStateException(e.getClass().getName());
    } finally {
      k.destroy();
    }
  }

  // ---- the file ---------------------------------------------------------------------------------

  /**
   * Reads the book's key file.
   *
   * @throws BookKeyException {@code BOOK_KEY_FILE_NOT_FOUND} if there is none, {@code
   *     BOOK_KEY_FILE_INVALID} if it cannot be read as one
   */
  public static KeyFile read(Path bookFile, Log log) {
    return readAt(pathFor(bookFile), log);
  }

  /** {@link #read}, of a book's key file by its own path. */
  static KeyFile readAt(Path file, Log log) {
    try {
      return load(file);
    } catch (BookKeyException e) {
      throw fail(log, e);
    }
  }

  /** {@link #read}, without logging a failure. */
  private static KeyFile load(Path file) {
    if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
      // Confirmed absent, the name itself included: a dangling link is not "no key file".
      throw new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_NOT_FOUND);
    }
    if (!Files.isRegularFile(file)) {
      // Something is there (a folder or a dangling link, say), or its existence cannot be
      // determined: not a key file.
      throw invalid();
    }
    byte[] bytes;
    try {
      bytes = Files.size(file) > MAX_FILE_BYTES ? null : Files.readAllBytes(file);
    } catch (NoSuchFileException e) {
      throw new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_NOT_FOUND, e);
    } catch (IOException | RuntimeException e) {
      throw new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_INVALID, e);
    }
    if (bytes == null) {
      throw invalid();
    }
    return parse(bytes);
  }

  /**
   * Writes this key file as the book's first: whatever is at the key file's name, a link or a
   * folder included, is left alone and fails the write.
   *
   * <p>As {@link #replace}, it is written to {@link #tempPathFor} (owner-only, made new: a file or
   * link already there fails the write) and fsynced, then takes the key file's name in one step, so
   * the key file is never half-written. The folder is fsynced too where the platform allows. One
   * write runs at a time in this process; {@link BookLock} keeps other processes off the book.
   *
   * @throws BookKeyException {@code BOOK_KEY_FILE_EXISTS} or {@code BOOK_KEY_FILE_WRITE_FAILED}:
   *     this key file is not in place; or {@code BOOK_KEY_FILE_SYNC_FAILED}: it is, but the
   *     folder's fsync afterwards failed, so it may not survive a power cut
   */
  public void writeFirst(Path bookFile, Log log) {
    writeFirst(bookFile, log, () -> {});
  }

  /** {@link #writeFirst}, running {@code written} while the temporary file waits to be renamed. */
  void writeFirst(Path bookFile, Log log, Runnable written) {
    save(bookFile, null, log, written);
  }

  /**
   * Writes this key file over the book's, which must be the one the caller read: it is read again
   * just before it is replaced, and its {@code file_key_id} must be {@code replacedId}. Written as
   * {@link #writeFirst} describes.
   *
   * @param replacedId the {@link #fileKeyId} of the key file to replace
   * @throws BookKeyException {@code BOOK_KEY_FILE_CHANGED} (missing, unreadable or another key's)
   *     or {@code BOOK_KEY_FILE_WRITE_FAILED}: what was there is unchanged; or {@code
   *     BOOK_KEY_FILE_SYNC_FAILED}: the new one is in place, but may not survive a power cut
   */
  public void replace(Path bookFile, byte[] replacedId, Log log) {
    replace(bookFile, replacedId, log, () -> {});
  }

  /** {@link #replace}, running {@code written} while the temporary file waits to be renamed. */
  void replace(Path bookFile, byte[] replacedId, Log log, Runnable written) {
    save(bookFile, Objects.requireNonNull(replacedId), log, written);
  }

  /**
   * @param replacedId null for a first write
   */
  private void save(Path bookFile, byte[] replacedId, Log log, Runnable written) {
    Path file = pathFor(bookFile);
    Path temp = tempPathFor(bookFile);
    byte[] json = toJson();
    synchronized (WRITES) {
      boolean made = false;
      try {
        if (json.length > MAX_FILE_BYTES) {
          // read would refuse it: never put a key file in place that cannot be read.
          throw new IOException();
        }
        try (WritableByteChannel channel = OwnerOnly.createAndOpen(temp)) {
          made = true;
          writeDurably(channel, json);
        }
        written.run();
        if (!holds(temp, json)) {
          // Not the file this write made: something outside the app replaced or removed it.
          throw new IOException();
        }
        if (replacedId == null) {
          publishFirst(temp, file, log);
        } else {
          requireId(file, replacedId);
          Files.move(
              temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        made = false;
        try {
          syncFolder(bookFile);
        } catch (IOException | RuntimeException e) {
          throw new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_SYNC_FAILED, e);
        }
      } catch (IOException | RuntimeException e) {
        if (made) {
          try {
            // Only what this write left there: all of its bytes, or the first of them.
            if (holdsStartOf(temp, json)) {
              Files.deleteIfExists(temp);
            }
          } catch (IOException | RuntimeException cleanup) {
            log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, cleanup).emit();
          }
        }
        throw fail(
            log,
            Code.BOOK_KEY_FILE_FAILED,
            e instanceof BookKeyException k
                ? k
                : new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_WRITE_FAILED, e));
      } finally {
        Arrays.fill(json, (byte) 0);
      }
    }
  }

  /** The temporary file takes a name that must be free, as a new book does ({@link Book#link}). */
  private static void publishFirst(Path temp, Path file, Log log) throws IOException {
    try {
      Book.link(temp, file);
    } catch (FileAlreadyExistsException e) {
      throw new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_EXISTS, e);
    }
    try {
      // Only a second link to the key file by now, if it is there at all.
      Files.deleteIfExists(temp);
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /** Fails unless the key file in place can be read and has this {@code file_key_id}. */
  private static void requireId(Path file, byte[] id) {
    KeyFile inPlace;
    try {
      inPlace = load(file);
    } catch (BookKeyException e) {
      throw new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_CHANGED, e);
    }
    if (!Arrays.equals(inPlace.fileKeyId, id)) {
      throw new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_CHANGED);
    }
  }

  /** Whether the file, not a link, holds exactly these bytes. */
  private static boolean holds(Path file, byte[] bytes) throws IOException {
    return holdsStartOf(file, bytes) && Files.size(file) == bytes.length;
  }

  /**
   * Whether the file, not a link, holds these bytes or the first of them, as a failed write may.
   */
  private static boolean holdsStartOf(Path file, byte[] bytes) throws IOException {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > bytes.length) {
      return false;
    }
    byte[] there = Files.readAllBytes(file);
    return there.length <= bytes.length
        && Arrays.equals(there, 0, there.length, bytes, 0, there.length);
  }

  /**
   * Makes the key file's name free for {@link #writeFirst}: whatever is there (a key file left
   * without its book, or one that cannot be read) is renamed to the first free {@code
   * <book>.keys.unused}, never deleted. Nothing there is not a failure.
   *
   * @throws BookKeyException {@code BOOK_KEY_FILE_WRITE_FAILED}: it could not be renamed
   */
  public static void setAside(Path bookFile, Log log) {
    Path file = pathFor(bookFile);
    synchronized (WRITES) {
      try {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
          Rekey.setAside(file, bookFile, log);
        }
      } catch (IOException | RuntimeException e) {
        throw fail(
            log,
            Code.BOOK_KEY_FILE_FAILED,
            new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_WRITE_FAILED, e));
      }
    }
  }

  /**
   * Writes this key file as {@code file}, which must not exist (a file or link there fails the
   * write): owner-only, fsynced, then its folder fsynced where the platform allows. For a re-key's
   * {@code <book>.keys.new} (D18.6 step 5.1), which is renamed over the key file only after the
   * book itself is replaced. On failure a file this call made is deleted.
   *
   * @throws IOException the file could not be written in full and made durable
   */
  void writeNew(Path file) throws IOException {
    byte[] json = toJson();
    try {
      if (json.length > MAX_FILE_BYTES) {
        throw new IOException();
      }
      boolean made = false;
      try (WritableByteChannel channel = OwnerOnly.createAndOpen(file)) {
        made = true;
        writeDurably(channel, json);
      } catch (IOException | RuntimeException e) {
        // Only a file this call made: one already there is not ours.
        if (made) {
          try {
            Files.deleteIfExists(file);
          } catch (IOException | RuntimeException suppressed) {
            e.addSuppressed(suppressed);
          }
        }
        throw e;
      }
      syncFolder(file);
    } finally {
      Arrays.fill(json, (byte) 0);
    }
  }

  /** Writes {@code bytes} to a new file's channel and fsyncs it. */
  private static void writeDurably(WritableByteChannel channel, byte[] bytes) throws IOException {
    ByteBuffer buffer = ByteBuffer.wrap(bytes);
    while (buffer.hasRemaining()) {
      channel.write(buffer);
    }
    if (!(channel instanceof FileChannel fc)) {
      // Cannot be made durable: fail rather than rename a file that may not be on disk.
      throw new IOException();
    }
    fc.force(true);
  }

  /**
   * Deletes a key file's temporary copy that a write left when it did not finish; called at start,
   * before the book is opened. Only what a write could have left is deleted: a regular file, not a
   * link, no larger than a key file may be. Anything else at that name is left alone and logged as
   * a failed cleanup. A failure is logged, not thrown: the old key file is still whole, and the
   * next write fails loudly while the leftover is there.
   */
  public static void deleteLeftover(Path bookFile, Log log) {
    Path temp = tempPathFor(bookFile);
    synchronized (WRITES) {
      try {
        if (!Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) {
          return;
        }
        if (!Files.isRegularFile(temp, LinkOption.NOFOLLOW_LINKS)
            || Files.size(temp) > MAX_FILE_BYTES) {
          log.event(Code.BOOK_CLEANUP_FAILED).emit();
          return;
        }
        if (Files.deleteIfExists(temp)) {
          log.event(Code.BOOK_KEY_FILE_LEFTOVER_DELETED).emit();
        }
      } catch (IOException | RuntimeException e) {
        log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      }
    }
  }

  /**
   * Makes the rename durable by fsyncing the folder that holds the new entry (through a link to it,
   * if the folder is one). Only where folders can be opened, which is POSIX: elsewhere (Windows) it
   * is skipped, and on POSIX a failure is thrown.
   */
  public static void syncFolder(Path bookFile) throws IOException {
    Path folder = bookFile.toAbsolutePath().getParent();
    if (folder == null || !folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      return;
    }
    try (FileChannel dir = FileChannel.open(folder, StandardOpenOption.READ)) {
      dir.force(true);
    }
  }

  // ---- JSON -------------------------------------------------------------------------------------

  byte[] toJson() {
    Base64.Encoder b64 = Base64.getEncoder();
    ObjectNode root = JSON.createObjectNode();
    root.put("format", FORMAT_VERSION);
    root.put("fileKeyId", b64.encodeToString(fileKeyId));
    ArrayNode list = root.putArray("wraps");
    for (Wrap w : wraps) {
      ObjectNode o = list.addObject();
      o.put("holder", w.holder());
      o.put("kdf", w.kdf());
      if (KDF_ARGON2ID.equals(w.kdf())) {
        o.put("memoryKib", w.params().memoryKib());
        o.put("iterations", w.params().iterations());
        o.put("parallelism", w.params().parallelism());
        o.put("salt", b64.encodeToString(w.salt()));
      }
      o.put("nonce", b64.encodeToString(w.nonce()));
      o.put("wrappedKey", b64.encodeToString(w.wrapped()));
    }
    try {
      return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e.getClass().getName());
    }
  }

  /**
   * @throws BookKeyException {@code BOOK_KEY_FILE_INVALID}, never with a message: a parser's
   *     message can quote the file
   */
  static KeyFile parse(byte[] bytes) {
    try {
      JsonNode root = JSON.readTree(bytes);
      requireObject(root, TOP_FIELDS);
      JsonNode format = root.get("format");
      if (!format.isInt() || format.intValue() != FORMAT_VERSION) {
        throw invalid();
      }
      byte[] id = bytes(root.get("fileKeyId"), FILE_KEY_ID_BYTES);
      JsonNode list = root.get("wraps");
      if (list.getNodeType() != JsonNodeType.ARRAY) {
        throw invalid();
      }
      List<Wrap> wraps = new ArrayList<>();
      Set<String> seen = new HashSet<>();
      for (JsonNode node : list) {
        Wrap w = parseWrap(node);
        if (!seen.add(w.holder())) {
          throw invalid();
        }
        wraps.add(w);
      }
      return new KeyFile(id, wraps);
    } catch (BookKeyException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_INVALID, e);
    }
  }

  private static Wrap parseWrap(JsonNode node) {
    if (!node.isObject()) {
      throw invalid();
    }
    String holder = text(node.get("holder"));
    String kdf = text(node.get("kdf"));
    if (KDF_NONE.equals(kdf)) {
      requireObject(node, NONE_FIELDS);
      if (!MACHINE.equals(holder)) {
        throw invalid();
      }
      return new Wrap(
          holder,
          kdf,
          null,
          null,
          bytes(node.get("nonce"), NONCE_BYTES),
          bytes(node.get("wrappedKey"), WRAPPED_BYTES));
    }
    if (!KDF_ARGON2ID.equals(kdf)) {
      throw invalid();
    }
    requireObject(node, ARGON2_FIELDS);
    if (!PASSWORD.equals(holder) && !Uid.isValid(holder)) {
      throw invalid();
    }
    PasswordKey.Params params =
        new PasswordKey.Params(
            integer(node.get("memoryKib")),
            integer(node.get("iterations")),
            integer(node.get("parallelism")));
    return new Wrap(
        holder,
        kdf,
        params,
        bytes(node.get("salt"), PasswordKey.SALT_BYTES),
        bytes(node.get("nonce"), NONCE_BYTES),
        bytes(node.get("wrappedKey"), WRAPPED_BYTES));
  }

  /** An object with exactly these fields, no more and no fewer. */
  private static void requireObject(JsonNode node, Set<String> fields) {
    if (node == null || !node.isObject() || node.size() != fields.size()) {
      throw invalid();
    }
    for (Iterator<Map.Entry<String, JsonNode>> it = node.properties().iterator(); it.hasNext(); ) {
      if (!fields.contains(it.next().getKey())) {
        throw invalid();
      }
    }
  }

  private static String text(JsonNode node) {
    if (node == null || !node.isTextual()) {
      throw invalid();
    }
    return node.textValue();
  }

  private static int integer(JsonNode node) {
    if (node == null || !node.isInt()) {
      throw invalid();
    }
    return node.intValue();
  }

  private static byte[] bytes(JsonNode node, int length) {
    byte[] b = Base64.getDecoder().decode(text(node));
    if (b.length != length) {
      throw invalid();
    }
    return b;
  }

  private static BookKeyException invalid() {
    return new BookKeyException(BookKeyException.Reason.BOOK_KEY_FILE_INVALID);
  }

  // ---- AES-256-GCM ------------------------------------------------------------------------------

  private KeyFile with(Wrap wrap) {
    List<Wrap> next = new ArrayList<>(wraps);
    next.removeIf(w -> w.holder().equals(wrap.holder()));
    next.add(wrap);
    return new KeyFile(fileKeyId, next);
  }

  /** Format version (4 bytes, big endian) ‖ holder (UTF-8) ‖ {@code file_key_id}. */
  private byte[] aad(String holder) {
    byte[] h = holder.getBytes(UTF_8);
    return ByteBuffer.allocate(4 + h.length + fileKeyId.length)
        .putInt(FORMAT_VERSION)
        .put(h)
        .put(fileKeyId)
        .array();
  }

  private static byte[] seal(byte[] key, byte[] nonce, byte[] aad, byte[] dataKey) {
    RawKey k = new RawKey(key);
    try {
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.ENCRYPT_MODE, k, new GCMParameterSpec(TAG_BITS, nonce));
      c.updateAAD(aad);
      return c.doFinal(dataKey);
    } catch (GeneralSecurityException e) {
      // The JDK always has AES-GCM; a failure here is a bug, reported by class name only.
      throw new IllegalStateException(e.getClass().getName());
    } finally {
      k.destroy();
    }
  }

  private byte[] open(byte[] key, Wrap wrap) {
    RawKey k = new RawKey(key);
    byte[] dataKey = null;
    try {
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(TAG_BITS, wrap.nonce()));
      c.updateAAD(aad(wrap.holder()));
      dataKey = c.doFinal(wrap.wrapped());
    } catch (AEADBadTagException e) {
      throw new BookKeyException(BookKeyException.Reason.UNLOCK_FAILED);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e.getClass().getName());
    } finally {
      k.destroy();
    }
    if (dataKey.length != ConnectionFactory.DATA_KEY_BYTES) {
      Arrays.fill(dataKey, (byte) 0);
      throw invalid();
    }
    return dataKey;
  }

  private static void requireDataKey(byte[] dataKey) {
    if (dataKey.length != ConnectionFactory.DATA_KEY_BYTES) {
      throw new IllegalArgumentException(
          "data key must be " + ConnectionFactory.DATA_KEY_BYTES + " bytes");
    }
  }

  private static byte[] random(int n) {
    byte[] b = new byte[n];
    RANDOM.nextBytes(b);
    return b;
  }

  private static BookKeyException fail(Log log, BookKeyException e) {
    return fail(log, Code.BOOK_UNLOCK_FAILED, e);
  }

  private static BookKeyException fail(Log log, Code code, BookKeyException e) {
    log.event(code).with(Field.BOOK_KEY_REASON, e.reason()).with(Field.EXCEPTION, e).emit();
    return e;
  }

  /**
   * An AES key whose bytes this class owns and zeroes. The JDK's {@code SecretKeySpec} keeps a copy
   * that cannot be destroyed. The cipher copies the key from {@link #getEncoded()} into its own key
   * schedule, which lives until the cipher is collected: a limit of the JDK.
   */
  private static final class RawKey implements SecretKey {
    private static final long serialVersionUID = 1L;
    private final byte[] key;
    private boolean destroyed;

    RawKey(byte[] key) {
      this.key = key.clone();
    }

    @Override
    public String getAlgorithm() {
      return "AES";
    }

    @Override
    public String getFormat() {
      return "RAW";
    }

    @Override
    public byte[] getEncoded() {
      return key.clone();
    }

    @Override
    public void destroy() {
      Arrays.fill(key, (byte) 0);
      destroyed = true;
    }

    @Override
    public boolean isDestroyed() {
      return destroyed;
    }
  }
}

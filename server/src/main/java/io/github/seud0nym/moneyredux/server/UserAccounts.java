package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.FailureWrapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Server mode's local accounts (docs/architecture.md, Sign-in), in one owner-only JSON file in the
 * data folder, apart from the book and its key file, so neither a book nor a backup holds a
 * credential. Of a password it keeps only a random salt and the Argon2id hash made with it:
 *
 * <pre>{@code
 * {"format":1,"accounts":[{"name":"...","holder":"<uid>","memoryKib":65536,"iterations":3,
 *   "parallelism":4,"salt":"<base64>","hash":"<base64>"}]}
 * }</pre>
 *
 * <p>Names are matched ignoring case. Nothing here logs or throws a name, a password, a hash or a
 * path. Not thread-safe: {@link SignIn} calls it under its lock.
 */
final class UserAccounts {

  /** The longest name, in characters. */
  static final int MAX_NAME = 64;

  /** Follows the name of the accounts file while a new one is written. */
  static final String TEMP_SUFFIX = ".tmp";

  private static final int FORMAT = 1;
  private static final int ID_BYTES = 16;
  private static final long MAX_FILE_BYTES = 1024 * 1024;
  private static final SecureRandom RANDOM = new SecureRandom();

  private static final ObjectMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  /**
   * Who an account is for.
   *
   * @param subject the name in lower case: {@code app_user.subject}, and what tells accounts apart
   * @param name the name as it was typed when the account was made
   * @param id tells the account from one made later with the same name. Random, and not in the
   *     file: a restart gives new ones, but it ends every session too, so nobody still holds an old
   *     one
   * @param holder whose wrap it is in the book's key file, if they have one ({@link
   *     KeyFile#userHolder}). Random too, but in the file, and never sent to a client. Null for
   *     someone who signed in through OIDC ({@link Oidc}): they have no account here
   */
  record User(String subject, String name, String id, String holder) {

    /** Whether they have an account here, and so a password this app can check. */
    boolean hasPassword() {
      return holder != null;
    }

    /**
     * Who they are in a book's list of people ({@link BookList}): the account's holder, as an
     * account made later with the same name is another person's; or else the provider's subject.
     */
    String person() {
      return holder != null ? holder : subject;
    }

    /** Whether a person or a subject is of someone who signs in through OIDC. */
    static boolean isFromOidc(String personOrSubject) {
      return personOrSubject.startsWith(Oidc.SUBJECT_PREFIX);
    }
  }

  private record Account(User user, PasswordKey.Params params, byte[] salt, byte[] hash) {}

  /** The accounts file could not be read or written: a reason only, never a path or a message. */
  static final class FileException extends RuntimeException implements FailureWrapper {

    private static final long serialVersionUID = 1L;

    private final transient Throwable original;

    FileException(Throwable original) {
      super(null, null, false, false);
      this.original = original;
    }

    @Override
    public Throwable original() {
      return original;
    }
  }

  /** The folder's fsync, {@link KeyFile#syncFolder}; the tests pass one that fails. */
  @FunctionalInterface
  interface FolderSync {
    void sync(Path file) throws IOException;
  }

  private final Path file;
  private final PasswordKey.Params params;
  private final Log log;
  private final FolderSync folderSync;

  /** The file in use is in place, but the folder's sync after it failed. */
  private boolean unsynced;

  /** By subject, in the order made. */
  private Map<String, Account> accounts;

  /** Checked for a name nobody has, so that the answer takes as long as for a wrong password. */
  private final Account nobody;

  /**
   * Reads the accounts; a missing file means there are none yet.
   *
   * @param params the cost of the hashes made from now on
   * @throws FileException the file is there but cannot be read as one: never taken for no accounts,
   *     which would let a new first account be made
   */
  UserAccounts(Path file, PasswordKey.Params params, Log log, FolderSync folderSync) {
    this.folderSync = folderSync;
    this.file = file;
    this.params = params;
    this.log = log;
    this.nobody =
        new Account(
            new User("", "", "", ""),
            params,
            random(PasswordKey.SALT_BYTES),
            random(PasswordKey.KEY_BYTES));
    this.accounts =
        Files.notExists(file, LinkOption.NOFOLLOW_LINKS)
            ? Map.of()
            : read(file, Runtime.getRuntime().maxMemory());
  }

  boolean isEmpty() {
    return accounts.isEmpty();
  }

  /** Whether the accounts in use might not survive a power cut: the folder could not be synced. */
  boolean unsynced() {
    return unsynced;
  }

  /** Tries the folder's sync again, if the last one failed. */
  void syncIfUnsynced() {
    if (unsynced) {
      syncFolder();
    }
  }

  /** Every account's {@link User#holder}. */
  Set<String> holders() {
    return accounts.values().stream().map(a -> a.user().holder()).collect(Collectors.toSet());
  }

  /**
   * Writes the accounts as they are: one from before accounts had a {@link User#holder} was given
   * one when it was read, which must be in the file before a wrap is made for it.
   *
   * @throws FileException the file could not be written
   */
  void keepHolders() {
    save(accounts);
  }

  /** Everyone with an account, in the order made. */
  List<User> users() {
    return accounts.values().stream().map(Account::user).toList();
  }

  /** The user with this name and password ({@link PasswordKey#utf8Nfc}), or null. */
  User check(CharSequence name, byte[] password) {
    Account account = accounts.getOrDefault(subject(clean(name)), nobody);
    byte[] hash = PasswordKey.derive(password, account.salt(), account.params());
    try {
      return MessageDigest.isEqual(hash, account.hash()) && account != nobody
          ? account.user()
          : null;
    } finally {
      Arrays.fill(hash, (byte) 0);
    }
  }

  /**
   * Adds an account, once it is safely in the file.
   *
   * @throws ApiException 400 {@code USER_NAME_INVALID} or 409 {@code USER_EXISTS}
   * @throws FileException the file could not be written; there is no new account
   */
  User add(CharSequence typedName, byte[] password) {
    String name = clean(typedName);
    String subject = subject(name);
    // "local" is the user a book has without a sign-in (Users.LOCAL): nobody may sign in as it.
    if (name.isEmpty()
        || name.length() > MAX_NAME
        || name.codePoints().anyMatch(UserAccounts::unprintable)
        || subject.equals(Users.LOCAL)) {
      throw new ApiException(400, ErrorCode.USER_NAME_INVALID, Map.of());
    }
    if (accounts.containsKey(subject)) {
      throw new ApiException(409, ErrorCode.USER_EXISTS, Map.of());
    }
    byte[] salt = random(PasswordKey.SALT_BYTES);
    User user = new User(subject, name, newId(), Uid.next());
    Map<String, Account> changed = new LinkedHashMap<>(accounts);
    changed.put(
        subject, new Account(user, params, salt, PasswordKey.derive(password, salt, params)));
    save(changed);
    return user;
  }

  /**
   * The user to be removed, if they may be.
   *
   * @param id the {@link User#id} of the account, so that one made since with its name stays
   * @throws ApiException 409 {@code USER_GONE}, or {@code LAST_USER}: without an account nobody
   *     could sign in
   */
  User removable(String id) {
    Account account =
        accounts.values().stream()
            .filter(a -> a.user().id().equals(id))
            .findFirst()
            .orElseThrow(() -> new ApiException(409, ErrorCode.USER_GONE, Map.of()));
    if (accounts.size() == 1) {
      throw new ApiException(409, ErrorCode.LAST_USER, Map.of());
    }
    return account.user();
  }

  /**
   * Removes the account of a {@link #removable} user, once the file no longer has it.
   *
   * @throws FileException the file could not be written; the account is still there
   */
  void remove(User user) {
    Map<String, Account> changed = new LinkedHashMap<>(accounts);
    changed.remove(user.subject());
    save(changed);
  }

  /**
   * Gives an account a new password, with a new salt and today's cost, once the file has it.
   *
   * @throws ApiException 404 {@code NOT_FOUND}
   * @throws FileException the file could not be written; the old password still works
   */
  void setPassword(User user, byte[] password) {
    Account account = accounts.get(user.subject());
    if (account == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    byte[] salt = random(PasswordKey.SALT_BYTES);
    Map<String, Account> changed = new LinkedHashMap<>(accounts);
    changed.put(
        user.subject(),
        new Account(account.user(), params, salt, PasswordKey.derive(password, salt, params)));
    save(changed);
  }

  private static String clean(CharSequence name) {
    return Normalizer.normalize(name, Normalizer.Form.NFC).strip();
  }

  /**
   * The account a typed name is for, whether or not there is one; empty for a name too long to be
   * any account's.
   */
  static String subjectOf(CharSequence typedName) {
    String subject = subject(clean(typedName));
    return subject.length() > MAX_NAME ? "" : subject;
  }

  private static String subject(String name) {
    return Normalizer.normalize(name.toLowerCase(Locale.ROOT), Normalizer.Form.NFC);
  }

  /** Characters that do not show, by which two names could look the same. */
  static boolean unprintable(int c) {
    return switch (Character.getType(c)) {
      case Character.CONTROL,
          Character.FORMAT,
          Character.SURROGATE,
          Character.PRIVATE_USE,
          Character.UNASSIGNED,
          Character.LINE_SEPARATOR,
          Character.PARAGRAPH_SEPARATOR ->
          true;
      default -> false;
    };
  }

  static String newId() {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(random(ID_BYTES));
  }

  private static byte[] random(int length) {
    byte[] out = new byte[length];
    RANDOM.nextBytes(out);
    return out;
  }

  // ---- the file ---------------------------------------------------------------------------------

  /**
   * @param maxHeapBytes this JVM's heap: a hash that would take more of it than one may is refused
   *     here, before a sign-in runs out of memory ({@link PasswordKey.Params#affordable})
   */
  static Map<String, Account> read(Path file, long maxHeapBytes) {
    try {
      if (!Files.isRegularFile(file) || Files.size(file) > MAX_FILE_BYTES) {
        throw new FileException(null);
      }
      JsonNode root = JSON.readTree(Files.readAllBytes(file));
      JsonNode list = root.path("accounts");
      // The app never writes a file without an account.
      if (root.path("format").asInt() != FORMAT || !list.isArray() || list.isEmpty()) {
        throw new FileException(null);
      }
      Map<String, Account> out = new LinkedHashMap<>();
      Set<String> holders = new HashSet<>();
      for (JsonNode node : list) {
        String name = node.path("name").asText();
        // Not there: the file is from before accounts had one.
        String holder =
            node.has("holder") ? KeyFile.userHolder(node.path("holder").asText()) : Uid.next();
        User user = new User(subject(name), name, newId(), holder);
        PasswordKey.Params params =
            new PasswordKey.Params(
                node.path("memoryKib").asInt(),
                node.path("iterations").asInt(),
                node.path("parallelism").asInt());
        byte[] salt = Base64.getDecoder().decode(node.path("salt").asText());
        byte[] hash = Base64.getDecoder().decode(node.path("hash").asText());
        if (name.isEmpty()
            || !holders.add(holder)
            || !params.affordable(maxHeapBytes)
            || salt.length != PasswordKey.SALT_BYTES
            || hash.length != PasswordKey.KEY_BYTES
            || out.put(user.subject(), new Account(user, params, salt, hash)) != null) {
          throw new FileException(null);
        }
      }
      return out;
    } catch (FileException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      // A parser's message can quote the file.
      throw new FileException(e);
    }
  }

  /** Writes a new file and puts it in place of the old in one step; only then are they in use. */
  private void save(Map<String, Account> changed) {
    // The change before this one, should this one not get as far as the disk.
    syncIfUnsynced();
    ObjectNode root = JSON.createObjectNode().put("format", FORMAT);
    var list = root.putArray("accounts");
    for (Account a : changed.values()) {
      list.addObject()
          .put("name", a.user().name())
          .put("holder", a.user().holder())
          .put("memoryKib", a.params().memoryKib())
          .put("iterations", a.params().iterations())
          .put("parallelism", a.params().parallelism())
          .put("salt", Base64.getEncoder().encodeToString(a.salt()))
          .put("hash", Base64.getEncoder().encodeToString(a.hash()));
    }
    Path temp = file.resolveSibling(file.getFileName() + TEMP_SUFFIX);
    try {
      byte[] json = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
      if (json.length > MAX_FILE_BYTES) {
        // It could not be read again.
        throw new IOException();
      }
      writeNew(temp, json);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException | RuntimeException e) {
      throw new FileException(e);
    }
    accounts = changed;
    syncFolder();
  }

  /**
   * Syncs the folder, so that the file now in place is the one found after a power cut. If it
   * cannot, the file is still in use, and {@link #unsynced} until a later sync.
   */
  private void syncFolder() {
    try {
      folderSync.sync(file);
      if (unsynced) {
        log.event(Code.SIGN_IN_FILE_SYNCED).emit();
        unsynced = false;
      }
    } catch (IOException | RuntimeException e) {
      unsynced = true;
      log.event(Code.SIGN_IN_FILE_NOT_SYNCED).with(Field.EXCEPTION, e).emit();
    }
  }

  /** Writes an owner-only file through to the disk, in place of one an earlier write left. */
  static void writeNew(Path file, byte[] content) throws IOException {
    Files.deleteIfExists(file);
    try (WritableByteChannel channel = OwnerOnly.createAndOpen(file)) {
      ByteBuffer buffer = ByteBuffer.wrap(content);
      while (buffer.hasRemaining()) {
        channel.write(buffer);
      }
      if (!(channel instanceof FileChannel fc)) {
        throw new IOException();
      }
      fc.force(true);
    }
  }
}

package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The key file beside a book: wraps of the data key under a password or a machine key
 * (docs/schema-design.md D18.2). Synthetic secrets, canary strings, cheap Argon2 parameters except
 * where the default is the point.
 */
class KeyFileTest {

  private static final String CANARY_DIR = "CANARY_PERSON_KEYS_8d2b";
  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Base64.Decoder B64 = Base64.getDecoder();

  private static final byte[] PASSWORD = "CANARY_PASSWORD_5e1d".getBytes(UTF_8);

  @TempDir Path tmp;

  private ByteArrayOutputStream out;
  private Log log;
  private Path book;
  private byte[] dataKey;

  @BeforeEach
  void setUp() throws IOException {
    out = new ByteArrayOutputStream();
    log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
    book = Files.createDirectory(tmp.resolve(CANARY_DIR)).resolve("book.db");
    dataKey = new byte[32];
    for (int i = 0; i < dataKey.length; i++) {
      dataKey[i] = (byte) (0xA0 + i);
    }
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static BookKeyException.Reason reasonOf(Runnable action) {
    BookKeyException e = assertThrows(BookKeyException.class, action::run);
    assertNull(e.getMessage());
    assertNull(e.getCause());
    return e.reason();
  }

  private ObjectNode json() throws IOException {
    return (ObjectNode) JSON.readTree(Files.readAllBytes(KeyFile.pathFor(book)));
  }

  private void putJson(JsonNode node) throws IOException {
    Files.write(KeyFile.pathFor(book), JSON.writeValueAsBytes(node));
  }

  /** A valid first key file, in place of any an earlier step of the test left. */
  private KeyFile writeValid() throws IOException {
    Files.deleteIfExists(KeyFile.pathFor(book));
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    f.writeFirst(book, log);
    return f;
  }

  /** Puts {@code next} in place of the key file that is there. */
  private void replaceInPlace(KeyFile next) {
    next.replace(book, KeyFile.read(book, log).fileKeyId(), log);
  }

  private byte[] keyFileBytes() throws IOException {
    return Files.readAllBytes(KeyFile.pathFor(book));
  }

  private void assertNoPathLogged() {
    String logged = out.toString(UTF_8);
    assertFalse(logged.contains(CANARY_DIR), "no path in the log");
    assertFalse(logged.contains("book.db"), "no file name in the log");
    assertFalse(logged.contains("CANARY_PASSWORD_5e1d"), "no secret in the log");
  }

  private ObjectNode wrap(int i) throws IOException {
    return (ObjectNode) json().get("wraps").get(i);
  }

  /** Edits the written file's JSON with {@code edit}, then reads it. */
  private BookKeyException.Reason readAfter(Consumer<ObjectNode> edit) throws IOException {
    writeValid();
    ObjectNode root = json();
    edit.accept(root);
    putJson(root);
    return reasonOf(() -> KeyFile.read(book, log));
  }

  private static ObjectNode firstWrap(ObjectNode root) {
    return (ObjectNode) root.get("wraps").get(0);
  }

  private static String b64(byte[] bytes) {
    return Base64.getEncoder().encodeToString(bytes);
  }

  // ---- names -----------------------------------------------------------------------------------

  @Test
  void theConstantsAreTheFormatOnesAndTheHolderNames() {
    assertEquals(1, KeyFile.FORMAT_VERSION);
    assertEquals(16, KeyFile.FILE_KEY_ID_BYTES);
    assertEquals(12, KeyFile.NONCE_BYTES);
    assertEquals("password", KeyFile.PASSWORD);
    assertEquals("machine", KeyFile.MACHINE);
  }

  @Test
  void theKeyFileAndItsTempFileAreSiblingsNamedAfterTheBookFile() {
    assertEquals(book.resolveSibling("book.db.keys"), KeyFile.pathFor(book));
    assertEquals(book.resolveSibling("book.db.keys.tmp"), KeyFile.tempPathFor(book));
  }

  // ---- round trip and wrong secrets ------------------------------------------------------------

  @Test
  void aWrittenKeyFileReadsBackAndTheDataKeyUnwrapsWithThePassword() throws IOException {
    KeyFile created = writeValid();
    KeyFile read = KeyFile.read(book, log);

    assertEquals(List.of(KeyFile.PASSWORD), read.holders());
    assertEquals(16, read.fileKeyId().length);
    assertArrayEquals(created.fileKeyId(), read.fileKeyId());
    assertArrayEquals(dataKey, read.unwrap(KeyFile.PASSWORD, PASSWORD));
    assertArrayEquals(dataKey, created.unwrap(KeyFile.PASSWORD, PASSWORD));
  }

  @Test
  void aNewKeyFileGetsARandomFileKeyIdEachTime() {
    KeyFile a = KeyFile.create(dataKey, PASSWORD, CHEAP);
    KeyFile b = KeyFile.create(dataKey, PASSWORD, CHEAP);
    assertFalse(Arrays.equals(a.fileKeyId(), b.fileKeyId()));
  }

  @Test
  void fileKeyIdReturnsACopy() {
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    byte[] id = f.fileKeyId();
    Arrays.fill(id, (byte) 0);
    assertFalse(Arrays.equals(new byte[16], f.fileKeyId()));
  }

  @Test
  void unwrapReturnsANewArrayEachTime() {
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    byte[] first = f.unwrap(KeyFile.PASSWORD, PASSWORD);
    Arrays.fill(first, (byte) 0);
    assertArrayEquals(dataKey, f.unwrap(KeyFile.PASSWORD, PASSWORD));
  }

  @Test
  void aWrongPasswordIsUnlockFailed() throws IOException {
    writeValid();
    KeyFile read = KeyFile.read(book, log);
    byte[] wrong = "CANARY_PASSWORD_5e1e".getBytes(UTF_8);
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> read.unwrap(KeyFile.PASSWORD, wrong)));
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> read.unwrap(KeyFile.PASSWORD, new byte[0])));
  }

  @Test
  void unwrappingAHolderThatHasNoWrapIsUnlockFailed() {
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> f.unwrap(KeyFile.MACHINE, new byte[32])));
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> f.unwrap("018f0000-0000-7000-8000-000000000000", PASSWORD)));
  }

  @Test
  void thePasswordIsTakenAsGivenAndTheDecomposedFormOfAPasswordIsTheSameAfterNormalising() {
    byte[] composed = PasswordKey.utf8Nfc("Café CANARY");
    KeyFile f = KeyFile.create(dataKey, composed, CHEAP);
    assertArrayEquals(dataKey, f.unwrap(KeyFile.PASSWORD, PasswordKey.utf8Nfc("Café CANARY")));
  }

  // ---- what is stored ---------------------------------------------------------------------------

  @Test
  void thePublicCreateStoresTheDefaultArgonParametersInTheWrap() throws IOException {
    KeyFile.create(dataKey, PASSWORD).writeFirst(book, log);
    JsonNode w = wrap(0);
    assertEquals(65_536, w.get("memoryKib").asInt());
    assertEquals(3, w.get("iterations").asInt());
    assertEquals(4, w.get("parallelism").asInt());
    assertArrayEquals(dataKey, KeyFile.read(book, log).unwrap(KeyFile.PASSWORD, PASSWORD));
  }

  @Test
  void theFileHasTheDocumentedShape() throws IOException {
    KeyFile f = writeValid();
    ObjectNode root = json();
    assertEquals(1, root.get("format").asInt());
    assertArrayEquals(f.fileKeyId(), B64.decode(root.get("fileKeyId").asText()));
    ArrayNode wraps = (ArrayNode) root.get("wraps");
    assertEquals(1, wraps.size());
    JsonNode w = wraps.get(0);
    assertEquals("password", w.get("holder").asText());
    assertEquals("argon2id", w.get("kdf").asText());
    assertEquals(64, w.get("memoryKib").asInt());
    assertEquals(1, w.get("iterations").asInt());
    assertEquals(1, w.get("parallelism").asInt());
    assertEquals(16, B64.decode(w.get("salt").asText()).length);
    assertEquals(12, B64.decode(w.get("nonce").asText()).length);
    assertEquals(48, B64.decode(w.get("wrappedKey").asText()).length);
  }

  @Test
  void theWrapIsAes256GcmOverTheDerivedKeyWithTheVersionHolderAndFileKeyIdAsAssociatedData()
      throws Exception {
    KeyFile f = writeValid();
    JsonNode w = wrap(0);
    byte[] kek = PasswordKey.derive(PASSWORD, B64.decode(w.get("salt").asText()), CHEAP);
    byte[] aad =
        ByteBuffer.allocate(4 + "password".length() + 16)
            .putInt(1)
            .put("password".getBytes(UTF_8))
            .put(f.fileKeyId())
            .array();
    Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
    gcm.init(
        Cipher.DECRYPT_MODE,
        new SecretKeySpec(kek, "AES"),
        new GCMParameterSpec(128, B64.decode(w.get("nonce").asText())));
    gcm.updateAAD(aad);
    assertArrayEquals(dataKey, gcm.doFinal(B64.decode(w.get("wrappedKey").asText())));
  }

  @Test
  void twoWrapsOfTheSameKeyHaveDifferentSaltsAndNonces() throws IOException {
    String uid = "018f0000-0000-7000-8000-000000000001";
    KeyFile f =
        KeyFile.create(dataKey, PASSWORD, CHEAP)
            .withPasswordWrap(KeyFile.userHolder(uid), PASSWORD, dataKey, CHEAP);
    f.writeFirst(book, log);
    JsonNode a = wrap(0);
    JsonNode b = wrap(1);
    assertFalse(a.get("salt").asText().equals(b.get("salt").asText()));
    assertFalse(a.get("nonce").asText().equals(b.get("nonce").asText()));
    assertFalse(a.get("wrappedKey").asText().equals(b.get("wrappedKey").asText()));
  }

  @Test
  void eachWrapStoresItsOwnArgonParameters() throws IOException {
    String uid = "018f0000-0000-7000-8000-000000000001";
    KeyFile f =
        KeyFile.create(dataKey, PASSWORD, CHEAP)
            .withPasswordWrap(
                KeyFile.userHolder(uid), PASSWORD, dataKey, new PasswordKey.Params(128, 2, 2));
    f.writeFirst(book, log);
    ObjectNode root = json();
    JsonNode user = null;
    JsonNode shared = null;
    for (JsonNode w : root.get("wraps")) {
      if (w.get("holder").asText().equals(uid)) {
        user = w;
      } else {
        shared = w;
      }
    }
    assertNotNull(user);
    assertNotNull(shared);
    assertEquals(128, user.get("memoryKib").asInt());
    assertEquals(2, user.get("iterations").asInt());
    assertEquals(2, user.get("parallelism").asInt());
    assertEquals(64, shared.get("memoryKib").asInt());
    assertEquals(1, shared.get("iterations").asInt());
    assertEquals(1, shared.get("parallelism").asInt());
    KeyFile read = KeyFile.read(book, log);
    assertArrayEquals(dataKey, read.unwrap(uid, PASSWORD));
    assertArrayEquals(dataKey, read.unwrap(KeyFile.PASSWORD, PASSWORD));
  }

  @Test
  void theFileHoldsNeitherThePasswordNorTheDataKeyInAnyForm() throws IOException {
    writeValid();
    String text = Files.readString(KeyFile.pathFor(book));
    assertFalse(text.contains("CANARY_PASSWORD_5e1d"));
    assertFalse(text.contains(b64(PASSWORD)));
    assertFalse(text.contains(b64(dataKey)));
    assertFalse(text.contains(java.util.HexFormat.of().formatHex(dataKey)));
  }

  // ---- AAD binding -----------------------------------------------------------------------------

  @Test
  void aWrapRenamedToAnotherHolderFailsTheGcmCheck() throws IOException {
    String uid = "018f0000-0000-7000-8000-000000000001";
    KeyFile.create(dataKey, PASSWORD, CHEAP)
        .withPasswordWrap(KeyFile.userHolder(uid), PASSWORD, dataKey, CHEAP)
        .without(KeyFile.PASSWORD)
        .writeFirst(book, log);
    ObjectNode root = json();
    firstWrap(root).put("holder", KeyFile.PASSWORD);
    putJson(root);

    KeyFile read = KeyFile.read(book, log);
    assertEquals(List.of(KeyFile.PASSWORD), read.holders());
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> read.unwrap(KeyFile.PASSWORD, PASSWORD)));
  }

  @Test
  void aChangedFileKeyIdFailsTheGcmCheck() throws IOException {
    writeValid();
    ObjectNode root = json();
    byte[] id = B64.decode(root.get("fileKeyId").asText());
    id[0] ^= 1;
    root.put("fileKeyId", b64(id));
    putJson(root);

    KeyFile read = KeyFile.read(book, log);
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> read.unwrap(KeyFile.PASSWORD, PASSWORD)));
  }

  @Test
  void aWrapMovedToAnotherFilesFileKeyIdFailsTheGcmCheck() throws IOException {
    writeValid();
    ObjectNode mine = json();
    ObjectNode other = (ObjectNode) JSON.readTree(JSON.writeValueAsBytes(mine));
    // Another file's wrap, same password, the same data key: only the file_key_id differs.
    replaceInPlace(KeyFile.create(dataKey, PASSWORD, CHEAP));
    ObjectNode foreign = json();
    other.set("fileKeyId", foreign.get("fileKeyId"));
    putJson(other);
    KeyFile read = KeyFile.read(book, log);
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> read.unwrap(KeyFile.PASSWORD, PASSWORD)));
  }

  @Test
  void aTamperedWrappedKeyFailsTheGcmCheck() throws IOException {
    writeValid();
    ObjectNode root = json();
    byte[] wrapped = B64.decode(firstWrap(root).get("wrappedKey").asText());
    wrapped[5] ^= 1;
    firstWrap(root).put("wrappedKey", b64(wrapped));
    putJson(root);
    KeyFile read = KeyFile.read(book, log);
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> read.unwrap(KeyFile.PASSWORD, PASSWORD)));
  }

  // ---- holders ---------------------------------------------------------------------------------

  @Test
  void aUserHolderIsTheUidAndAnythingElseIsRefused() {
    String uid = "018f0000-0000-7000-8000-000000000001";
    assertEquals(uid, KeyFile.userHolder(uid));
    assertThrows(IllegalArgumentException.class, () -> KeyFile.userHolder("password"));
    assertThrows(IllegalArgumentException.class, () -> KeyFile.userHolder("machine"));
    assertThrows(IllegalArgumentException.class, () -> KeyFile.userHolder(""));
    assertThrows(IllegalArgumentException.class, () -> KeyFile.userHolder(uid.toUpperCase()));
    assertThrows(IllegalArgumentException.class, () -> KeyFile.userHolder(uid + "x"));
  }

  @Test
  void aUserWrapUnlocksWithItsOwnPasswordAndKeepsTheSharedWrap() {
    String uid = "018f0000-0000-7000-8000-000000000001";
    byte[] userPassword = "CANARY_USER_PASSWORD_3c4a".getBytes(UTF_8);
    KeyFile f =
        KeyFile.create(dataKey, PASSWORD, CHEAP)
            .withPasswordWrap(KeyFile.userHolder(uid), userPassword, dataKey, CHEAP);
    f.writeFirst(book, log);

    KeyFile read = KeyFile.read(book, log);
    assertEquals(List.of(KeyFile.PASSWORD, uid), read.holders());
    assertArrayEquals(dataKey, read.unwrap(uid, userPassword));
    assertArrayEquals(dataKey, read.unwrap(KeyFile.PASSWORD, PASSWORD));
    assertEquals(BookKeyException.Reason.UNLOCK_FAILED, reasonOf(() -> read.unwrap(uid, PASSWORD)));
  }

  @Test
  void aPasswordWrapForAnotherHolderIsRefusedAtMakingTime() {
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    assertThrows(
        IllegalArgumentException.class,
        () -> f.withPasswordWrap("not-a-holder", PASSWORD, dataKey, CHEAP));
    assertThrows(
        IllegalArgumentException.class,
        () -> f.withPasswordWrap(KeyFile.MACHINE, PASSWORD, dataKey, CHEAP));
  }

  @Test
  void withPasswordWrapReplacesTheWrapOfThatHolderAndLeavesTheOriginalUnchanged() {
    KeyFile original = KeyFile.create(dataKey, PASSWORD, CHEAP);
    byte[] changed = "CANARY_NEW_PASSWORD_77aa".getBytes(UTF_8);
    KeyFile replaced = original.withPasswordWrap(KeyFile.PASSWORD, changed, dataKey, CHEAP);

    assertEquals(List.of(KeyFile.PASSWORD), replaced.holders());
    assertArrayEquals(dataKey, replaced.unwrap(KeyFile.PASSWORD, changed));
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> replaced.unwrap(KeyFile.PASSWORD, PASSWORD)));
    assertArrayEquals(dataKey, original.unwrap(KeyFile.PASSWORD, PASSWORD));
    assertArrayEquals(original.fileKeyId(), replaced.fileKeyId());
  }

  @Test
  void aMachineWrapUsesTheMachineKeyDirectlyAndRoundTrips() throws IOException {
    byte[] machine = new byte[32];
    for (int i = 0; i < machine.length; i++) {
      machine[i] = (byte) (0x40 + i);
    }
    KeyFile.create(dataKey, PASSWORD, CHEAP)
        .withMachineWrap(machine, dataKey)
        .writeFirst(book, log);

    JsonNode m = null;
    for (JsonNode w : json().get("wraps")) {
      if (w.get("holder").asText().equals("machine")) {
        m = w;
      }
    }
    assertNotNull(m);
    assertEquals("none", m.get("kdf").asText());
    assertEquals(12, B64.decode(m.get("nonce").asText()).length);
    assertEquals(48, B64.decode(m.get("wrappedKey").asText()).length);
    assertFalse(m.has("salt"));

    KeyFile read = KeyFile.read(book, log);
    assertEquals(List.of(KeyFile.PASSWORD, KeyFile.MACHINE), read.holders());
    assertArrayEquals(dataKey, read.unwrap(KeyFile.MACHINE, machine));
    byte[] wrong = machine.clone();
    wrong[31] ^= 1;
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED, reasonOf(() -> read.unwrap(KeyFile.MACHINE, wrong)));
  }

  @Test
  void withoutDropsOneHolderAndLeavesTheOthers() {
    byte[] machine = new byte[32];
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP).withMachineWrap(machine, dataKey);
    KeyFile less = f.without(KeyFile.MACHINE);
    assertEquals(List.of(KeyFile.PASSWORD), less.holders());
    assertEquals(List.of(KeyFile.PASSWORD, KeyFile.MACHINE), f.holders());
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> less.unwrap(KeyFile.MACHINE, machine)));
    assertEquals(
        List.of(KeyFile.PASSWORD), less.without("018f0000-0000-7000-8000-000000000009").holders());
  }

  // ---- files -----------------------------------------------------------------------------------

  @Test
  void readingAMissingKeyFileIsNotFound() {
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_NOT_FOUND, reasonOf(() -> KeyFile.read(book, log)));
  }

  @Test
  void theKeyFileIsOwnerOnlyAndNoTempFileIsLeft() throws IOException {
    assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"));
    writeValid();
    assertEquals(
        "rw-------",
        PosixFilePermissions.toString(Files.getPosixFilePermissions(KeyFile.pathFor(book))));
    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
  }

  @Test
  void writingReplacesAnExistingKeyFileAtomicallyAndLeavesNoTempFile() throws IOException {
    writeValid();
    byte[] other = "CANARY_PASSWORD_other_21".getBytes(UTF_8);
    KeyFile second = KeyFile.create(dataKey, other, CHEAP);
    replaceInPlace(second);

    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
    KeyFile read = KeyFile.read(book, log);
    assertArrayEquals(second.fileKeyId(), read.fileKeyId());
    assertArrayEquals(dataKey, read.unwrap(KeyFile.PASSWORD, other));
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> read.unwrap(KeyFile.PASSWORD, PASSWORD)));
    try (var siblings = Files.list(book.getParent())) {
      assertEquals(1, siblings.count(), "only the key file is in the folder");
    }
  }

  @Test
  void aKeyFileReplacedByAnotherOwnerOnlyFileStaysOwnerOnly() throws IOException {
    assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"));
    writeValid();
    Files.setPosixFilePermissions(
        KeyFile.pathFor(book), PosixFilePermissions.fromString("rw-r--r--"));
    replaceInPlace(KeyFile.create(dataKey, PASSWORD, CHEAP));
    assertEquals(
        "rw-------",
        PosixFilePermissions.toString(Files.getPosixFilePermissions(KeyFile.pathFor(book))));
  }

  @Test
  void aTempFileAlreadyThereMakesWriteFailAndLeavesTheKeyFileAlone() throws IOException {
    writeValid();
    byte[] before = Files.readAllBytes(KeyFile.pathFor(book));
    Files.writeString(KeyFile.tempPathFor(book), "leftover");

    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_WRITE_FAILED, reasonOf(() -> replaceInPlace(f)));
    assertArrayEquals(before, Files.readAllBytes(KeyFile.pathFor(book)));
    assertEquals("leftover", Files.readString(KeyFile.tempPathFor(book)));
  }

  @Test
  void aWrapAskingMoreMemoryThanTheHeapAllowsIsInvalidBeforeAnyDerivation() throws IOException {
    // Made cheap, then its stored cost raised to 1 GiB in the JSON, so no step of this test
    // derives with that cost: creating the wrap with it would need 1 GiB of heap.
    KeyFile cheap = KeyFile.create(dataKey, PASSWORD, CHEAP);
    ObjectNode root = (ObjectNode) JSON.readTree(cheap.toJson());
    firstWrap(root).put("memoryKib", 1_048_576);
    KeyFile costly = KeyFile.parse(JSON.writeValueAsBytes(root));

    // A 1 GiB cost on a 1 GiB heap: refused before Argon2id allocates anything.
    long heap = 1024L * 1024 * 1024;
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_INVALID,
        reasonOf(() -> costly.unwrap(KeyFile.PASSWORD, PASSWORD, heap)));
    assertArrayEquals(dataKey, cheap.unwrap(KeyFile.PASSWORD, PASSWORD, heap));
  }

  @Test
  void aWrapAtTheDefaultCostIsNeverRefusedForTheHeap() throws IOException {
    // The default cost on a heap under four times it (128 MiB): derived, not refused as invalid.
    // The wrap was made at a cheaper cost, so the key derived at the default does not open it:
    // UNLOCK_FAILED shows the derivation ran.
    KeyFile cheap = KeyFile.create(dataKey, PASSWORD, CHEAP);
    ObjectNode root = (ObjectNode) JSON.readTree(cheap.toJson());
    firstWrap(root).put("memoryKib", PasswordKey.Params.DEFAULT.memoryKib());
    KeyFile atDefault = KeyFile.parse(JSON.writeValueAsBytes(root));
    long heap = 128L * 1024 * 1024;
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> atDefault.unwrap(KeyFile.PASSWORD, PASSWORD, heap)));
  }

  @Test
  void somethingAtTheKeyFilesPathThatIsNotAFileIsInvalidNotMissing() throws IOException {
    Files.createDirectory(KeyFile.pathFor(book));
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_INVALID, reasonOf(() -> KeyFile.read(book, log)));
  }

  @Test
  void aDanglingLinkAtTheKeyFilesPathIsInvalidNotMissing() throws IOException {
    try {
      Files.createSymbolicLink(KeyFile.pathFor(book), tmp.resolve("no_such_target.keys"));
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "symbolic links are not available here");
    }
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_INVALID, reasonOf(() -> KeyFile.read(book, log)));
  }

  @Test
  void deleteLeftoverLeavesAFolderOrALinkAtTheTempNameAlone() throws IOException {
    Path temp = KeyFile.tempPathFor(book);
    Files.createDirectory(temp);
    KeyFile.deleteLeftover(book, log);
    assertTrue(Files.isDirectory(temp));
    Files.delete(temp);

    Path target = Files.writeString(tmp.resolve("someone_elses.txt"), "kept");
    try {
      Files.createSymbolicLink(temp, target);
    } catch (UnsupportedOperationException | IOException e) {
      return; // no symbolic links here
    }
    KeyFile.deleteLeftover(book, log);
    assertTrue(Files.isSymbolicLink(temp));
    assertEquals("kept", Files.readString(target));
  }

  @Test
  void deleteLeftoverLeavesAFileTooLargeToBeAKeyFileAlone() throws IOException {
    Path temp = KeyFile.tempPathFor(book);
    Files.write(temp, new byte[64 * 1024 + 1]);
    KeyFile.deleteLeftover(book, log);
    assertTrue(Files.exists(temp));
  }

  @Test
  void aKeyFileTooLargeToReadIsNeverWrittenAndTheOldOneIsKept() throws IOException {
    writeValid();
    byte[] before = Files.readAllBytes(KeyFile.pathFor(book));
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    // Enough user wraps to pass the 64 KiB a reader accepts.
    for (int i = 0; i < 250; i++) {
      f = f.withPasswordWrap(KeyFile.userHolder(Uid.next()), PASSWORD, dataKey, CHEAP);
    }
    KeyFile big = f;
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_WRITE_FAILED, reasonOf(() -> replaceInPlace(big)));
    assertArrayEquals(before, Files.readAllBytes(KeyFile.pathFor(book)));
    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
    KeyFile.read(book, log).unwrap(KeyFile.PASSWORD, PASSWORD);
  }

  @Test
  void aWriteIntoAFolderThatDoesNotExistFailsAsWriteFailed() {
    Path nowhere = tmp.resolve("no_such_folder").resolve("book.db");
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_WRITE_FAILED,
        reasonOf(() -> f.writeFirst(nowhere, log)));
  }

  @Test
  void deleteLeftoverRemovesATempFileAndIgnoresItsAbsence() throws IOException {
    KeyFile.deleteLeftover(book, log);
    Files.writeString(KeyFile.tempPathFor(book), "leftover");
    KeyFile.deleteLeftover(book, log);
    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
  }

  @Test
  void deleteLeftoverDoesNotTouchTheKeyFileOrTheBook() throws IOException {
    writeValid();
    Files.writeString(book, "synthetic book bytes");
    Files.writeString(KeyFile.tempPathFor(book), "leftover");
    KeyFile.deleteLeftover(book, log);
    assertTrue(Files.exists(KeyFile.pathFor(book)));
    assertEquals("synthetic book bytes", Files.readString(book));
    assertFalse(out.toString(UTF_8).contains(CANARY_DIR));
  }

  @Test
  void aWriteAfterDeletingTheLeftoverSucceeds() throws IOException {
    Files.writeString(KeyFile.tempPathFor(book), "leftover");
    KeyFile.deleteLeftover(book, log);
    writeValid();
    assertTrue(Files.exists(KeyFile.pathFor(book)));
  }

  // ---- a first write, a replacement, and overlapping writes (issue #290) ------------------------

  @Test
  void aFirstWriteNeverReplacesAnythingAtTheKeyFilesName() throws IOException {
    Path keys = KeyFile.pathFor(book);
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);

    writeValid();
    byte[] another = keyFileBytes();
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_EXISTS, reasonOf(() -> f.writeFirst(book, log)));
    assertArrayEquals(another, keyFileBytes());

    Files.writeString(keys, "CANARY_UNRELATED_FILE_c41e");
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_EXISTS, reasonOf(() -> f.writeFirst(book, log)));
    assertEquals("CANARY_UNRELATED_FILE_c41e", Files.readString(keys));

    Files.delete(keys);
    Files.createDirectory(keys);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_EXISTS, reasonOf(() -> f.writeFirst(book, log)));
    assertTrue(Files.isDirectory(keys));

    assertFalse(Files.exists(KeyFile.tempPathFor(book)), "its own temporary file is deleted");
    assertTrue(out.toString(UTF_8).contains("BOOK_KEY_FILE_EXISTS"));
    assertFalse(out.toString(UTF_8).contains("CANARY_UNRELATED_FILE_c41e"));
    assertNoPathLogged();
  }

  @Test
  void aFirstWriteLeavesADanglingLinkAlone() throws IOException {
    Path target = tmp.resolve("no_such_target.keys");
    try {
      Files.createSymbolicLink(KeyFile.pathFor(book), target);
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "symbolic links are not available here");
    }
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_EXISTS, reasonOf(() -> f.writeFirst(book, log)));
    assertTrue(Files.isSymbolicLink(KeyFile.pathFor(book)));
    assertFalse(Files.exists(target), "nothing is written through the link");
  }

  @Test
  void aFileThatAppearsWhileAFirstWriteRunsIsNotReplaced() throws IOException {
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_EXISTS,
        reasonOf(() -> f.writeFirst(book, log, () -> put(KeyFile.pathFor(book), "appeared"))));
    assertEquals("appeared", Files.readString(KeyFile.pathFor(book)));
    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
  }

  @Test
  void aReplacementOfAKeyFileWithAnotherFileKeyIdIsRefused() throws IOException {
    KeyFile mine = writeValid();
    replaceInPlace(KeyFile.create(dataKey, PASSWORD, CHEAP));
    byte[] another = keyFileBytes();

    KeyFile changed = mine.withPasswordWrap(KeyFile.PASSWORD, PASSWORD, dataKey, CHEAP);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_CHANGED,
        reasonOf(() -> changed.replace(book, mine.fileKeyId(), log)));

    assertArrayEquals(another, keyFileBytes());
    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
    assertTrue(out.toString(UTF_8).contains("BOOK_KEY_FILE_CHANGED"));
    assertNoPathLogged();
  }

  @Test
  void aReplacementOfAMissingOrUnreadableKeyFileIsRefused() throws IOException {
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_CHANGED,
        reasonOf(() -> f.replace(book, f.fileKeyId(), log)));
    assertFalse(Files.exists(KeyFile.pathFor(book)));

    Files.writeString(KeyFile.pathFor(book), "not json");
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_CHANGED,
        reasonOf(() -> f.replace(book, f.fileKeyId(), log)));
    assertEquals("not json", Files.readString(KeyFile.pathFor(book)));
    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
  }

  @Test
  void aWriteNeitherPublishesNorDeletesATemporaryFileItDidNotMake() throws IOException {
    KeyFile first = writeValid();
    byte[] before = keyFileBytes();
    KeyFile f = first.withPasswordWrap(KeyFile.PASSWORD, PASSWORD, dataKey, CHEAP);
    Path temp = KeyFile.tempPathFor(book);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_WRITE_FAILED,
        reasonOf(() -> f.replace(book, first.fileKeyId(), log, () -> put(temp, "another's"))));
    assertArrayEquals(before, keyFileBytes());
    assertEquals("another's", Files.readString(temp));
  }

  @Test
  void aPartlyWrittenTemporaryFileIsNeverPublishedAndIsDeleted() throws IOException {
    KeyFile first = writeValid();
    byte[] before = keyFileBytes();
    KeyFile f = first.withPasswordWrap(KeyFile.PASSWORD, PASSWORD, dataKey, CHEAP);
    Path temp = KeyFile.tempPathFor(book);
    String half = new String(f.toJson(), UTF_8).substring(0, 100);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_WRITE_FAILED,
        reasonOf(() -> f.replace(book, first.fileKeyId(), log, () -> put(temp, half))));
    assertArrayEquals(before, keyFileBytes());
    assertFalse(Files.exists(temp));
  }

  @Test
  void twoOverlappingReplacementsRunOneAfterTheOther() throws Exception {
    KeyFile start = writeValid();
    KeyFile a = start.withPasswordWrap(KeyFile.PASSWORD, PASSWORD, dataKey, CHEAP);
    KeyFile b = start.withPasswordWrap(KeyFile.PASSWORD, PASSWORD, dataKey, CHEAP);
    FutureTask<Void> second = new FutureTask<>(() -> b.replace(book, start.fileKeyId(), log), null);

    a.replace(book, start.fileKeyId(), log, () -> startAndWaitUntilBlocked(second));
    second.get(30, TimeUnit.SECONDS);

    assertArrayEquals(b.toJson(), keyFileBytes(), "the later write, whole");
    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
  }

  @Test
  void twoOverlappingFirstWritesLeaveTheOneThatSucceeded() throws Exception {
    KeyFile a = KeyFile.create(dataKey, PASSWORD, CHEAP);
    KeyFile b = KeyFile.create(dataKey, PASSWORD, CHEAP);
    FutureTask<BookKeyException.Reason> second =
        new FutureTask<>(() -> reasonOf(() -> b.writeFirst(book, log)));

    a.writeFirst(book, log, () -> startAndWaitUntilBlocked(second));

    assertEquals(BookKeyException.Reason.BOOK_KEY_FILE_EXISTS, second.get(30, TimeUnit.SECONDS));
    assertArrayEquals(a.toJson(), keyFileBytes());
    assertFalse(Files.exists(KeyFile.tempPathFor(book)));
  }

  @Test
  void theLeftoverSweepWaitsForAWriteInProgress() throws Exception {
    KeyFile f = KeyFile.create(dataKey, PASSWORD, CHEAP);
    FutureTask<Void> sweep = new FutureTask<>(() -> KeyFile.deleteLeftover(book, log), null);
    f.writeFirst(book, log, () -> startAndWaitUntilBlocked(sweep));
    sweep.get(30, TimeUnit.SECONDS);
    assertArrayEquals(f.toJson(), keyFileBytes());
  }

  @Test
  void setAsideMakesTheNameFreeAndKeepsWhatWasThere() throws IOException {
    KeyFile.setAside(book, log);
    writeValid();
    byte[] old = keyFileBytes();
    KeyFile.setAside(book, log);
    assertFalse(Files.exists(KeyFile.pathFor(book)));
    assertArrayEquals(old, Files.readAllBytes(Rekey.unusedKeyFilePathFor(book)));
    assertTrue(out.toString(UTF_8).contains("book.key_file_unused"));
    assertNoPathLogged();
  }

  private static void put(Path file, String text) {
    try {
      Files.writeString(file, text);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Runs the task in another thread and returns once it waits for the write that called this. */
  private static void startAndWaitUntilBlocked(FutureTask<?> task) {
    Thread t = new Thread(task);
    t.setDaemon(true);
    t.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (t.getState() != Thread.State.BLOCKED) {
      assertTrue(t.isAlive() && System.nanoTime() < deadline, "the other write did not wait");
      Thread.onSpinWait();
    }
  }

  // ---- invalid files ---------------------------------------------------------------------------

  private void assertInvalidAfter(Consumer<ObjectNode> edit) throws IOException {
    assertEquals(BookKeyException.Reason.BOOK_KEY_FILE_INVALID, readAfter(edit));
  }

  @Test
  void anEmptyFileOrOneThatIsNotJsonIsInvalid() throws IOException {
    for (String text : new String[] {"", "not json", "{", "[]", "null", "\"CANARY_TEXT\""}) {
      Files.writeString(KeyFile.pathFor(book), text);
      assertEquals(
          BookKeyException.Reason.BOOK_KEY_FILE_INVALID,
          reasonOf(() -> KeyFile.read(book, log)),
          text);
    }
  }

  @Test
  void aFormatOtherThanOneIsInvalid() throws IOException {
    assertInvalidAfter(r -> r.put("format", 2));
    assertInvalidAfter(r -> r.put("format", 0));
    assertInvalidAfter(r -> r.put("format", "1"));
    assertInvalidAfter(r -> r.remove("format"));
  }

  @Test
  void aMissingOrBadFileKeyIdIsInvalid() throws IOException {
    assertInvalidAfter(r -> r.remove("fileKeyId"));
    assertInvalidAfter(r -> r.put("fileKeyId", b64(new byte[15])));
    assertInvalidAfter(r -> r.put("fileKeyId", b64(new byte[17])));
    assertInvalidAfter(r -> r.put("fileKeyId", "!!!not base64!!!"));
    assertInvalidAfter(r -> r.put("fileKeyId", 7));
  }

  @Test
  void missingWrapsOrAWrapThatIsNotAnObjectIsInvalid() throws IOException {
    assertInvalidAfter(r -> r.remove("wraps"));
    assertInvalidAfter(r -> r.put("wraps", "x"));
    assertInvalidAfter(
        r -> ((ArrayNode) r.get("wraps")).set(0, JSON.getNodeFactory().textNode("x")));
  }

  @Test
  void aWrapMissingAFieldOrWithAWrongLengthFieldIsInvalid() throws IOException {
    for (String field :
        new String[] {
          "holder", "kdf", "nonce", "wrappedKey", "salt", "memoryKib", "iterations", "parallelism"
        }) {
      assertInvalidAfter(r -> firstWrap(r).remove(field));
    }
    assertInvalidAfter(r -> firstWrap(r).put("nonce", b64(new byte[11])));
    assertInvalidAfter(r -> firstWrap(r).put("nonce", b64(new byte[13])));
    assertInvalidAfter(r -> firstWrap(r).put("wrappedKey", b64(new byte[47])));
    assertInvalidAfter(r -> firstWrap(r).put("wrappedKey", b64(new byte[49])));
    assertInvalidAfter(r -> firstWrap(r).put("salt", b64(new byte[15])));
    assertInvalidAfter(r -> firstWrap(r).put("salt", b64(new byte[17])));
    assertInvalidAfter(r -> firstWrap(r).put("nonce", "!!!"));
    assertInvalidAfter(r -> firstWrap(r).put("wrappedKey", "!!!"));
  }

  @Test
  void anUnknownKdfIsInvalid() throws IOException {
    assertInvalidAfter(r -> firstWrap(r).put("kdf", "scrypt"));
    assertInvalidAfter(r -> firstWrap(r).put("kdf", "ARGON2ID"));
    assertInvalidAfter(r -> firstWrap(r).put("kdf", ""));
  }

  @Test
  void aHolderThatIsNeitherPasswordNorMachineNorAUidIsInvalid() throws IOException {
    assertInvalidAfter(r -> firstWrap(r).put("holder", "Password"));
    assertInvalidAfter(r -> firstWrap(r).put("holder", "root"));
    assertInvalidAfter(r -> firstWrap(r).put("holder", ""));
    assertInvalidAfter(r -> firstWrap(r).put("holder", "018F0000-0000-7000-8000-000000000001"));
    assertInvalidAfter(r -> firstWrap(r).put("holder", 5));
  }

  @Test
  void twoWrapsForTheSameHolderAreInvalid() throws IOException {
    assertInvalidAfter(r -> ((ArrayNode) r.get("wraps")).add(firstWrap(r).deepCopy()));
  }

  @Test
  void argonParametersOutOfRangeAreInvalid() throws IOException {
    assertInvalidAfter(r -> firstWrap(r).put("memoryKib", 0));
    assertInvalidAfter(r -> firstWrap(r).put("memoryKib", 7));
    assertInvalidAfter(r -> firstWrap(r).put("memoryKib", 2_097_153));
    assertInvalidAfter(r -> firstWrap(r).put("iterations", 0));
    assertInvalidAfter(r -> firstWrap(r).put("iterations", 65));
    assertInvalidAfter(r -> firstWrap(r).put("parallelism", 0));
    assertInvalidAfter(r -> firstWrap(r).put("parallelism", 17));
    // 8 KiB per lane: 64 KiB is too little for 9 lanes.
    assertInvalidAfter(r -> firstWrap(r).put("parallelism", 9));
    assertInvalidAfter(r -> firstWrap(r).put("memoryKib", "64"));
    assertInvalidAfter(r -> firstWrap(r).put("iterations", 1.5));
  }

  @Test
  void aNoneKdfOnAHolderOtherThanMachineIsInvalid() throws IOException {
    byte[] machine = new byte[32];
    KeyFile.create(dataKey, PASSWORD, CHEAP)
        .withMachineWrap(machine, dataKey)
        .without(KeyFile.PASSWORD)
        .writeFirst(book, log);
    ObjectNode root = json();
    firstWrap(root).put("holder", KeyFile.PASSWORD);
    putJson(root);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_INVALID, reasonOf(() -> KeyFile.read(book, log)));

    ObjectNode asUser = json();
    firstWrap(asUser).put("holder", "018f0000-0000-7000-8000-000000000001");
    putJson(asUser);
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_INVALID, reasonOf(() -> KeyFile.read(book, log)));
  }

  @Test
  void anInvalidFileNeverGetsItsContentIntoTheLog() throws IOException {
    Files.writeString(KeyFile.pathFor(book), "CANARY_KEYFILE_BODY_66b1");
    reasonOf(() -> KeyFile.read(book, log));
    String logged = out.toString(UTF_8);
    assertFalse(logged.contains("CANARY_KEYFILE_BODY_66b1"));
    assertFalse(logged.contains(CANARY_DIR));
  }
}

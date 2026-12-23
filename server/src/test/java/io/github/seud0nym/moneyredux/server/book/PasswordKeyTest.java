package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/** Argon2id password keys (docs/schema-design.md D18.2). Synthetic passwords, canary strings. */
class PasswordKeyTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);

  /** Salt of the known-answer vectors: bytes 0x00..0x0f. */
  private static byte[] counting16() {
    byte[] salt = new byte[16];
    for (int i = 0; i < salt.length; i++) {
      salt[i] = (byte) i;
    }
    return salt;
  }

  @Test
  void theConstantsAre16ByteSaltsAnd32ByteKeys() {
    assertEquals(16, PasswordKey.SALT_BYTES);
    assertEquals(32, PasswordKey.KEY_BYTES);
  }

  @Test
  void theDefaultParametersAre64MibThreePassesFourLanes() {
    assertEquals(65_536, PasswordKey.Params.DEFAULT.memoryKib());
    assertEquals(3, PasswordKey.Params.DEFAULT.iterations());
    assertEquals(4, PasswordKey.Params.DEFAULT.parallelism());
  }

  @Test
  void parametersAtTheLimitsAreAccepted() {
    new PasswordKey.Params(8, 1, 1);
    new PasswordKey.Params(128, 64, 16);
    new PasswordKey.Params(1_048_576, 1, 1);
    new PasswordKey.Params(1_048_576, 64, 16);
  }

  @Test
  void aCostAboveTheDefaultIsAffordableOnlyWithinAQuarterOfTheHeap() {
    long mib = 1024L * 1024;
    // Up to the default's 64 MiB, any heap: the app writes the default, so it must read it.
    assertTrue(PasswordKey.Params.DEFAULT.affordable(128 * mib));
    assertTrue(PasswordKey.Params.DEFAULT.affordable(64 * mib));
    assertTrue(new PasswordKey.Params(65_536, 64, 16).affordable(128 * mib));
    // Above it, a quarter of the heap.
    assertTrue(new PasswordKey.Params(65_537, 3, 4).affordable(256 * mib + 4096));
    assertFalse(new PasswordKey.Params(65_537, 3, 4).affordable(256 * mib + 4095));
    assertFalse(new PasswordKey.Params(1_048_576, 1, 1).affordable(2048 * mib));
    assertTrue(new PasswordKey.Params(1_048_576, 1, 1).affordable(4096 * mib));
  }

  @Test
  void parametersOutOfRangeAreRefused() {
    // parallelism 1..16
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(1024, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(1024, 1, 17));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(1024, 1, -1));
    // iterations 1..64
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(1024, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(1024, 65, 1));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(1024, -1, 1));
    // memory at least 8 KiB per lane, at most 1 GiB
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(7, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(31, 1, 4));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(0, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(-65_536, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(1_048_577, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> new PasswordKey.Params(2_097_152, 1, 1));
  }

  @Test
  void utf8NfcOfADecomposedAndAComposedStringIsTheSameBytes() {
    String composed = "Café CANARY";
    String decomposed = "Café CANARY";
    assertFalse(composed.equals(decomposed));
    assertEquals("436166c3a92043414e415259", HEX.formatHex(PasswordKey.utf8Nfc(composed)));
    assertEquals("436166c3a92043414e415259", HEX.formatHex(PasswordKey.utf8Nfc(decomposed)));
    assertArrayEquals(
        Normalizer.normalize(decomposed, Normalizer.Form.NFC).getBytes(UTF_8),
        PasswordKey.utf8Nfc(decomposed));
  }

  @Test
  void utf8NfcOfPlainAsciiIsItsAsciiBytes() {
    assertArrayEquals(
        "CANARY_PASSWORD_5e1d".getBytes(UTF_8), PasswordKey.utf8Nfc("CANARY_PASSWORD_5e1d"));
  }

  @Test
  void utf8NfcOfAnyCharSequenceWorks() {
    assertArrayEquals(
        "CANARY_PASSWORD_5e1d".getBytes(UTF_8),
        PasswordKey.utf8Nfc(new StringBuilder("CANARY_PASSWORD_5e1d")));
  }

  @Test
  void utf8NfcOfAnEmptyPasswordIsAnEmptyArray() {
    assertEquals(0, PasswordKey.utf8Nfc("").length);
  }

  @Test
  void utf8NfcGivesANewArrayEachTimeSoTheCallerCanZeroIt() {
    byte[] first = PasswordKey.utf8Nfc("CANARY_PASSWORD_5e1d");
    Arrays.fill(first, (byte) 0);
    assertArrayEquals(
        "CANARY_PASSWORD_5e1d".getBytes(UTF_8), PasswordKey.utf8Nfc("CANARY_PASSWORD_5e1d"));
    assertNotSame(PasswordKey.utf8Nfc("x"), PasswordKey.utf8Nfc("x"));
  }

  @Test
  void deriveMatchesTheReferenceVectorForTheDefaultParameters() {
    byte[] key =
        PasswordKey.derive(
            "CANARY_PASSWORD_5e1d".getBytes(UTF_8), counting16(), PasswordKey.Params.DEFAULT);
    assertEquals(
        "dc9d75d1e27861b0675ff86eeda55cf3e56b4b40a8c277d07b6b350106964829", HEX.formatHex(key));
  }

  @Test
  void deriveMatchesTheReferenceVectorForANormalisedNonAsciiPassword() {
    String expected = "8a1d72a3e60cc8611a66a584b25af04eb10387b1c1e5f96d08a106e8546c6c46";
    for (String password : new String[] {"Café CANARY", "Café CANARY"}) {
      byte[] key = PasswordKey.derive(PasswordKey.utf8Nfc(password), counting16(), CHEAP);
      assertEquals(expected, HEX.formatHex(key));
    }
  }

  @Test
  void deriveGivesA32ByteKeyThatIsRepeatableForTheSameInputs() {
    byte[] a = PasswordKey.derive("CANARY_PASSWORD_5e1d".getBytes(UTF_8), counting16(), CHEAP);
    byte[] b = PasswordKey.derive("CANARY_PASSWORD_5e1d".getBytes(UTF_8), counting16(), CHEAP);
    assertEquals(32, a.length);
    assertArrayEquals(a, b);
  }

  @Test
  void deriveChangesWithThePasswordTheSaltAndEachParameter() {
    byte[] password = "CANARY_PASSWORD_5e1d".getBytes(UTF_8);
    byte[] base = PasswordKey.derive(password, counting16(), CHEAP);

    byte[] otherSalt = counting16();
    otherSalt[15] ^= 1;
    assertFalse(Arrays.equals(base, PasswordKey.derive(password, otherSalt, CHEAP)));
    assertFalse(
        Arrays.equals(
            base, PasswordKey.derive("CANARY_PASSWORD_5e1e".getBytes(UTF_8), counting16(), CHEAP)));
    assertFalse(
        Arrays.equals(
            base, PasswordKey.derive(password, counting16(), new PasswordKey.Params(128, 1, 1))));
    assertFalse(
        Arrays.equals(
            base, PasswordKey.derive(password, counting16(), new PasswordKey.Params(64, 2, 1))));
    assertFalse(
        Arrays.equals(
            base, PasswordKey.derive(password, counting16(), new PasswordKey.Params(64, 1, 2))));
  }

  @Test
  void deriveDoesNotChangeThePasswordOrTheSalt() {
    byte[] password = "CANARY_PASSWORD_5e1d".getBytes(UTF_8);
    byte[] salt = counting16();
    PasswordKey.derive(password, salt, CHEAP);
    assertArrayEquals("CANARY_PASSWORD_5e1d".getBytes(UTF_8), password);
    assertArrayEquals(counting16(), salt);
  }

  @Test
  void oneKeyIsMadeAtATimeWhoeverAsks() throws Exception {
    byte[] password = "CANARY_PASSWORD_5e1d".getBytes(UTF_8);
    byte[] alone = PasswordKey.derive(password, counting16(), CHEAP);
    CompletableFuture<byte[]> waiting;
    PasswordKey.MEMORY.lock();
    try {
      waiting =
          CompletableFuture.supplyAsync(() -> PasswordKey.derive(password, counting16(), CHEAP));
      assertThrows(TimeoutException.class, () -> waiting.get(300, TimeUnit.MILLISECONDS));
    } finally {
      PasswordKey.MEMORY.unlock();
    }
    assertArrayEquals(alone, waiting.get(30, TimeUnit.SECONDS));
  }
}

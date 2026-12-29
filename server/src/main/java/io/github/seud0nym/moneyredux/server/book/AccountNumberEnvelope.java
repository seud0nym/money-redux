package io.github.seud0nym.moneyredux.server.book;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * What {@code account.account_number_secret} holds (docs/schema-design.md, D11): a version byte, a
 * 16-byte key id, and the payload. Version 0, the only one so far, is not encrypted: its key id is
 * zero, it has no nonce, and its payload is the number in UTF-8. The number is never logged, nor
 * put in an exception.
 */
public final class AccountNumberEnvelope {

  private static final byte NOT_ENCRYPTED = 0;
  private static final int HEADER = 1 + 16;

  private AccountNumberEnvelope() {}

  public static byte[] seal(String number) {
    byte[] payload = number.getBytes(StandardCharsets.UTF_8);
    byte[] out = new byte[HEADER + payload.length];
    out[0] = NOT_ENCRYPTED;
    System.arraycopy(payload, 0, out, HEADER, payload.length);
    return out;
  }

  /**
   * @throws IllegalStateException for an envelope this build cannot read
   */
  public static String open(byte[] envelope) {
    if (envelope.length <= HEADER || envelope[0] != NOT_ENCRYPTED) {
      throw new IllegalStateException();
    }
    return new String(
        Arrays.copyOfRange(envelope, HEADER, envelope.length), StandardCharsets.UTF_8);
  }
}

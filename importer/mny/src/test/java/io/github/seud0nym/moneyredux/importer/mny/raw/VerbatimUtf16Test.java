package io.github.seud0nym.moneyredux.importer.mny.raw;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class VerbatimUtf16Test {

  private static String decode(byte[] b) {
    return VerbatimUtf16.CHARSET.decode(ByteBuffer.wrap(b)).toString();
  }

  @Test
  void validTextDecodesAsUtf16() {
    String s = "CANARY \u00e9 \u4e2d \ud83d\ude00 \ufeff";
    byte[] b = s.getBytes(StandardCharsets.UTF_16LE);
    assertEquals(s, decode(b));
    assertArrayEquals(b, VerbatimUtf16.bytes(s));
    assertSame(s, VerbatimUtf16.storable(s));
  }

  @Test
  void everyUnitIsKept() {
    StringBuilder all = new StringBuilder();
    for (int c = 0xFFFF; c >= 0; c--) {
      all.append((char) c);
    }
    assertEquals(all.toString(), decode(VerbatimUtf16.bytes(all.toString())));
  }

  @Test
  void whatSqliteCannotHoldIsReplacedUnitByUnit() {
    assertEquals("a\ufffdb\ufffd\ufffdc\ufffd", VerbatimUtf16.storable("a\ud835b\udc12\0c\ud800"));
  }

  @Test
  void anOddLastByteIsReplacedAsJavaDoes() {
    assertEquals("a\ufffd", decode(new byte[] {'a', 0, 'b'}));
  }
}

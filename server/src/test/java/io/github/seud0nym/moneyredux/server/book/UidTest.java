package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class UidTest {

  @Test
  void aUidMadeHereIsValid() {
    for (int i = 0; i < 100; i++) {
      assertTrue(Uid.isValid(Uid.next()));
    }
  }

  @Test
  void onlyALowercaseUuidV7IsValid() {
    assertTrue(Uid.isValid("01890000-0000-7000-8000-0000000000a1"));
    assertTrue(Uid.isValid("01890000-0000-7fff-bfff-ffffffffffff"));
    // Uppercase, another version, another variant, no dashes, too short or long, a stray character.
    assertFalse(Uid.isValid("01890000-0000-7000-8000-0000000000A1"));
    assertFalse(Uid.isValid("01890000-0000-4000-8000-0000000000a1"));
    assertFalse(Uid.isValid("01890000-0000-7000-c000-0000000000a1"));
    assertFalse(Uid.isValid("0189000000007000800000000000000a1"));
    assertFalse(Uid.isValid("01890000-0000-7000-8000-0000000000a"));
    assertFalse(Uid.isValid("01890000-0000-7000-8000-0000000000a12"));
    assertFalse(Uid.isValid("01890000-0000-7000-8000-0000000000g1"));
    assertFalse(Uid.isValid(""));
  }
}

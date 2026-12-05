package io.github.seud0nym.moneyredux.common.log;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class IdentTest {

  @Test
  void identsArePlainQuotedOrPositional() {
    assertEquals("TRN_SPLIT", Ident.of("TRN_SPLIT", 1).toString());
    assertEquals("\"Advisor Custom Pool\"", Ident.of("Advisor Custom Pool", 2).toString());
    assertEquals("X-1.2", Ident.of("X-1.2", 3).toString());
    assertEquals("#4", Ident.of("Odd$Name", 4).toString());
    assertEquals("#5", Ident.of(" leading", 5).toString());
    assertEquals("#6", Ident.of("trailing ", 6).toString());
    assertEquals("#7", Ident.of("A".repeat(65), 7).toString());
    assertEquals("A".repeat(64), Ident.of("A".repeat(64), 8).toString());
    assertEquals("#9", Ident.of("quote\"d", 9).toString());
    assertEquals("#10", Ident.of("", 10).toString());
    assertEquals("#11", Ident.of(null, 11).toString());
    assertEquals("#12", Ident.of("new\nline", 12).toString());
  }
}

package io.github.seud0nym.moneyredux.common.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LogTest {

  enum Colour {
    RED
  }

  enum F implements LogField {
    COUNT(FieldKind.NUM, null),
    OK(FieldKind.BOOL, null),
    COLOUR(FieldKind.ENUM, Colour.class),
    NAME(FieldKind.IDENT, null),
    EXC(FieldKind.EXCEPTION, null);

    private final FieldKind kind;
    private final Class<? extends Enum<?>> enumType;

    F(FieldKind kind, Class<? extends Enum<?>> enumType) {
      this.kind = kind;
      this.enumType = enumType;
    }

    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }

    public FieldKind kind() {
      return kind;
    }

    public Class<? extends Enum<?>> enumType() {
      return enumType;
    }

    public int order() {
      return ordinal();
    }
  }

  enum C implements LogCode {
    ALL(Set.of(F.COUNT), EnumSet.allOf(F.class)),
    ONLY_COUNT(Set.of(F.COUNT), Set.of(F.COUNT));

    private final Set<F> required;
    private final Set<F> allowed;

    C(Set<F> required, Set<F> allowed) {
      this.required = required;
      this.allowed = allowed;
    }

    public String id() {
      return "test." + name().toLowerCase(Locale.ROOT);
    }

    public Level level() {
      return Level.WARN;
    }

    public Set<F> required() {
      return required;
    }

    public Set<F> allowed() {
      return allowed;
    }
  }

  final ByteArrayOutputStream buf = new ByteArrayOutputStream();
  final Log log = Log.consoleOnly(new PrintStream(buf, true, StandardCharsets.UTF_8));

  String out() {
    return buf.toString(StandardCharsets.UTF_8);
  }

  @Test
  void writesFieldsInDeclaredOrderWhateverTheCallOrder() {
    log.event(C.ALL)
        .with(F.EXC, new RuntimeException("CANARY_x", new java.io.IOException("CANARY_y")))
        .with(F.NAME, Ident.of("A b", 1))
        .with(F.COLOUR, Colour.RED)
        .with(F.OK, true)
        .with(F.COUNT, 3)
        .emit();
    assertTrue(
        out()
            .strip()
            .matches(
                "ts=\\S+Z level=WARN event=test\\.all count=3 ok=true colour=RED name=\"A b\""
                    + " exc=java\\.lang\\.RuntimeException>java\\.io\\.IOException"),
        out());
    assertFalse(out().contains("CANARY"));
  }

  @Test
  void rejectsUndeclaredWrongKindMissingAndDuplicate() {
    assertThrows(IllegalArgumentException.class, () -> log.event(C.ONLY_COUNT).with(F.OK, true));
    assertThrows(IllegalArgumentException.class, () -> log.event(C.ALL).with(F.COUNT, true));
    assertThrows(
        IllegalArgumentException.class, () -> log.event(C.ALL).with(F.COLOUR, Thread.State.NEW));
    assertThrows(
        IllegalArgumentException.class, () -> log.event(C.ALL).with(F.COUNT, 1).with(F.COUNT, 2));
    assertThrows(IllegalStateException.class, () -> log.event(C.ALL).with(F.OK, true).emit());
    assertEquals("", out());
  }

  @Test
  void exceptionChainFollowsFailureWrapperOriginal() {
    class Wrapper extends RuntimeException implements FailureWrapper {
      public Throwable original() {
        return new java.io.IOException("CANARY_z");
      }
    }
    assertEquals("java.io.IOException", Exceptions.classChain(new Wrapper()));
    assertEquals("none", Exceptions.classChain(null));
  }
}

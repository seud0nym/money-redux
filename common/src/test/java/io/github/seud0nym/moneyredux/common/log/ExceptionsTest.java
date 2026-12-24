package io.github.seud0nym.moneyredux.common.log;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;

class ExceptionsTest {

  private static final int NOMEM = 7;
  private static final int CONSTRAINT = 19;

  /** As the modules' own failures: the original is not the cause. */
  private static final class Wrapped extends RuntimeException implements FailureWrapper {
    private static final long serialVersionUID = 1L;
    private final transient Throwable original;

    Wrapped(Throwable original) {
      this.original = original;
    }

    @Override
    public Throwable original() {
      return original;
    }
  }

  private static SQLException sql(int code) {
    return new SQLException("x", null, code);
  }

  @Test
  void runningOutOfMemoryIsFoundThroughCausesAndWrappers() {
    assertTrue(Exceptions.outOfMemory(new OutOfMemoryError()));
    assertTrue(Exceptions.outOfMemory(sql(NOMEM)));
    assertTrue(Exceptions.outOfMemory(new IllegalStateException(new OutOfMemoryError())));
    assertTrue(
        Exceptions.outOfMemory(new Wrapped(new Wrapped(new IllegalStateException(sql(NOMEM))))));
  }

  @Test
  void anyOtherFailureIsNotOutOfMemory() {
    assertFalse(Exceptions.outOfMemory(null));
    assertFalse(Exceptions.outOfMemory(new Wrapped(null)));
    assertFalse(Exceptions.outOfMemory(new StackOverflowError()));
    assertFalse(Exceptions.outOfMemory(new IllegalStateException(sql(CONSTRAINT))));
  }
}

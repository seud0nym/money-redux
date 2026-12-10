package io.github.seud0nym.moneyredux.server;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

/**
 * Takes SIGINT and SIGTERM from the JVM, so they wake the main thread instead of starting the JVM's
 * shutdown (issue #166, see {@link ServerShutdown}). Uses {@code sun.misc.Signal} from the {@code
 * jdk.unsupported} module, the only way the JDK offers to handle a signal. It is called through
 * reflection because javac's warning for that API cannot be suppressed and the build fails on
 * warnings.
 */
final class StopSignals {

  /** The signals a service manager, a container runtime or Ctrl+C sends to stop the server. */
  static final List<String> NAMES = List.of("INT", "TERM");

  private StopSignals() {}

  /**
   * Makes each of {@link #NAMES} call {@code onStop} on the JVM's signal thread instead of shutting
   * the JVM down. {@code onStop} must return quickly; it may be called more than once. If this
   * throws, the signals already taken stay taken and the others still shut the JVM down, so the
   * caller must handle both.
   *
   * @throws ReflectiveOperationException if the JVM has no {@code sun.misc.Signal}, or will not hand
   *     a signal over (as with {@code -Xrs}: an {@code InvocationTargetException})
   */
  static void install(Runnable onStop) throws ReflectiveOperationException {
    Class<?> signalType = Class.forName("sun.misc.Signal");
    Class<?> handlerType = Class.forName("sun.misc.SignalHandler");
    Constructor<?> signal = signalType.getConstructor(String.class);
    Method handle = signalType.getMethod("handle", signalType, handlerType);
    InvocationHandler calls =
        (proxy, method, args) ->
            switch (method.getName()) {
              case "handle" -> {
                onStop.run();
                yield null;
              }
              case "equals" -> proxy == args[0];
              case "hashCode" -> System.identityHashCode(proxy);
              case "toString" -> "StopSignals";
              default -> throw new UnsupportedOperationException();
            };
    Object handler =
        Proxy.newProxyInstance(handlerType.getClassLoader(), new Class<?>[] {handlerType}, calls);
    for (String name : NAMES) {
      handle.invoke(null, signal.newInstance(name), handler);
    }
  }
}

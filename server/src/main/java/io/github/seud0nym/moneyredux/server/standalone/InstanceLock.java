package io.github.seud0nym.moneyredux.server.standalone;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The lock file {@value #FILE_NAME} in the data folder. The running instance holds an OS lock on it
 * for its whole life and writes its port, pid and token into it (owner-only permissions where the
 * file system has them). A second launch that cannot take the lock reads the file to find the
 * running instance. A lock file left by a process that died holds no OS lock, so it is simply taken
 * over.
 */
public final class InstanceLock implements AutoCloseable {

  public static final String FILE_NAME = "money-redux.lock";

  /** What a running instance publishes. */
  public record Instance(int port, long pid, String token) {}

  /**
   * Takes the lock, or returns empty when another live instance (in this process or another) holds
   * it. Creates the data folder if needed. STUB.
   */
  public static Optional<InstanceLock> tryAcquire(Path dataDir) throws IOException {
    throw new UnsupportedOperationException("stub");
  }

  /**
   * Reads what the running instance published; empty if the file is missing or incomplete. STUB.
   */
  public static Optional<Instance> read(Path dataDir) {
    throw new UnsupportedOperationException("stub");
  }

  /** Writes this instance's details into the lock file. STUB. */
  public void publish(Instance instance) throws IOException {
    throw new UnsupportedOperationException("stub");
  }

  /** Releases the lock and deletes the file. STUB. */
  @Override
  public void close() {
    throw new UnsupportedOperationException("stub");
  }
}

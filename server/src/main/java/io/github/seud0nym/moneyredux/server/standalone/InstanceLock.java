package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

/**
 * The lock file {@value #FILE_NAME} in the data folder. The running instance holds an OS lock on it
 * for its whole life and writes its port, pid and token into it (owner-only permissions where the
 * file system has them, else an owner-only ACL), and empties it on a clean shutdown. A second
 * launch that cannot take the lock reads the file to find the running instance. A lock file left by
 * a process that died holds no OS lock, so it is simply taken over.
 */
public final class InstanceLock implements AutoCloseable {

  public static final String FILE_NAME = "money-redux.lock";

  /**
   * The locked byte range lies far past the content: on Windows a lock is mandatory, and a lock
   * over the content would stop a second launch from reading it.
   */
  private static final long LOCK_POSITION = Long.MAX_VALUE - 1;

  private static final String PORT = "port";
  private static final String PID = "pid";
  private static final String TOKEN = "token";

  /** Last line: a reader that sees it knows the content is complete. */
  private static final String END = "end";

  /** What a running instance publishes. */
  public record Instance(int port, long pid, String token) {}

  private final FileChannel channel;
  private final FileLock lock;
  private boolean closed;

  private InstanceLock(FileChannel channel, FileLock lock) {
    this.channel = channel;
    this.lock = lock;
  }

  /**
   * Takes the lock, or returns empty when another live instance (in this process or another) holds
   * it. Creates the data folder if needed.
   */
  public static Optional<InstanceLock> tryAcquire(Path dataDir) throws IOException {
    Files.createDirectories(dataDir);
    Path file = dataDir.resolve(FILE_NAME);
    FileChannel channel = open(file);
    FileLock lock;
    try {
      lock = channel.tryLock(LOCK_POSITION, 1, false);
    } catch (OverlappingFileLockException e) {
      // Held by this process: another launch in the same JVM (tests).
      lock = null;
    } catch (IOException | RuntimeException e) {
      channel.close();
      throw e;
    }
    if (lock == null) {
      channel.close();
      return Optional.empty();
    }
    // Ours now: whatever is there was left by a process that died.
    try {
      channel.truncate(0);
    } catch (IOException | RuntimeException e) {
      channel.close();
      throw e;
    }
    return Optional.of(new InstanceLock(channel, lock));
  }

  /**
   * Never through a link: in a folder that others may write to ({@code allow-shared-data-dir}) one
   * could lead to any file of the app's user, which taking the lock would empty. Nothing but a
   * regular file is accepted.
   */
  private static FileChannel open(Path file) throws IOException {
    requireRegularFileOrNothing(file);
    FileChannel channel = openWithoutWaiting(file);
    try {
      // Again: someone else could have put something there between the check and the open.
      requireRegularFileOrNothing(file);
      // A file left by an older run keeps its permissions: set them again. On Windows this is the
      // owner-only ACL, set before anything secret is written.
      OwnerOnly.restrictFileNoFollow(file);
    } catch (IOException | RuntimeException e) {
      channel.close();
      throw e;
    }
    return channel;
  }

  /**
   * Opens for reading as well as writing, though the channel only writes: a pipe opened for writing
   * alone waits for a reader for ever.
   */
  static FileChannel openWithoutWaiting(Path file) throws IOException {
    Set<OpenOption> options =
        Set.of(
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      FileAttribute<?> ownerOnly =
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
      return FileChannel.open(file, options, ownerOnly);
    }
    return FileChannel.open(file, options);
  }

  private static void requireRegularFileOrNothing(Path file) throws IOException {
    try {
      if (!Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
          .isRegularFile()) {
        throw new IOException();
      }
    } catch (NoSuchFileException _) {
      // Opening it creates it.
    }
  }

  /** Reads what the running instance published; empty if the file is missing or incomplete. */
  public static Optional<Instance> read(Path dataDir) {
    try {
      byte[] bytes = Files.readAllBytes(dataDir.resolve(FILE_NAME));
      String text = new String(bytes, StandardCharsets.UTF_8);
      if (!text.endsWith(END + "\n")) {
        return Optional.empty();
      }
      Properties p = new Properties();
      p.load(new StringReader(text));
      String token = p.getProperty(TOKEN);
      int port = Integer.parseInt(p.getProperty(PORT, ""));
      long pid = Long.parseLong(p.getProperty(PID, ""));
      if (token == null || token.isEmpty() || port < 1 || port > 65535) {
        return Optional.empty();
      }
      return Optional.of(new Instance(port, pid, token));
    } catch (IOException | RuntimeException e) {
      // Missing, being written, or not ours: the caller waits or takes over.
      return Optional.empty();
    }
  }

  /** Writes this instance's details into the lock file. */
  public synchronized void publish(Instance instance) throws IOException {
    String text =
        PORT
            + "="
            + instance.port()
            + "\n"
            + PID
            + "="
            + instance.pid()
            + "\n"
            + TOKEN
            + "="
            + instance.token()
            + "\n"
            + END
            + "\n";
    ByteBuffer buffer = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
    channel.truncate(0);
    long position = 0;
    while (buffer.hasRemaining()) {
      position += channel.write(buffer, position);
    }
    channel.force(true);
  }

  /**
   * Empties the file and releases the lock. The file itself stays: deleting it while another launch
   * has it open could leave two launches each locking a different file of the same name.
   */
  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      channel.truncate(0);
    } catch (IOException e) {
      // The next launch takes the lock and empties the file itself.
    }
    try {
      lock.release();
    } catch (IOException | RuntimeException e) {
      // Closing the channel below releases it too.
    }
    try {
      channel.close();
    } catch (IOException e) {
      // Nothing more to release.
    }
  }
}

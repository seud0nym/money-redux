package io.github.seud0nym.moneyredux.server;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Typed server configuration. Precedence, highest first: command-line flags ({@code --key=value}),
 * {@code MONEYREDUX_*} environment variables, {@code money-redux.properties}, defaults.
 *
 * @param port 0 means a random free port (the standalone default)
 * @param dataDirConfigured whether {@code dataDir} was given as a setting rather than the per-user
 *     default
 * @param bookFile the book's SQLite file: {@code book.sqlite} in the data folder unless set; a
 *     relative setting is taken from the data folder
 * @param bookFileConfigured whether {@code bookFile} was given as a setting, even one that names
 *     the default place
 * @param shutdownGrace standalone: how long the server waits after the last window closes before it
 *     shuts down, {@value #MIN_GRACE_SECONDS} to {@value #MAX_GRACE_SECONDS} seconds
 * @param access server mode: the networks, proxies and host names served
 * @param openWindow standalone: whether a launch that starts the server also opens a window (for
 *     the web dev server and tests); a launch that finds a server running always opens one
 * @param allowSharedDataDir server mode: accept a configured data folder that group or others can
 *     write to (docs/architecture.md, Data folder); only from a flag or the environment, never the
 *     properties file; always false in standalone
 * @param allowPlainSecrets server mode: let a client that is neither loopback nor behind a trusted
 *     proxy reporting HTTPS send and receive passwords and keys (docs/schema-design.md D18.5); only
 *     from a flag or the environment, never the properties file; always false in standalone
 * @param bookKeyFile server mode: the file with the machine keys that unlock encrypted books at
 *     start (D18.5), or null; a relative setting is taken from the working folder; always null in
 *     standalone
 * @param newWindow standalone: whether a launch that finds a window open opens another one instead
 *     of bringing the open one forward; always false in server mode
 * @param oidc server mode: the provider people may sign in through beside local accounts, or null;
 *     always null in standalone
 */
public record Config(
    Mode mode,
    String host,
    int port,
    Path dataDir,
    boolean dataDirConfigured,
    Path logDir,
    Path bookFile,
    boolean bookFileConfigured,
    Duration shutdownGrace,
    NetworkAccess access,
    boolean openWindow,
    boolean allowSharedDataDir,
    boolean allowPlainSecrets,
    Path bookKeyFile,
    boolean newWindow,
    OidcSettings oidc) {

  static final String DEFAULT_BOOK_FILE = "book.sqlite";
  private static final String DEFAULT_LOG_DIR = "logs";

  /**
   * With a book file that counts as a setting only if it is not at the default place, bringing an
   * open window forward rather than opening another, and without OIDC.
   */
  public Config(
      Mode mode,
      String host,
      int port,
      Path dataDir,
      boolean dataDirConfigured,
      Path logDir,
      Path bookFile,
      Duration shutdownGrace,
      NetworkAccess access,
      boolean openWindow,
      boolean allowSharedDataDir,
      boolean allowPlainSecrets,
      Path bookKeyFile) {
    this(
        mode,
        host,
        port,
        dataDir,
        dataDirConfigured,
        logDir,
        bookFile,
        !bookFile.equals(dataDir.resolve(DEFAULT_BOOK_FILE)),
        shutdownGrace,
        access,
        openWindow,
        allowSharedDataDir,
        allowPlainSecrets,
        bookKeyFile,
        false,
        null);
  }

  /** Without plain secrets or a machine key file. */
  public Config(
      Mode mode,
      String host,
      int port,
      Path dataDir,
      boolean dataDirConfigured,
      Path logDir,
      Path bookFile,
      Duration shutdownGrace,
      NetworkAccess access,
      boolean openWindow,
      boolean allowSharedDataDir) {
    this(
        mode,
        host,
        port,
        dataDir,
        dataDirConfigured,
        logDir,
        bookFile,
        shutdownGrace,
        access,
        openWindow,
        allowSharedDataDir,
        false,
        null);
  }

  /** Without the shared data folder opt-out. */
  public Config(
      Mode mode,
      String host,
      int port,
      Path dataDir,
      boolean dataDirConfigured,
      Path logDir,
      Path bookFile,
      Duration shutdownGrace,
      NetworkAccess access,
      boolean openWindow) {
    this(
        mode,
        host,
        port,
        dataDir,
        dataDirConfigured,
        logDir,
        bookFile,
        shutdownGrace,
        access,
        openWindow,
        false);
  }

  /** With a window opened. */
  public Config(
      Mode mode,
      String host,
      int port,
      Path dataDir,
      boolean dataDirConfigured,
      Path logDir,
      Path bookFile,
      Duration shutdownGrace,
      NetworkAccess access) {
    this(
        mode,
        host,
        port,
        dataDir,
        dataDirConfigured,
        logDir,
        bookFile,
        shutdownGrace,
        access,
        true);
  }

  /** With the default network access. */
  public Config(
      Mode mode,
      String host,
      int port,
      Path dataDir,
      boolean dataDirConfigured,
      Path logDir,
      Path bookFile,
      Duration shutdownGrace) {
    this(
        mode,
        host,
        port,
        dataDir,
        dataDirConfigured,
        logDir,
        bookFile,
        shutdownGrace,
        NetworkAccess.DEFAULT);
  }

  /** With the default book file in the data folder and the default network access. */
  public Config(
      Mode mode,
      String host,
      int port,
      Path dataDir,
      boolean dataDirConfigured,
      Path logDir,
      Duration shutdownGrace) {
    this(
        mode,
        host,
        port,
        dataDir,
        dataDirConfigured,
        logDir,
        dataDir.resolve(DEFAULT_BOOK_FILE),
        shutdownGrace);
  }

  static final int MIN_GRACE_SECONDS = 10;
  static final int MAX_GRACE_SECONDS = 30;
  static final int DEFAULT_GRACE_SECONDS = 15;

  static final String PROPERTIES_FILE = "money-redux.properties";
  private static final Set<String> LOOPBACK_HOSTS =
      Set.of("127.0.0.1", "localhost", "::1", "[::1]");

  /** The app's folder on Windows and macOS, where the convention is the app's name, capitalised. */
  private static final String APP_DIR = "MoneyRedux";

  /** The app's folder on Linux, where the XDG convention is lowercase. */
  private static final String XDG_APP_DIR = "money-redux";

  /**
   * @param osName {@code os.name}, to pick the per-user app-data folder
   * @param home the user's home folder
   * @throws ConfigException with a reason and the setting involved, never a value
   */
  public static Config load(
      String[] args, Map<String, String> env, Path workDir, String osName, Path home)
      throws ConfigException {
    Map<ConfigKey, String> flags = parseFlags(args);

    Map<ConfigKey, String> fromEnv = new EnumMap<>(ConfigKey.class);
    for (ConfigKey k : ConfigKey.values()) {
      String v = env.get(k.env());
      if (v != null) {
        fromEnv.put(k, v);
      }
    }

    Properties props = readProperties(flags, fromEnv, workDir);

    Mode mode = parseMode(pick(ConfigKey.MODE, flags, fromEnv, props));
    String host = pick(ConfigKey.HOST, flags, fromEnv, props);
    if (host == null) {
      host = mode == Mode.STANDALONE ? "127.0.0.1" : "0.0.0.0";
    } else if (host.isBlank()) {
      throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.HOST);
    }
    if (mode == Mode.STANDALONE
        && !LOOPBACK_HOSTS.contains(host.strip().toLowerCase(Locale.ROOT))) {
      // Standalone is loopback only (docs/architecture.md); a network bind needs server mode.
      throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.HOST);
    }
    String portText = pick(ConfigKey.PORT, flags, fromEnv, props);
    int port = portText == null ? (mode == Mode.STANDALONE ? 0 : 8080) : parsePort(portText);

    String data = pick(ConfigKey.DATA_DIR, flags, fromEnv, props);
    Path dataDir;
    try {
      dataDir = data == null ? defaultDataDir(osName, env, home) : path(data, ConfigKey.DATA_DIR);
    } catch (InvalidPathException e) {
      // An invalid LOCALAPPDATA or XDG_DATA_HOME: report the setting, never the value.
      throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.DATA_DIR);
    }
    String logs = pick(ConfigKey.LOG_DIR, flags, fromEnv, props);
    Path logDir = logs == null ? dataDir.resolve(DEFAULT_LOG_DIR) : path(logs, ConfigKey.LOG_DIR);
    String bookText = pick(ConfigKey.BOOK_FILE, flags, fromEnv, props);
    Path bookFile =
        bookText == null
            ? dataDir.resolve(DEFAULT_BOOK_FILE)
            : dataDir.resolve(path(bookText, ConfigKey.BOOK_FILE));
    String graceText = pick(ConfigKey.SHUTDOWN_GRACE, flags, fromEnv, props);
    int grace = graceText == null ? DEFAULT_GRACE_SECONDS : parseGrace(graceText);
    NetworkAccess access =
        NetworkAccess.parse(
            pick(ConfigKey.ALLOWED_NETWORKS, flags, fromEnv, props),
            pick(ConfigKey.TRUSTED_PROXIES, flags, fromEnv, props),
            pick(ConfigKey.ALLOWED_HOSTS, flags, fromEnv, props));
    String openText = pick(ConfigKey.OPEN_WINDOW, flags, fromEnv, props);
    String newText = pick(ConfigKey.NEW_WINDOW, flags, fromEnv, props);
    // Never from the properties file: it can sit in the folder this opens up (in the container the
    // working folder is the data folder), so whoever can write there could grant it.
    String sharedText = pick(ConfigKey.ALLOW_SHARED_DATA_DIR, flags, fromEnv, new Properties());
    // Never from the properties file either: whoever can write that file must not be able to let
    // passwords cross the network in clear.
    String plainText = pick(ConfigKey.ALLOW_PLAIN_SECRETS, flags, fromEnv, new Properties());
    String keyFileText = pick(ConfigKey.BOOK_KEY_FILE, flags, fromEnv, props);
    Path bookKeyFile =
        mode == Mode.SERVER && keyFileText != null
            ? workDir.resolve(path(keyFileText, ConfigKey.BOOK_KEY_FILE))
            : null;
    return new Config(
        mode,
        host.strip(),
        port,
        dataDir,
        data != null,
        logDir,
        bookFile,
        bookText != null,
        Duration.ofSeconds(grace),
        access,
        // Standalone only: a stray value must not stop a server-mode start.
        mode != Mode.STANDALONE
            || openText == null
            || parseBoolean(openText, ConfigKey.OPEN_WINDOW),
        // Server mode only: standalone has no opt-out, so a value there is ignored.
        mode == Mode.SERVER
            && sharedText != null
            && parseBoolean(sharedText, ConfigKey.ALLOW_SHARED_DATA_DIR),
        // Server mode only: standalone is loopback only, where secrets are always allowed.
        mode == Mode.SERVER
            && plainText != null
            && parseBoolean(plainText, ConfigKey.ALLOW_PLAIN_SECRETS),
        bookKeyFile,
        // Standalone only, as for open-window.
        mode == Mode.STANDALONE && newText != null && parseBoolean(newText, ConfigKey.NEW_WINDOW),
        // Server mode only: standalone has no sign-in, so values there are ignored.
        mode == Mode.SERVER ? oidc(flags, fromEnv, props, workDir) : null);
  }

  private static OidcSettings oidc(
      Map<ConfigKey, String> flags, Map<ConfigKey, String> env, Properties props, Path workDir)
      throws ConfigException {
    String secretFile = pick(ConfigKey.OIDC_CLIENT_SECRET_FILE, flags, env, props);
    return OidcSettings.parse(
        pick(ConfigKey.OIDC_ISSUER, flags, env, props),
        pick(ConfigKey.OIDC_CLIENT_ID, flags, env, props),
        secretFile == null
            ? null
            : workDir.resolve(path(secretFile, ConfigKey.OIDC_CLIENT_SECRET_FILE)),
        pick(ConfigKey.OIDC_ALLOWED_USERS, flags, env, props));
  }

  /**
   * The flags that open this book again whatever the environment, properties file and working
   * folder are then: the folders that are not the defaults and the book file if it was given, as
   * absolute paths. They are private data, never to be logged.
   */
  public List<String> bookFlags() {
    List<String> flags = new ArrayList<>();
    if (dataDirConfigured) {
      flags.add(ConfigKey.DATA_DIR.flag() + "=" + dataDir.toAbsolutePath().normalize());
    }
    if (bookFileConfigured) {
      flags.add(ConfigKey.BOOK_FILE.flag() + "=" + bookFile.toAbsolutePath().normalize());
    }
    if (!logDir.equals(dataDir.resolve(DEFAULT_LOG_DIR))) {
      flags.add(ConfigKey.LOG_DIR.flag() + "=" + logDir.toAbsolutePath().normalize());
    }
    return List.copyOf(flags);
  }

  private static Map<ConfigKey, String> parseFlags(String[] args) throws ConfigException {
    Map<ConfigKey, String> flags = new EnumMap<>(ConfigKey.class);
    for (String arg : args) {
      int eq = arg.indexOf('=');
      String name = eq < 0 ? arg : arg.substring(0, eq);
      ConfigKey key = null;
      for (ConfigKey k : ConfigKey.values()) {
        if (k.flag().equals(name)) {
          key = k;
        }
      }
      if (key == null) {
        throw new ConfigException(ConfigException.Reason.UNKNOWN_FLAG, null);
      }
      if (eq < 0) {
        throw new ConfigException(ConfigException.Reason.INVALID_VALUE, key);
      }
      flags.put(key, arg.substring(eq + 1));
    }
    return flags;
  }

  private static Properties readProperties(
      Map<ConfigKey, String> flags, Map<ConfigKey, String> fromEnv, Path workDir)
      throws ConfigException {
    String named =
        flags.containsKey(ConfigKey.CONFIG)
            ? flags.get(ConfigKey.CONFIG)
            : fromEnv.get(ConfigKey.CONFIG);
    Path file;
    if (named != null) {
      file = path(named, ConfigKey.CONFIG);
    } else {
      file = workDir.resolve(PROPERTIES_FILE);
      if (!Files.isRegularFile(file)) {
        return new Properties();
      }
    }
    Properties props = new Properties();
    try (InputStream in = Files.newInputStream(file)) {
      props.load(in);
    } catch (IOException | IllegalArgumentException e) {
      throw new ConfigException(ConfigException.Reason.CONFIG_FILE_UNREADABLE, ConfigKey.CONFIG);
    }
    return props;
  }

  private static String pick(
      ConfigKey key, Map<ConfigKey, String> flags, Map<ConfigKey, String> env, Properties props) {
    if (flags.containsKey(key)) {
      return flags.get(key);
    }
    if (env.containsKey(key)) {
      return env.get(key);
    }
    return props.getProperty(key.property());
  }

  private static Mode parseMode(String text) throws ConfigException {
    if (text == null) {
      return Mode.STANDALONE;
    }
    return switch (text.strip().toLowerCase(Locale.ROOT)) {
      case "standalone" -> Mode.STANDALONE;
      case "server" -> Mode.SERVER;
      default -> throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.MODE);
    };
  }

  private static int parsePort(String text) throws ConfigException {
    try {
      int port = Integer.parseInt(text.strip());
      if (port >= 0 && port <= 65535) {
        return port;
      }
    } catch (NumberFormatException e) {
      // Fall through: report the setting, never the value.
    }
    throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.PORT);
  }

  private static boolean parseBoolean(String text, ConfigKey key) throws ConfigException {
    return switch (text.strip().toLowerCase(Locale.ROOT)) {
      case "true" -> true;
      case "false" -> false;
      default -> throw new ConfigException(ConfigException.Reason.INVALID_VALUE, key);
    };
  }

  private static int parseGrace(String text) throws ConfigException {
    try {
      int seconds = Integer.parseInt(text.strip());
      if (seconds >= MIN_GRACE_SECONDS && seconds <= MAX_GRACE_SECONDS) {
        return seconds;
      }
    } catch (NumberFormatException e) {
      // Fall through: report the setting, never the value.
    }
    throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.SHUTDOWN_GRACE);
  }

  private static Path path(String text, ConfigKey key) throws ConfigException {
    if (text.isBlank()) {
      throw new ConfigException(ConfigException.Reason.INVALID_VALUE, key);
    }
    try {
      return Path.of(text);
    } catch (InvalidPathException e) {
      throw new ConfigException(ConfigException.Reason.INVALID_VALUE, key);
    }
  }

  /** The per-user app-data folder: see docs/architecture.md, Configuration. */
  static Path defaultDataDir(String osName, Map<String, String> env, Path home) {
    String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
    if (os.contains("win")) {
      String local = env.get("LOCALAPPDATA");
      Path base =
          local == null || local.isBlank()
              ? home.resolve("AppData").resolve("Local")
              : Path.of(local);
      return base.resolve(APP_DIR);
    }
    if (os.contains("mac")) {
      return home.resolve("Library").resolve("Application Support").resolve(APP_DIR);
    }
    String xdg = env.get("XDG_DATA_HOME");
    Path base =
        xdg == null || xdg.isBlank() ? home.resolve(".local").resolve("share") : Path.of(xdg);
    return base.resolve(XDG_APP_DIR);
  }
}

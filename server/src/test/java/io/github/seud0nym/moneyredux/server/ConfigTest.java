package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigTest {

  @TempDir Path work;

  private static final Path HOME = Path.of("/home/canary-user");
  private static final String[] NO_ARGS = {};

  private Config load(String[] args, Map<String, String> env) throws ConfigException {
    return Config.load(args, env, work, "Linux", HOME);
  }

  private ConfigException loadFails(String[] args, Map<String, String> env) {
    return assertThrows(ConfigException.class, () -> load(args, env));
  }

  private Path props(String name, String content) throws Exception {
    Path p = work.resolve(name);
    Files.writeString(p, content);
    return p;
  }

  // ---- defaults ----

  @Test
  void defaultsAreStandaloneLoopbackRandomPort() throws Exception {
    Config c = load(NO_ARGS, Map.of());
    assertEquals(Mode.STANDALONE, c.mode());
    assertEquals("127.0.0.1", c.host());
    assertEquals(0, c.port());
  }

  @Test
  void theBookFileDefaultsToTheDataFolder() throws Exception {
    Config c = load(new String[] {"--data-dir=/srv/canary-data"}, Map.of());
    assertEquals(Path.of("/srv/canary-data").resolve("book.sqlite"), c.bookFile());
  }

  @Test
  void aRelativeBookFileIsTakenFromTheDataFolderAndAnAbsoluteOneIsKept() throws Exception {
    Config rel =
        load(new String[] {"--data-dir=/srv/canary-data", "--book-file=a.sqlite"}, Map.of());
    assertEquals(Path.of("/srv/canary-data/a.sqlite"), rel.bookFile());
    Config abs =
        load(
            new String[] {"--data-dir=/srv/canary-data"},
            Map.of("MONEYREDUX_BOOK_FILE", "/elsewhere/b.sqlite"));
    assertEquals(Path.of("/elsewhere/b.sqlite"), abs.bookFile());
  }

  @Test
  void aBlankBookFileIsRejectedNamingTheSettingOnly() {
    ConfigException e = loadFails(new String[] {"--book-file= "}, Map.of());
    assertEquals(ConfigKey.BOOK_FILE, e.key());
  }

  @Test
  void serverModeDefaultsToAllInterfacesPort8080() throws Exception {
    Config c = load(new String[] {"--mode=server"}, Map.of());
    assertEquals(Mode.SERVER, c.mode());
    assertEquals("0.0.0.0", c.host());
    assertEquals(8080, c.port());
  }

  @Test
  void serverModeKeepsExplicitHostButDefaultsPort() throws Exception {
    Config c = load(new String[] {"--mode=server", "--host=10.9.9.9"}, Map.of());
    assertEquals("10.9.9.9", c.host());
    assertEquals(8080, c.port());
  }

  @Test
  void serverModeKeepsExplicitPortButDefaultsHost() throws Exception {
    Config c = load(new String[] {"--mode=server", "--port=9191"}, Map.of());
    assertEquals("0.0.0.0", c.host());
    assertEquals(9191, c.port());
  }

  @Test
  void standaloneKeepsExplicitPortAndDefaultsHost() throws Exception {
    Config c = load(new String[] {"--port=4321"}, Map.of());
    assertEquals("127.0.0.1", c.host());
    assertEquals(4321, c.port());
  }

  @Test
  void modeIsCaseInsensitive() throws Exception {
    assertEquals(Mode.SERVER, load(new String[] {"--mode=SeRvEr"}, Map.of()).mode());
    assertEquals(Mode.STANDALONE, load(new String[] {"--mode=STANDALONE"}, Map.of()).mode());
  }

  @Test
  void portBoundariesAreAccepted() throws Exception {
    assertEquals(0, load(new String[] {"--port=0"}, Map.of()).port());
    assertEquals(65535, load(new String[] {"--port=65535"}, Map.of()).port());
  }

  @Test
  void explicitPortZeroInServerModeIsKeptNotReplacedByDefault() throws Exception {
    Config c = load(new String[] {"--mode=server", "--port=0"}, Map.of());
    assertEquals(0, c.port());
  }

  // ---- precedence ----

  @Test
  void flagBeatsEnvBeatsPropertiesForEveryKey() throws Exception {
    Path file =
        props(
            "p.properties",
            "mode=server\nhost=props-host\nport=1111\ndata-dir=/props/data\nlog-dir=/props/logs\n");
    Map<String, String> env =
        Map.of(
            "MONEYREDUX_MODE", "standalone",
            "MONEYREDUX_HOST", "localhost",
            "MONEYREDUX_PORT", "2222",
            "MONEYREDUX_DATA_DIR", "/env/data",
            "MONEYREDUX_LOG_DIR", "/env/logs");

    // properties only (beats defaults)
    Config p = load(new String[] {"--config=" + file}, Map.of());
    assertEquals(Mode.SERVER, p.mode());
    assertEquals("props-host", p.host());
    assertEquals(1111, p.port());
    assertEquals(Path.of("/props/data"), p.dataDir());
    assertEquals(Path.of("/props/logs"), p.logDir());

    // env beats properties
    Config e = load(new String[] {"--config=" + file}, env);
    assertEquals(Mode.STANDALONE, e.mode());
    assertEquals("localhost", e.host());
    assertEquals(2222, e.port());
    assertEquals(Path.of("/env/data"), e.dataDir());
    assertEquals(Path.of("/env/logs"), e.logDir());

    // flags beat env
    Config f =
        load(
            new String[] {
              "--config=" + file,
              "--mode=server",
              "--host=flag-host",
              "--port=3333",
              "--data-dir=/flag/data",
              "--log-dir=/flag/logs"
            },
            env);
    assertEquals(Mode.SERVER, f.mode());
    assertEquals("flag-host", f.host());
    assertEquals(3333, f.port());
    assertEquals(Path.of("/flag/data"), f.dataDir());
    assertEquals(Path.of("/flag/logs"), f.logDir());
  }

  @Test
  void configFlagBeatsConfigEnv() throws Exception {
    Path a = props("a.properties", "port=1001\n");
    Path b = props("b.properties", "port=1002\n");
    Config c = load(new String[] {"--config=" + a}, Map.of("MONEYREDUX_CONFIG", b.toString()));
    assertEquals(1001, c.port());
  }

  @Test
  void configEnvIsUsedWhenNoConfigFlag() throws Exception {
    Path b = props("b.properties", "port=1002\n");
    assertEquals(1002, load(NO_ARGS, Map.of("MONEYREDUX_CONFIG", b.toString())).port());
  }

  @Test
  void unsetKeysFallThroughLevels() throws Exception {
    Path file = props("p.properties", "port=1111\nhost=props-host\n");
    Config c =
        load(
            new String[] {"--config=" + file, "--port=3333"},
            Map.of("MONEYREDUX_HOST", "localhost"));
    assertEquals(3333, c.port());
    assertEquals("localhost", c.host());
  }

  @Test
  void standaloneRefusesANonLoopbackHost() {
    ConfigException e = loadFails(new String[] {"--host=0.0.0.0"}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.HOST, e.key());
    assertEquals(
        ConfigException.Reason.INVALID_VALUE,
        loadFails(new String[] {"--host=192.168.1.5"}, Map.of()).reason());
  }

  @Test
  void standaloneAcceptsLoopbackHosts() throws Exception {
    for (String host : new String[] {"127.0.0.1", "localhost", "::1"}) {
      assertEquals(host, load(new String[] {"--host=" + host}, Map.of()).host());
    }
  }

  @Test
  void directoryNamesKeepTheirSpaces() throws Exception {
    // Windows rejects a name that ends in a space, so the path cannot be formed there.
    assumeFalse(
        System.getProperty("os.name").startsWith("Windows"),
        "a trailing space is illegal on Windows");
    Config c = load(new String[] {"--data-dir=/srv/canary ", "--log-dir= /srv/logs"}, Map.of());
    assertEquals(Path.of("/srv/canary "), c.dataDir());
    assertEquals(Path.of(" /srv/logs"), c.logDir());
  }

  @Test
  void invalidDefaultDirectoryFromEnvironmentIsAValueFreeError() {
    ConfigException e = loadFails(NO_ARGS, Map.of("XDG_DATA_HOME", "/canary\0path"));
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.DATA_DIR, e.key());
  }

  @Test
  void modeFromPropertiesDrivesDefaultsForUnsetValues() throws Exception {
    Path file = props("p.properties", "mode=server\n");
    Config c = load(new String[] {"--config=" + file}, Map.of());
    assertEquals("0.0.0.0", c.host());
    assertEquals(8080, c.port());
  }

  @Test
  void modeFromEnvDrivesDefaultsForUnsetValues() throws Exception {
    Config c = load(NO_ARGS, Map.of("MONEYREDUX_MODE", "server"));
    assertEquals("0.0.0.0", c.host());
    assertEquals(8080, c.port());
  }

  // ---- properties file ----

  @Test
  void workDirPropertiesFileIsPickedUpWhenPresent() throws Exception {
    props("money-redux.properties", "port=7777\n");
    assertEquals(7777, load(NO_ARGS, Map.of()).port());
  }

  @Test
  void workDirPropertiesFileIsOptional() throws Exception {
    assertEquals(0, load(NO_ARGS, Map.of()).port());
  }

  @Test
  void explicitConfigFlagWithMissingFileFails() {
    ConfigException e =
        loadFails(new String[] {"--config=" + work.resolve("nope.properties")}, Map.of());
    assertEquals(ConfigException.Reason.CONFIG_FILE_UNREADABLE, e.reason());
    assertEquals(ConfigKey.CONFIG, e.key());
  }

  @Test
  void explicitConfigEnvWithMissingFileFails() {
    ConfigException e =
        loadFails(NO_ARGS, Map.of("MONEYREDUX_CONFIG", work.resolve("nope.properties").toString()));
    assertEquals(ConfigException.Reason.CONFIG_FILE_UNREADABLE, e.reason());
    assertEquals(ConfigKey.CONFIG, e.key());
  }

  @Test
  void invalidValueInPropertiesFileIsReportedWithKey() throws Exception {
    Path file = props("p.properties", "port=not-a-number\n");
    ConfigException e = loadFails(new String[] {"--config=" + file}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.PORT, e.key());
  }

  // ---- open-window ----

  @Test
  void openWindowDefaultsToTrueAndTakesFlagVariableAndProperty() throws Exception {
    assertTrue(load(NO_ARGS, Map.of()).openWindow());
    assertFalse(load(new String[] {"--open-window=false"}, Map.of()).openWindow());
    assertFalse(load(NO_ARGS, Map.of("MONEYREDUX_OPEN_WINDOW", "false")).openWindow());
    Path file = props("w.properties", "open-window=false\n");
    assertFalse(load(new String[] {"--config=" + file}, Map.of()).openWindow());
    assertTrue(
        load(new String[] {"--config=" + file, "--open-window=true"}, Map.of()).openWindow());
  }

  @Test
  void anInvalidOpenWindowIsReportedWithItsKey() {
    ConfigException e = loadFails(new String[] {"--open-window=canary-maybe"}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.OPEN_WINDOW, e.key());
  }

  @Test
  void openWindowIsNotValidatedInServerMode() throws Exception {
    Config c = load(new String[] {"--mode=server", "--open-window=canary-maybe"}, Map.of());
    assertEquals(Mode.SERVER, c.mode());
  }

  // ---- new-window ----

  @Test
  void newWindowDefaultsToFalseAndTakesFlagVariableAndProperty() throws Exception {
    assertFalse(load(NO_ARGS, Map.of()).newWindow());
    assertTrue(load(new String[] {"--new-window=true"}, Map.of()).newWindow());
    assertTrue(load(NO_ARGS, Map.of("MONEYREDUX_NEW_WINDOW", "true")).newWindow());
    Path file = props("w.properties", "new-window=true\n");
    assertTrue(load(new String[] {"--config=" + file}, Map.of()).newWindow());
    assertFalse(
        load(new String[] {"--config=" + file, "--new-window=false"}, Map.of()).newWindow());
  }

  @Test
  void anInvalidNewWindowIsReportedWithItsKeyInStandaloneOnly() throws Exception {
    ConfigException e = loadFails(new String[] {"--new-window=canary-maybe"}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.NEW_WINDOW, e.key());
    String[] server = {"--mode=server", "--new-window=canary-maybe"};
    assertFalse(load(server, Map.of()).newWindow());
  }

  // ---- the flags that open the same book again ----

  @Test
  void theBookFlagsAreTheFoldersThatAreNotTheDefaultsAndTheFileIfItWasGiven() throws Exception {
    assertEquals(List.of(), load(NO_ARGS, Map.of()).bookFlags());
    assertEquals(List.of(), load(new String[] {"--new-window=true"}, Map.of()).bookFlags());
    String[] args = {"--data-dir=CANARY_BOOKS", "--book-file=other.sqlite"};
    Path dir = Path.of("CANARY_BOOKS").toAbsolutePath();
    assertEquals(
        List.of("--data-dir=" + dir, "--book-file=" + dir.resolve("other.sqlite")),
        load(args, Map.of()).bookFlags());
    // Given, so it comes before the book used last, wherever it is.
    assertEquals(
        List.of("--data-dir=" + dir, "--book-file=" + dir.resolve("book.sqlite")),
        load(new String[] {"--data-dir=CANARY_BOOKS", "--book-file=book.sqlite"}, Map.of())
            .bookFlags());
    Path logs = Path.of("CANARY_LOGS").toAbsolutePath();
    assertEquals(
        List.of("--data-dir=" + dir, "--log-dir=" + logs),
        load(
                new String[] {"--data-dir=CANARY_BOOKS"},
                Map.of("MONEYREDUX_LOG_DIR", logs.toString()))
            .bookFlags());
  }

  // ---- allow-shared-data-dir ----

  private static final String[] SERVER = {"--mode=server"};

  private static String[] serverWith(String... more) {
    String[] all = new String[SERVER.length + more.length];
    System.arraycopy(SERVER, 0, all, 0, SERVER.length);
    System.arraycopy(more, 0, all, SERVER.length, more.length);
    return all;
  }

  @Test
  void allowSharedDataDirDefaultsToFalse() throws Exception {
    assertFalse(load(SERVER, Map.of()).allowSharedDataDir());
    assertFalse(load(NO_ARGS, Map.of()).allowSharedDataDir());
  }

  @Test
  void allowSharedDataDirTakesFlagAndVariable() throws Exception {
    assertTrue(load(serverWith("--allow-shared-data-dir=true"), Map.of()).allowSharedDataDir());
    assertTrue(
        load(SERVER, Map.of("MONEYREDUX_ALLOW_SHARED_DATA_DIR", "true")).allowSharedDataDir());
    assertFalse(
        load(
                serverWith("--allow-shared-data-dir=false"),
                Map.of("MONEYREDUX_ALLOW_SHARED_DATA_DIR", "true"))
            .allowSharedDataDir());
  }

  @Test
  void allowSharedDataDirIsNeverTakenFromThePropertiesFile() throws Exception {
    // The file can sit in the data folder it would open up (the container's working folder).
    Path file = props("s.properties", "allow-shared-data-dir=true\n");
    assertFalse(load(serverWith("--config=" + file), Map.of()).allowSharedDataDir());
    Path bad = props("b.properties", "allow-shared-data-dir=canary-maybe\n");
    assertFalse(load(serverWith("--config=" + bad), Map.of()).allowSharedDataDir());
  }

  @Test
  void allowSharedDataDirIsCaseInsensitiveAndStripped() throws Exception {
    assertTrue(load(serverWith("--allow-shared-data-dir= TRUE "), Map.of()).allowSharedDataDir());
    assertFalse(load(serverWith("--allow-shared-data-dir=False"), Map.of()).allowSharedDataDir());
  }

  @Test
  void anInvalidAllowSharedDataDirIsReportedWithItsKeyInServerMode() {
    ConfigException e = loadFails(serverWith("--allow-shared-data-dir=canary-maybe"), Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.ALLOW_SHARED_DATA_DIR, e.key());
  }

  @Test
  void allowSharedDataDirIsNotValidatedInStandaloneMode() throws Exception {
    Config c = load(new String[] {"--allow-shared-data-dir=canary-maybe"}, Map.of());
    assertEquals(Mode.STANDALONE, c.mode());
    assertFalse(c.allowSharedDataDir());
  }

  @Test
  void allowSharedDataDirIsAlwaysFalseInStandaloneModeEvenWhenTrue() throws Exception {
    assertFalse(load(new String[] {"--allow-shared-data-dir=true"}, Map.of()).allowSharedDataDir());
    assertFalse(
        load(NO_ARGS, Map.of("MONEYREDUX_ALLOW_SHARED_DATA_DIR", "true")).allowSharedDataDir());
  }

  @Test
  void theTenComponentConstructorDefaultsAllowSharedDataDirToFalse() {
    Config c =
        new Config(
            Mode.SERVER,
            "0.0.0.0",
            8080,
            HOME,
            false,
            HOME.resolve("logs"),
            HOME.resolve("book.sqlite"),
            java.time.Duration.ofSeconds(15),
            NetworkAccess.DEFAULT,
            true);
    assertFalse(c.allowSharedDataDir());
  }

  // ---- data and log dirs ----

  @Test
  void linuxDataDirUsesXdgDataHomeWhenSet() throws Exception {
    Config c = Config.load(NO_ARGS, Map.of("XDG_DATA_HOME", "/xdg/canary"), work, "Linux", HOME);
    assertEquals(Path.of("/xdg/canary").resolve("money-redux"), c.dataDir());
  }

  @Test
  void linuxDataDirFallsBackToHomeLocalShare() throws Exception {
    Config c = Config.load(NO_ARGS, Map.of(), work, "Linux", HOME);
    assertEquals(HOME.resolve(".local/share/money-redux"), c.dataDir());
  }

  @Test
  void macDataDirIsApplicationSupportIgnoringXdg() throws Exception {
    Config c = Config.load(NO_ARGS, Map.of("XDG_DATA_HOME", "/ignored"), work, "Mac OS X", HOME);
    assertEquals(HOME.resolve("Library/Application Support/MoneyRedux"), c.dataDir());
  }

  @Test
  void windowsDataDirUsesLocalAppDataWhenSet() throws Exception {
    Config c =
        Config.load(
            NO_ARGS, Map.of("LOCALAPPDATA", "/canary/localappdata"), work, "Windows 11", HOME);
    assertEquals(Path.of("/canary/localappdata").resolve("MoneyRedux"), c.dataDir());
  }

  @Test
  void windowsDataDirFallsBackToHomeAppDataLocal() throws Exception {
    Config c = Config.load(NO_ARGS, Map.of(), work, "Windows 10", HOME);
    assertEquals(HOME.resolve("AppData/Local/MoneyRedux"), c.dataDir());
  }

  @Test
  void logDirDefaultsToLogsUnderDataDir() throws Exception {
    Config c = load(new String[] {"--data-dir=/canary/data"}, Map.of());
    assertEquals(Path.of("/canary/data"), c.dataDir());
    assertEquals(Path.of("/canary/data").resolve("logs"), c.logDir());
  }

  @Test
  void defaultDataDirIsNotConfigured() throws Exception {
    assertFalse(load(NO_ARGS, Map.of()).dataDirConfigured());
  }

  @Test
  void dataDirFromAnySourceIsConfigured() throws Exception {
    assertTrue(load(new String[] {"--data-dir=/canary/data"}, Map.of()).dataDirConfigured());
    assertTrue(load(NO_ARGS, Map.of("MONEYREDUX_DATA_DIR", "/canary/data")).dataDirConfigured());
    Path file = props("d.properties", "data-dir=/canary/data\n");
    assertTrue(load(new String[] {"--config=" + file}, Map.of()).dataDirConfigured());
  }

  @Test
  void explicitLogDirOverridesDefault() throws Exception {
    Config c =
        load(new String[] {"--data-dir=/canary/data", "--log-dir=/canary/elsewhere"}, Map.of());
    assertEquals(Path.of("/canary/elsewhere"), c.logDir());
  }

  // ---- errors ----

  @Test
  void invalidModeFlagIsRejected() {
    ConfigException e = loadFails(new String[] {"--mode=CANARY_BAD"}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.MODE, e.key());
  }

  @Test
  void invalidModeEnvIsRejected() {
    ConfigException e = loadFails(NO_ARGS, Map.of("MONEYREDUX_MODE", "CANARY_BAD"));
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.MODE, e.key());
  }

  @Test
  void nonIntegerPortIsRejected() {
    ConfigException e = loadFails(new String[] {"--port=80x"}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.PORT, e.key());
  }

  @Test
  void emptyPortIsRejected() {
    ConfigException e = loadFails(new String[] {"--port="}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.PORT, e.key());
  }

  @Test
  void negativePortIsRejected() {
    ConfigException e = loadFails(new String[] {"--port=-1"}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.PORT, e.key());
  }

  @Test
  void portAbove65535IsRejected() {
    ConfigException e = loadFails(new String[] {"--port=65536"}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.PORT, e.key());
  }

  @Test
  void blankHostIsRejected() {
    ConfigException e = loadFails(new String[] {"--host=   "}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.HOST, e.key());
  }

  @Test
  void unknownFlagIsRejectedWithNullKey() {
    ConfigException e = loadFails(new String[] {"--canary-flag=1"}, Map.of());
    assertEquals(ConfigException.Reason.UNKNOWN_FLAG, e.reason());
    assertNull(e.key());
  }

  @Test
  void spaceSeparatedFlagFormIsNotAccepted() {
    ConfigException e = loadFails(new String[] {"--port", "80"}, Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.PORT, e.key());
  }

  @Test
  void exceptionNeverCarriesTheOffendingValue() {
    String canary = "CANARY_VALUE_c0de";

    ConfigException a = loadFails(new String[] {"--mode=" + canary}, Map.of());
    assertNull(a.getMessage());
    assertNull(a.getCause());
    assertFalse(a.toString().contains(canary));

    ConfigException b = loadFails(new String[] {"--" + canary + "=1"}, Map.of());
    assertNull(b.getMessage());
    assertFalse(b.toString().contains(canary));

    ConfigException c = loadFails(new String[] {"--port=" + canary}, Map.of());
    assertNull(c.getMessage());
    assertNull(c.getCause());
    assertFalse(c.toString().contains(canary));
  }

  // ---- shutdown grace ----

  private void assertGraceRejected(String[] args, Map<String, String> env) {
    ConfigException e = loadFails(args, env);
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.SHUTDOWN_GRACE, e.key());
  }

  @Test
  void shutdownGraceDefaultsToFifteenSeconds() throws Exception {
    assertEquals(java.time.Duration.ofSeconds(15), load(NO_ARGS, Map.of()).shutdownGrace());
  }

  @Test
  void shutdownGraceBoundariesTenAndThirtyAreAccepted() throws Exception {
    assertEquals(
        java.time.Duration.ofSeconds(10),
        load(new String[] {"--shutdown-grace=10"}, Map.of()).shutdownGrace());
    assertEquals(
        java.time.Duration.ofSeconds(30),
        load(new String[] {"--shutdown-grace=30"}, Map.of()).shutdownGrace());
  }

  @Test
  void shutdownGraceBelowTenIsRejectedWithItsKey() {
    assertGraceRejected(new String[] {"--shutdown-grace=9"}, Map.of());
  }

  @Test
  void shutdownGraceAboveThirtyIsRejectedWithItsKey() {
    assertGraceRejected(new String[] {"--shutdown-grace=31"}, Map.of());
  }

  @Test
  void shutdownGraceThatIsNotANumberIsRejectedWithItsKey() {
    assertGraceRejected(new String[] {"--shutdown-grace=abc"}, Map.of());
  }

  @Test
  void shutdownGraceWithFractionOrNegativeIsRejected() {
    assertGraceRejected(new String[] {"--shutdown-grace=15.5"}, Map.of());
    assertGraceRejected(new String[] {"--shutdown-grace=-15"}, Map.of());
  }

  @Test
  void shutdownGraceFromEnvIsUsedAndValidated() throws Exception {
    assertEquals(
        java.time.Duration.ofSeconds(20),
        load(NO_ARGS, Map.of("MONEYREDUX_SHUTDOWN_GRACE", "20")).shutdownGrace());
    assertGraceRejected(NO_ARGS, Map.of("MONEYREDUX_SHUTDOWN_GRACE", "5"));
  }

  @Test
  void shutdownGraceFromPropertiesFileIsUsed() throws Exception {
    Path file = props("g.properties", "shutdown-grace=25\n");
    assertEquals(
        java.time.Duration.ofSeconds(25),
        load(new String[] {"--config=" + file}, Map.of()).shutdownGrace());
  }

  @Test
  void shutdownGraceFlagBeatsEnvBeatsProperties() throws Exception {
    Path file = props("g2.properties", "shutdown-grace=12\n");
    Map<String, String> env = Map.of("MONEYREDUX_SHUTDOWN_GRACE", "18");
    assertEquals(
        java.time.Duration.ofSeconds(12),
        load(new String[] {"--config=" + file}, Map.of()).shutdownGrace());
    assertEquals(
        java.time.Duration.ofSeconds(18),
        load(new String[] {"--config=" + file}, env).shutdownGrace());
    assertEquals(
        java.time.Duration.ofSeconds(28),
        load(new String[] {"--config=" + file, "--shutdown-grace=28"}, env).shutdownGrace());
  }

  // ---- allow-plain-secrets ----

  @Test
  void allowPlainSecretsDefaultsToFalse() throws Exception {
    assertFalse(load(SERVER, Map.of()).allowPlainSecrets());
    assertFalse(load(NO_ARGS, Map.of()).allowPlainSecrets());
  }

  @Test
  void allowPlainSecretsTakesFlagAndVariableAndTheFlagWins() throws Exception {
    assertTrue(load(serverWith("--allow-plain-secrets=true"), Map.of()).allowPlainSecrets());
    assertTrue(load(SERVER, Map.of("MONEYREDUX_ALLOW_PLAIN_SECRETS", "true")).allowPlainSecrets());
    assertFalse(
        load(
                serverWith("--allow-plain-secrets=false"),
                Map.of("MONEYREDUX_ALLOW_PLAIN_SECRETS", "true"))
            .allowPlainSecrets());
  }

  @Test
  void allowPlainSecretsIsNeverTakenFromThePropertiesFile() throws Exception {
    Path file = props("plain.properties", "allow-plain-secrets=true\n");
    assertFalse(load(serverWith("--config=" + file), Map.of()).allowPlainSecrets());
    Path bad = props("plain-bad.properties", "allow-plain-secrets=canary-maybe\n");
    assertFalse(load(serverWith("--config=" + bad), Map.of()).allowPlainSecrets());
    // A flag still wins over what the file says, and the file's value is not even read.
    assertTrue(
        load(serverWith("--config=" + file, "--allow-plain-secrets=true"), Map.of())
            .allowPlainSecrets());
  }

  @Test
  void allowPlainSecretsIsAlwaysFalseInStandaloneMode() throws Exception {
    assertFalse(load(new String[] {"--allow-plain-secrets=true"}, Map.of()).allowPlainSecrets());
    assertFalse(
        load(NO_ARGS, Map.of("MONEYREDUX_ALLOW_PLAIN_SECRETS", "true")).allowPlainSecrets());
  }

  @Test
  void allowPlainSecretsRejectsAValueThatIsNotABooleanNamingTheSettingOnly() {
    ConfigException e = loadFails(serverWith("--allow-plain-secrets=canary-maybe"), Map.of());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.ALLOW_PLAIN_SECRETS, e.key());
  }

  // ---- book-key-file ----

  @Test
  void bookKeyFileDefaultsToNull() throws Exception {
    assertNull(load(SERVER, Map.of()).bookKeyFile());
  }

  /**
   * An absolute path on this platform ({@code C:\\...} on Windows), and its text with {@code /}.
   */
  private Path absolute(String relative) {
    return work.getRoot().resolve(relative);
  }

  private static String text(Path p) {
    // Forward slashes: a properties file reads a backslash as an escape, and Windows accepts both.
    return p.toString().replace('\\', '/');
  }

  @Test
  void bookKeyFileTakesFlagVariableAndPropertiesFileInThatOrder() throws Exception {
    Path fromFile = absolute("srv/canary-keys/from-file.key");
    Path fromEnv = absolute("srv/canary-keys/from-env.key");
    Path fromFlag = absolute("srv/canary-keys/from-flag.key");
    Path file = props("key.properties", "book-key-file=" + text(fromFile) + "\n");
    assertEquals(fromFile, load(serverWith("--config=" + file), Map.of()).bookKeyFile());
    assertEquals(
        fromEnv,
        load(serverWith("--config=" + file), Map.of("MONEYREDUX_BOOK_KEY_FILE", text(fromEnv)))
            .bookKeyFile());
    assertEquals(
        fromFlag,
        load(
                serverWith("--config=" + file, "--book-key-file=" + text(fromFlag)),
                Map.of("MONEYREDUX_BOOK_KEY_FILE", text(fromEnv)))
            .bookKeyFile());
  }

  @Test
  void aRelativeBookKeyFileIsTakenFromTheWorkingFolder() throws Exception {
    assertEquals(
        work.resolve("keys/book.key"),
        load(serverWith("--book-key-file=keys/book.key"), Map.of()).bookKeyFile());
  }

  @Test
  void aRelativeBookKeyFileIsNotTakenFromTheDataFolder() throws Exception {
    Config c =
        load(serverWith("--data-dir=/srv/canary-data", "--book-key-file=book.key"), Map.of());
    assertEquals(work.resolve("book.key"), c.bookKeyFile());
  }

  @Test
  void anAbsoluteBookKeyFileIsKept() throws Exception {
    Path secret = absolute("run/secrets/canary.key");
    assertEquals(
        secret, load(serverWith("--book-key-file=" + text(secret)), Map.of()).bookKeyFile());
  }

  @Test
  void bookKeyFileIsAlwaysNullInStandaloneMode() throws Exception {
    assertNull(load(new String[] {"--book-key-file=/srv/canary.key"}, Map.of()).bookKeyFile());
    assertNull(load(NO_ARGS, Map.of("MONEYREDUX_BOOK_KEY_FILE", "/srv/canary.key")).bookKeyFile());
    Path file = props("standalone.properties", "book-key-file=/srv/canary.key\n");
    assertNull(load(new String[] {"--config=" + file}, Map.of()).bookKeyFile());
  }

  @Test
  void aBookKeyFileThatIsNotAValidPathNamesTheSettingNotTheValue() {
    ConfigException e = loadFails(serverWith("--book-key-file=bad\u0000canary"), Map.of());
    assertEquals(ConfigKey.BOOK_KEY_FILE, e.key());
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
  }
}

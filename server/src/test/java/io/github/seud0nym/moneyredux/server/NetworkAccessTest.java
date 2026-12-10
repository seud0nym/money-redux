package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Parsing of the access settings, and their place in Config.load. Synthetic values only. */
class NetworkAccessTest {

  @TempDir Path work;

  private static final Path HOME = Path.of("/home/canary-user");
  private static final String[] NO_ARGS = {};
  private static final String CANARY = "CANARY_VALUE_9d2e";

  private static InetAddress ip(String text) {
    return InetAddress.ofLiteral(text);
  }

  private static boolean inDefault(String address) {
    return NetworkAccess.DEFAULT.allowedNetworks().stream().anyMatch(c -> c.contains(ip(address)));
  }

  private static ConfigException parseFails(String networks, String proxies, String hosts) {
    return assertThrows(ConfigException.class, () -> NetworkAccess.parse(networks, proxies, hosts));
  }

  private Config load(String[] args, Map<String, String> env) throws ConfigException {
    return Config.load(args, env, work, "Linux", HOME);
  }

  // ---- Cidr ----

  @Test
  void cidrContainsAddressesInsideThePrefix() {
    Cidr c = Cidr.parse("192.168.1.0/24");
    assertTrue(c.contains(ip("192.168.1.0")));
    assertTrue(c.contains(ip("192.168.1.255")));
    assertFalse(c.contains(ip("192.168.2.0")));
    assertFalse(c.contains(ip("192.168.0.255")));
  }

  @Test
  void cidrHostBitsBeyondThePrefixAreMaskedOff() {
    Cidr c = Cidr.parse("192.168.1.5/24");
    assertTrue(c.contains(ip("192.168.1.200")));
    assertFalse(c.contains(ip("192.168.2.5")));
  }

  @Test
  void bareIpv4AddressIsASingleHost() {
    Cidr c = Cidr.parse("203.0.113.9");
    assertTrue(c.contains(ip("203.0.113.9")));
    assertFalse(c.contains(ip("203.0.113.10")));
  }

  @Test
  void bareIpv6AddressIsASingleHost() {
    Cidr c = Cidr.parse("2001:db8::1");
    assertTrue(c.contains(ip("2001:db8::1")));
    assertFalse(c.contains(ip("2001:db8::2")));
  }

  @Test
  void prefixZeroMatchesEveryAddressOfThatFamily() {
    assertTrue(Cidr.parse("0.0.0.0/0").contains(ip("203.0.113.9")));
    assertTrue(Cidr.parse("::/0").contains(ip("2001:db8::1")));
  }

  @Test
  void prefixBoundariesAreAccepted() {
    assertTrue(Cidr.parse("10.1.2.3/32").contains(ip("10.1.2.3")));
    assertTrue(Cidr.parse("::1/128").contains(ip("::1")));
  }

  @Test
  void cidrOddPrefixLengthSplitsAByte() {
    Cidr c = Cidr.parse("172.16.0.0/12");
    assertTrue(c.contains(ip("172.31.255.255")));
    assertFalse(c.contains(ip("172.32.0.0")));
    assertFalse(c.contains(ip("172.15.255.255")));
  }

  @Test
  void ipv4NeverMatchesAnIpv6NetworkAndViceVersa() {
    assertFalse(Cidr.parse("::/0").contains(ip("127.0.0.1")));
    assertFalse(Cidr.parse("0.0.0.0/0").contains(ip("::1")));
  }

  @Test
  void ipv4MappedIpv6LiteralBehavesAsIpv4() {
    assertTrue(Cidr.parse("192.168.0.0/16").contains(ip("::ffff:192.168.1.5")));
  }

  @Test
  void cidrRejectsBadInput() {
    for (String bad :
        List.of(
            "example.com",
            "192.168.1.0/33",
            "::1/129",
            "10.0.0.0/-1",
            "10.0.0.0/x",
            "10.0.0.0/",
            "300.1.1.1",
            "",
            "garbage")) {
      assertThrows(IllegalArgumentException.class, () -> Cidr.parse(bad), bad);
    }
  }

  // ---- NetworkAccess.parse ----

  @Test
  void nullArgumentsGiveTheDefault() throws Exception {
    NetworkAccess a = NetworkAccess.parse(null, null, null);
    assertEquals(NetworkAccess.DEFAULT.allowedNetworks().size(), a.allowedNetworks().size());
    assertTrue(a.trustedProxies().isEmpty());
    assertTrue(a.allowedHosts().isEmpty());
  }

  @Test
  void defaultAllowsLoopbackAndPrivateRangesOnly() {
    assertTrue(inDefault("127.0.0.1"));
    assertTrue(inDefault("::1"));
    assertTrue(inDefault("10.20.30.40"));
    assertTrue(inDefault("172.16.0.1"));
    assertTrue(inDefault("192.168.1.20"));
    assertTrue(inDefault("169.254.1.1"));
    assertTrue(inDefault("fd12:3456::1"));
    assertTrue(inDefault("fe80::1"));
    assertFalse(inDefault("203.0.113.9"));
    assertFalse(inDefault("172.32.0.1"));
    assertFalse(inDefault("2001:db8::1"));
  }

  @Test
  void defaultHasNoTrustedProxiesOrHosts() {
    assertTrue(NetworkAccess.DEFAULT.trustedProxies().isEmpty());
    assertTrue(NetworkAccess.DEFAULT.allowedHosts().isEmpty());
  }

  @Test
  void listsAreStrippedAndEmptyEntriesIgnored() throws Exception {
    NetworkAccess a = NetworkAccess.parse(" 10.0.0.0/8 ,, 192.168.0.0/16 ,", null, null);
    assertEquals(2, a.allowedNetworks().size());
    assertTrue(a.allowedNetworks().get(0).contains(ip("10.1.1.1")));
    assertTrue(a.allowedNetworks().get(1).contains(ip("192.168.9.9")));
  }

  @Test
  void parsedNetworksReplaceTheDefaultsRatherThanExtendThem() throws Exception {
    NetworkAccess a = NetworkAccess.parse("10.0.0.0/8", null, null);
    assertEquals(1, a.allowedNetworks().size());
    assertFalse(a.allowedNetworks().get(0).contains(ip("127.0.0.1")));
  }

  @Test
  void blankOrCommaOnlyAllowedNetworksIsInvalid() {
    for (String blank : List.of("", "  ", ",", " , ,")) {
      ConfigException e = parseFails(blank, null, null);
      assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
      assertEquals(ConfigKey.ALLOWED_NETWORKS, e.key());
    }
  }

  @Test
  void badAllowedNetworkEntriesAreInvalidNamingTheSetting() {
    for (String bad :
        List.of("example.com", "10.0.0.0/33", "::1/129", "10.0.0.0/x", "10.0.0.0/8,garbage")) {
      ConfigException e = parseFails(bad, null, null);
      assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason(), bad);
      assertEquals(ConfigKey.ALLOWED_NETWORKS, e.key(), bad);
    }
  }

  @Test
  void badTrustedProxyEntriesAreInvalidNamingTheSetting() {
    ConfigException e = parseFails(null, "proxy.example.com", null);
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.TRUSTED_PROXIES, e.key());
    assertEquals(ConfigKey.TRUSTED_PROXIES, parseFails(null, "10.0.0.1/99", null).key());
  }

  @Test
  void blankTrustedProxiesAndHostsGiveEmptyCollections() throws Exception {
    NetworkAccess a = NetworkAccess.parse(null, "  ", ",");
    assertTrue(a.trustedProxies().isEmpty());
    assertTrue(a.allowedHosts().isEmpty());
  }

  @Test
  void trustedProxiesAcceptAddressesAndRanges() throws Exception {
    NetworkAccess a = NetworkAccess.parse(null, "10.0.0.1, fd00::/8", null);
    assertEquals(2, a.trustedProxies().size());
    assertTrue(a.trustedProxies().get(0).contains(ip("10.0.0.1")));
    assertTrue(a.trustedProxies().get(1).contains(ip("fd00::5")));
  }

  @Test
  void allowedHostsAreStoredLowerCase() throws Exception {
    NetworkAccess a = NetworkAccess.parse(null, null, "Money.Example.com, NAS-1");
    assertEquals(Set.of("money.example.com", "nas-1"), a.allowedHosts());
  }

  @Test
  void badAllowedHostsAreInvalidNamingTheSetting() {
    for (String bad :
        List.of(
            "money.example.com:8080",
            "*.example.com",
            "money example.com",
            "under_score.example",
            "http://money.example.com",
            "money.example.com/")) {
      ConfigException e = parseFails(null, null, bad);
      assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason(), bad);
      assertEquals(ConfigKey.ALLOWED_HOSTS, e.key(), bad);
    }
  }

  @Test
  void configExceptionNeverCarriesTheOffendingValue() {
    ConfigException e = parseFails(CANARY, null, null);
    assertFalse(String.valueOf(e.getMessage()).contains(CANARY));
    assertFalse(e.toString().contains(CANARY));
    assertNull(e.getCause());
  }

  // ---- ConfigKey ----

  @Test
  void configKeysHaveTheirPropertyFlagAndEnvNames() {
    assertEquals("allowed-networks", ConfigKey.ALLOWED_NETWORKS.property());
    assertEquals("--allowed-networks", ConfigKey.ALLOWED_NETWORKS.flag());
    assertEquals("MONEYREDUX_ALLOWED_NETWORKS", ConfigKey.ALLOWED_NETWORKS.env());
    assertEquals("trusted-proxies", ConfigKey.TRUSTED_PROXIES.property());
    assertEquals("--trusted-proxies", ConfigKey.TRUSTED_PROXIES.flag());
    assertEquals("MONEYREDUX_TRUSTED_PROXIES", ConfigKey.TRUSTED_PROXIES.env());
    assertEquals("allowed-hosts", ConfigKey.ALLOWED_HOSTS.property());
    assertEquals("--allowed-hosts", ConfigKey.ALLOWED_HOSTS.flag());
    assertEquals("MONEYREDUX_ALLOWED_HOSTS", ConfigKey.ALLOWED_HOSTS.env());
  }

  // ---- Config ----

  @Test
  void shorterConfigConstructorGivesTheDefaultAccess() {
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            Path.of("canary-data-dir"),
            true,
            Path.of("canary-data-dir").resolve("logs"),
            Duration.ofSeconds(15));
    assertEquals(NetworkAccess.DEFAULT, c.access());
  }

  @Test
  void loadGivesTheDefaultAccessWhenNothingIsSet() throws Exception {
    assertEquals(NetworkAccess.DEFAULT, load(new String[] {"--mode=server"}, Map.of()).access());
    assertEquals(NetworkAccess.DEFAULT, load(NO_ARGS, Map.of()).access());
  }

  @Test
  void loadReadsAccessSettingsFromFlags() throws Exception {
    Config c =
        load(
            new String[] {
              "--mode=server",
              "--allowed-networks=10.0.0.0/8",
              "--trusted-proxies=10.0.0.2",
              "--allowed-hosts=money.example.com"
            },
            Map.of());
    assertEquals(1, c.access().allowedNetworks().size());
    assertTrue(c.access().trustedProxies().get(0).contains(ip("10.0.0.2")));
    assertEquals(Set.of("money.example.com"), c.access().allowedHosts());
  }

  @Test
  void loadReadsAccessSettingsFromEnvironment() throws Exception {
    Config c =
        load(
            new String[] {"--mode=server"},
            Map.of(
                "MONEYREDUX_ALLOWED_NETWORKS", "10.0.0.0/8",
                "MONEYREDUX_TRUSTED_PROXIES", "10.0.0.2",
                "MONEYREDUX_ALLOWED_HOSTS", "money.example.com"));
    assertEquals(1, c.access().allowedNetworks().size());
    assertEquals(1, c.access().trustedProxies().size());
    assertEquals(Set.of("money.example.com"), c.access().allowedHosts());
  }

  @Test
  void loadReadsAccessSettingsFromProperties() throws Exception {
    Files.writeString(
        work.resolve("money-redux.properties"),
        "allowed-networks=10.0.0.0/8\ntrusted-proxies=10.0.0.2\nallowed-hosts=money.example.com\n");
    Config c = load(new String[] {"--mode=server"}, Map.of());
    assertEquals(1, c.access().allowedNetworks().size());
    assertEquals(1, c.access().trustedProxies().size());
    assertEquals(Set.of("money.example.com"), c.access().allowedHosts());
  }

  @Test
  void flagBeatsEnvironmentBeatsProperties() throws Exception {
    Files.writeString(work.resolve("money-redux.properties"), "allowed-hosts=prop.example.com\n");
    Map<String, String> env = Map.of("MONEYREDUX_ALLOWED_HOSTS", "env.example.com");
    assertEquals(
        Set.of("flag.example.com"),
        load(new String[] {"--mode=server", "--allowed-hosts=flag.example.com"}, env)
            .access()
            .allowedHosts());
    assertEquals(
        Set.of("env.example.com"),
        load(new String[] {"--mode=server"}, env).access().allowedHosts());
    assertEquals(
        Set.of("prop.example.com"),
        load(new String[] {"--mode=server"}, Map.of()).access().allowedHosts());
  }

  @Test
  void loadRejectsAnInvalidValueNamingTheKeyButNotTheValue() {
    ConfigException e =
        assertThrows(
            ConfigException.class,
            () -> load(new String[] {"--mode=server", "--allowed-networks=" + CANARY}, Map.of()));
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.ALLOWED_NETWORKS, e.key());
    assertFalse(e.toString().contains(CANARY));

    ConfigException p =
        assertThrows(
            ConfigException.class,
            () -> load(new String[] {"--trusted-proxies=" + CANARY}, Map.of()));
    assertEquals(ConfigKey.TRUSTED_PROXIES, p.key());

    ConfigException h =
        assertThrows(
            ConfigException.class,
            () -> load(NO_ARGS, Map.of("MONEYREDUX_ALLOWED_HOSTS", CANARY + ":80")));
    assertEquals(ConfigKey.ALLOWED_HOSTS, h.key());
  }

  @Test
  void loadRejectsBlankAllowedNetworks() {
    ConfigException e =
        assertThrows(
            ConfigException.class,
            () -> load(new String[] {"--mode=server", "--allowed-networks= "}, Map.of()));
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason());
    assertEquals(ConfigKey.ALLOWED_NETWORKS, e.key());
  }
}

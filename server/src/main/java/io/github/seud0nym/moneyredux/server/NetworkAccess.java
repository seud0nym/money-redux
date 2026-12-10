package io.github.seud0nym.moneyredux.server;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Who may use a server-mode server (docs/architecture.md, Server mode access). Server mode has no
 * login yet: it serves the household LAN and refuses everything else.
 *
 * @param allowedNetworks the client addresses served
 * @param trustedProxies reverse proxies whose {@code X-Forwarded-For} names the client
 * @param allowedHosts {@code Host} names accepted beside IP literals, single-label names and the
 *     local-only domains; lower-case
 */
public record NetworkAccess(
    List<Cidr> allowedNetworks, List<Cidr> trustedProxies, Set<String> allowedHosts) {

  /** Loopback, the private IPv4 ranges, IPv4 link-local, IPv6 unique-local and link-local. */
  static final String DEFAULT_NETWORKS =
      "127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,169.254.0.0/16,fc00::/7,fe80::/10";

  public static final NetworkAccess DEFAULT =
      new NetworkAccess(fixedCidrs(DEFAULT_NETWORKS), List.of(), Set.of());

  public NetworkAccess {
    allowedNetworks = List.copyOf(allowedNetworks);
    trustedProxies = List.copyOf(trustedProxies);
    allowedHosts = Set.copyOf(allowedHosts);
  }

  /**
   * Reads the three settings; null takes that part's default.
   *
   * @throws ConfigException {@code INVALID_VALUE} and the setting at fault, never its value
   */
  public static NetworkAccess parse(String networks, String proxies, String hosts)
      throws ConfigException {
    List<Cidr> allowed =
        networks == null ? DEFAULT.allowedNetworks : cidrs(networks, ConfigKey.ALLOWED_NETWORKS);
    if (allowed.isEmpty()) {
      // Serving no one is never meant: it is a mistake in the setting.
      throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.ALLOWED_NETWORKS);
    }
    List<Cidr> trusted = proxies == null ? List.of() : cidrs(proxies, ConfigKey.TRUSTED_PROXIES);
    Set<String> names = new LinkedHashSet<>();
    if (hosts != null) {
      for (String entry : entries(hosts)) {
        String name = entry.toLowerCase(Locale.ROOT);
        if (!name.matches("[a-z0-9-]+(\\.[a-z0-9-]+)*")) {
          throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.ALLOWED_HOSTS);
        }
        names.add(name);
      }
    }
    return new NetworkAccess(allowed, trusted, names);
  }

  private static List<Cidr> cidrs(String text, ConfigKey key) throws ConfigException {
    List<Cidr> out = new ArrayList<>();
    for (String entry : entries(text)) {
      try {
        out.add(Cidr.parse(entry));
      } catch (IllegalArgumentException e) {
        throw new ConfigException(ConfigException.Reason.INVALID_VALUE, key);
      }
    }
    return out;
  }

  private static List<Cidr> fixedCidrs(String text) {
    List<Cidr> out = new ArrayList<>();
    for (String entry : entries(text)) {
      out.add(Cidr.parse(entry));
    }
    return out;
  }

  private static List<String> entries(String text) {
    List<String> out = new ArrayList<>();
    for (String part : text.split(",", -1)) {
      String s = part.strip();
      if (!s.isEmpty()) {
        out.add(s);
      }
    }
    return out;
  }

  /** Whether any range in {@code ranges} holds the address. */
  static boolean anyContains(List<Cidr> ranges, InetAddress address) {
    for (Cidr c : ranges) {
      if (c.contains(address)) {
        return true;
      }
    }
    return false;
  }
}

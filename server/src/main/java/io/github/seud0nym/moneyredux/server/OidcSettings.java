package io.github.seud0nym.moneyredux.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The OIDC provider that people may sign in through, as the operator set it (docs/architecture.md,
 * Sign-in). The client secret is only ever in a file, never in a flag or the environment, which
 * show up in process listings and {@code docker inspect}.
 *
 * @param issuer the provider's issuer URL, exactly as the provider names itself
 * @param clientId this app's client id at the provider
 * @param clientSecretFile the file that holds the client secret, and nothing else
 * @param allowedUsers the {@code sub}s that may sign in; null for everyone the provider lets in
 */
public record OidcSettings(
    String issuer, String clientId, Path clientSecretFile, Set<String> allowedUsers) {

  /** The value of {@code oidc-allowed-users} that lets in everyone the provider does. */
  private static final String ANYONE = "*";

  private static final long MAX_SECRET_BYTES = 4096;

  /** What nobody but the file's owner may have. */
  private static final Set<PosixFilePermission> SHARED =
      EnumSet.of(
          PosixFilePermission.GROUP_READ,
          PosixFilePermission.GROUP_WRITE,
          PosixFilePermission.OTHERS_READ,
          PosixFilePermission.OTHERS_WRITE);

  public OidcSettings {
    allowedUsers = allowedUsers == null ? null : Set.copyOf(allowedUsers);
  }

  /**
   * Reads the settings, each null when not given. Who may sign in has no default: a provider that
   * serves more people than the household must not open the books to all of them by an oversight.
   *
   * @return null when none is given: OIDC is off
   * @throws ConfigException {@code OIDC_INCOMPLETE} and the setting that is missing, or {@code
   *     INVALID_VALUE} and the one at fault, never its value
   */
  static OidcSettings parse(String issuer, String clientId, Path secretFile, String allowed)
      throws ConfigException {
    if (issuer == null && clientId == null && secretFile == null && allowed == null) {
      return null;
    }
    require(issuer, ConfigKey.OIDC_ISSUER);
    require(clientId, ConfigKey.OIDC_CLIENT_ID);
    require(secretFile, ConfigKey.OIDC_CLIENT_SECRET_FILE);
    require(allowed, ConfigKey.OIDC_ALLOWED_USERS);
    URI uri = uri(issuer.strip());
    if (uri == null || uri.getRawQuery() != null) {
      throw invalid(ConfigKey.OIDC_ISSUER);
    }
    if (clientId.isBlank()) {
      throw invalid(ConfigKey.OIDC_CLIENT_ID);
    }
    List<String> users = NetworkAccess.entries(allowed);
    boolean anyone = users.contains(ANYONE);
    if (users.isEmpty() || (anyone && users.size() > 1)) {
      throw invalid(ConfigKey.OIDC_ALLOWED_USERS);
    }
    return new OidcSettings(
        issuer.strip(), clientId.strip(), secretFile, anyone ? null : Set.copyOf(users));
  }

  /**
   * A URL that the app may send the client secret to, or take the provider's keys from: {@code
   * https}, or {@code http} to this machine itself.
   *
   * @return null if the text is not one
   */
  static URI uri(String text) {
    URI uri;
    try {
      uri = new URI(text);
    } catch (URISyntaxException e) {
      return null;
    }
    String host = uri.getHost();
    if (host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
      return null;
    }
    if ("https".equalsIgnoreCase(uri.getScheme())) {
      return uri;
    }
    InetAddress address = Cidr.literal(host);
    boolean loopback =
        host.equalsIgnoreCase("localhost") || (address != null && address.isLoopbackAddress());
    return loopback && "http".equalsIgnoreCase(uri.getScheme()) ? uri : null;
  }

  /**
   * The client secret, once the file is known to be its owner's alone. Unlike the machine key file
   * (docs/schema-design.md D18.5), one that others can read is refused: with the secret, another
   * program could take this app's place at the provider. Where there are no POSIX permissions
   * (Windows) they are not checked.
   *
   * @throws ConfigException {@code OIDC_SECRET_FILE_UNUSABLE} or {@code
   *     OIDC_SECRET_FILE_NOT_PRIVATE}
   */
  String readSecret() throws ConfigException {
    try {
      Path real = clientSecretFile.toRealPath();
      if (!Files.isRegularFile(real)) {
        throw unusable();
      }
      if (real.getFileSystem().supportedFileAttributeViews().contains("posix")
          && Files.getPosixFilePermissions(real).stream().anyMatch(SHARED::contains)) {
        throw new ConfigException(
            ConfigException.Reason.OIDC_SECRET_FILE_NOT_PRIVATE, ConfigKey.OIDC_CLIENT_SECRET_FILE);
      }
      if (Files.size(real) > MAX_SECRET_BYTES) {
        throw unusable();
      }
      String secret = Files.readString(real).strip();
      if (secret.isEmpty()) {
        throw unusable();
      }
      return secret;
    } catch (IOException | RuntimeException e) {
      throw unusable();
    }
  }

  private static ConfigException unusable() {
    return new ConfigException(
        ConfigException.Reason.OIDC_SECRET_FILE_UNUSABLE, ConfigKey.OIDC_CLIENT_SECRET_FILE);
  }

  private static void require(Object value, ConfigKey key) throws ConfigException {
    if (value == null) {
      throw new ConfigException(ConfigException.Reason.OIDC_INCOMPLETE, key);
    }
  }

  private static ConfigException invalid(ConfigKey key) {
    return new ConfigException(ConfigException.Reason.INVALID_VALUE, key);
  }
}

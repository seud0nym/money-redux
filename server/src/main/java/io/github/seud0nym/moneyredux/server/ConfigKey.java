package io.github.seud0nym.moneyredux.server;

/** The settings a user can give, named so a failure can say which one without echoing its value. */
public enum ConfigKey {
  MODE("mode", "--mode", "MONEYREDUX_MODE"),
  HOST("host", "--host", "MONEYREDUX_HOST"),
  PORT("port", "--port", "MONEYREDUX_PORT"),
  DATA_DIR("data-dir", "--data-dir", "MONEYREDUX_DATA_DIR"),
  LOG_DIR("log-dir", "--log-dir", "MONEYREDUX_LOG_DIR"),
  BOOK_FILE("book-file", "--book-file", "MONEYREDUX_BOOK_FILE"),
  CONFIG("config", "--config", "MONEYREDUX_CONFIG"),
  SHUTDOWN_GRACE("shutdown-grace", "--shutdown-grace", "MONEYREDUX_SHUTDOWN_GRACE"),
  ALLOWED_NETWORKS("allowed-networks", "--allowed-networks", "MONEYREDUX_ALLOWED_NETWORKS"),
  TRUSTED_PROXIES("trusted-proxies", "--trusted-proxies", "MONEYREDUX_TRUSTED_PROXIES"),
  ALLOWED_HOSTS("allowed-hosts", "--allowed-hosts", "MONEYREDUX_ALLOWED_HOSTS"),
  OPEN_WINDOW("open-window", "--open-window", "MONEYREDUX_OPEN_WINDOW"),
  NEW_WINDOW("new-window", "--new-window", "MONEYREDUX_NEW_WINDOW"),
  ALLOW_SHARED_DATA_DIR(
      "allow-shared-data-dir", "--allow-shared-data-dir", "MONEYREDUX_ALLOW_SHARED_DATA_DIR"),
  ALLOW_PLAIN_SECRETS(
      "allow-plain-secrets", "--allow-plain-secrets", "MONEYREDUX_ALLOW_PLAIN_SECRETS"),
  BOOK_KEY_FILE("book-key-file", "--book-key-file", "MONEYREDUX_BOOK_KEY_FILE"),
  OIDC_ISSUER("oidc-issuer", "--oidc-issuer", "MONEYREDUX_OIDC_ISSUER"),
  OIDC_CLIENT_ID("oidc-client-id", "--oidc-client-id", "MONEYREDUX_OIDC_CLIENT_ID"),
  OIDC_CLIENT_SECRET_FILE(
      "oidc-client-secret-file", "--oidc-client-secret-file", "MONEYREDUX_OIDC_CLIENT_SECRET_FILE"),
  OIDC_ALLOWED_USERS("oidc-allowed-users", "--oidc-allowed-users", "MONEYREDUX_OIDC_ALLOWED_USERS");

  private final String property;
  private final String flag;
  private final String env;

  ConfigKey(String property, String flag, String env) {
    this.property = property;
    this.flag = flag;
    this.env = env;
  }

  /** Key in {@code money-redux.properties}. */
  public String property() {
    return property;
  }

  /** Command-line flag, used as {@code --flag=value}. */
  public String flag() {
    return flag;
  }

  /** Environment variable name. */
  public String env() {
    return env;
  }
}

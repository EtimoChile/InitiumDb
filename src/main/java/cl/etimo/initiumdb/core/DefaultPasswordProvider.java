package cl.etimo.initiumdb.core;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Default provider: the password is looked up first in the environment ({@code
 * IDB_<ENV>_<ALIAS>_PASSWORD}), then under the alias in the local secrets file of the environment.
 * Cleartext values found there are encrypted in place. It does not depend on the user name.
 */
public final class DefaultPasswordProvider implements PasswordProvider {

  private final Map<String, String> env;
  private final Path secretsFile;
  private final Supplier<byte[]> key;
  private final Supplier<byte[]> newKey;
  private final Consumer<String> notice;

  /**
   * @param secretsFile the secrets file of the environment whose passwords are asked for
   * @param key loads the existing master key, to decrypt
   * @param newKey loads or creates the master key, to encrypt cleartext values
   * @param notice receives a message naming the file when cleartext values were encrypted
   */
  public DefaultPasswordProvider(
      Map<String, String> env,
      Path secretsFile,
      Supplier<byte[]> key,
      Supplier<byte[]> newKey,
      Consumer<String> notice) {
    this.env = env;
    this.secretsFile = secretsFile;
    this.key = key;
    this.newKey = newKey;
    this.notice = notice;
  }

  @Override
  public String password(String environment, String alias, String username) {
    String fromEnv = env.get(EnvironmentConfig.variableName(environment, alias, "PASSWORD"));
    if (fromEnv != null && !fromEnv.isEmpty()) {
      return fromEnv;
    }
    return SecretsFile.resolve(secretsFile, alias, key, newKey, notice);
  }
}

package cl.etimo.initiumdb.core;

/** Source of database passwords: the password of one alias of one environment. */
public interface PasswordProvider {

  /**
   * Returns the password of {@code username} in the database that {@code alias} names in {@code
   * environment}. Callers must never log it; a failure is an {@link InitiumDbException} that names
   * the alias and the source, never the password.
   */
  String password(String environment, String alias, String username);
}

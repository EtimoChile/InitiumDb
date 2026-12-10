package cl.etimo.initiumdb.core;

import cl.etimo.initiumdb.db.Engines;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Environment configuration: maps case aliases to physical databases. Holds no passwords. Aliases
 * follow {@link Names}. Each field can also come from the {@code IDB_<ENV>_<ALIAS>_ENGINE}, {@code
 * IDB_<ENV>_<ALIAS>_URL} and {@code IDB_<ENV>_<ALIAS>_USER} environment variables, which win over
 * the file; {@code <ENV>} is the environment name in upper case.
 */
public record EnvironmentConfig(String environment, Map<String, DatabaseSettings> databases) {

  /** Connection settings of one alias. The password is not one of them: a provider gives it. */
  public record DatabaseSettings(String engine, String jdbcUrl, String username) {

    /** Omits the JDBC URL and the user so they never reach logs. */
    @Override
    public String toString() {
      return "DatabaseSettings[engine=" + engine + "]";
    }
  }

  private static final String[] FIELDS = {"ENGINE", "URL", "USER"};

  /**
   * Name of the variable holding a field of an alias: {@code ENGINE}, {@code URL}, {@code USER} or
   * {@code PASSWORD}.
   */
  public static String variableName(String environment, String alias, String field) {
    return "IDB_" + environment.toUpperCase(Locale.ROOT) + "_" + alias + "_" + field;
  }

  /** Returns the settings of an alias or fails naming the alias and environment. */
  public DatabaseSettings database(String alias) {
    DatabaseSettings settings = databases.get(alias);
    if (settings == null) {
      throw new InitiumDbException(
          "Alias '" + alias + "' is not defined in environment '" + environment + "'.");
    }
    return settings;
  }

  /**
   * Loads the environment: {@code file} (optional when every alias in {@code aliases} is fully
   * defined by environment variables) overlaid with the {@code IDB_<ENV>_<ALIAS>_*} variables.
   */
  public static EnvironmentConfig load(
      Path file, String expectedEnvironment, Collection<String> aliases, Map<String, String> env) {
    Map<String, Map<String, String>> raw = new LinkedHashMap<>();
    boolean fileExists = Files.exists(file);
    if (fileExists) {
      readFile(file, expectedEnvironment, raw);
    }
    for (String alias : aliases) {
      Names.require(alias, "database alias", "the case file");
      raw.computeIfAbsent(alias, k -> new LinkedHashMap<>());
    }
    rejectRetiredVariables(file, expectedEnvironment, aliases, raw.keySet(), env);
    Map<String, DatabaseSettings> result = new LinkedHashMap<>();
    for (Map.Entry<String, Map<String, String>> entry : raw.entrySet()) {
      String alias = entry.getKey();
      Map<String, String> fields = entry.getValue();
      for (String field : FIELDS) {
        String name = variableName(expectedEnvironment, alias, field);
        if (isSet(env, name)) {
          fields.put(field, env.get(name));
        }
      }
      result.put(alias, settings(expectedEnvironment, alias, fields, file, fileExists));
    }
    if (result.isEmpty()) {
      throw new InitiumDbException("Environment file not found: " + file);
    }
    return new EnvironmentConfig(expectedEnvironment, Map.copyOf(result));
  }

  /** A blank variable overrides nothing. */
  private static boolean isSet(Map<String, String> env, String name) {
    String value = env.get(name);
    return value != null && !value.isBlank();
  }

  /**
   * Fails on the variables read before the environment was part of their names (DEC-030). Ignoring
   * an override would send the command to the database of the file instead, without a word.
   */
  private static void rejectRetiredVariables(
      Path file,
      String environment,
      Collection<String> used,
      Collection<String> defined,
      Map<String, String> env) {
    Map<String, String> retired = new LinkedHashMap<>();
    Set<String> current = new HashSet<>();
    for (String alias : defined) {
      for (String field : FIELDS) {
        current.add(variableName(environment, alias, field));
      }
      current.add(variableName(environment, alias, "PASSWORD"));
    }
    for (String alias : used) {
      String other = environmentPrefix(environment, alias);
      for (String field : FIELDS) {
        String name = "IDB_" + alias + "_" + field;
        String replacement = variableName(environment, alias, field);
        // Such a name is also a variable of that environment. It is let through when it clearly
        // overrides nothing here.
        if (other == null
            || !(isSet(env, replacement) || Files.exists(file.resolveSibling(other + ".yml")))) {
          retired.put(name, replacement);
        }
      }
      retired.put("IDB_CREDENTIAL_" + alias, variableName(environment, alias, "PASSWORD"));
    }
    retired.forEach(
        (name, replacement) -> {
          // With aliases such as CRM and DEV_CRM an old name can also be a current one.
          if (env.containsKey(name) && !current.contains(name)) {
            throw new InitiumDbException(name + " is not read: use " + replacement + " instead.");
          }
        });
  }

  /**
   * The other environment named by the start of an alias, as {@code qa} in {@code QA_CRM}, or
   * {@code null}: {@code IDB_QA_CRM_URL} is then also the variable of alias {@code CRM} in {@code
   * qa}.
   */
  private static String environmentPrefix(String environment, String alias) {
    int cut = alias.indexOf('_');
    // Without a valid alias after the prefix it cannot be a variable of another environment.
    if (cut < 0 || !Names.isValid(alias.substring(cut + 1))) {
      return null;
    }
    String other = alias.substring(0, cut).toLowerCase(Locale.ROOT);
    return other.equals(environment) ? null : other;
  }

  private static DatabaseSettings settings(
      String environment, String alias, Map<String, String> fields, Path file, boolean fileExists) {
    for (String field : FIELDS) {
      if (!fields.containsKey(field)) {
        throw new InitiumDbException(
            fileExists
                ? "Database '"
                    + alias
                    + "' is not fully defined: set it in "
                    + file
                    + " or set "
                    + variableName(environment, alias, field)
                    + "."
                : "Environment file not found: "
                    + file
                    + " (alternatively set "
                    + variableName(environment, alias, field)
                    + ").");
      }
    }
    String engine = fields.get("ENGINE");
    Engines.named(engine);
    return new DatabaseSettings(engine, fields.get("URL"), fields.get("USER"));
  }

  private static void readFile(
      Path file, String expectedEnvironment, Map<String, Map<String, String>> raw) {
    ObjectNode root = YamlFiles.readObject(file, "Environment file");
    YamlFiles.requireVersion(root, file);
    String environment = YamlFiles.requiredText(root, "environment", file);
    if (!environment.equals(expectedEnvironment)) {
      throw new InitiumDbException(
          "Environment file "
              + file
              + " declares environment '"
              + environment
              + "', expected '"
              + expectedEnvironment
              + "'.");
    }
    ObjectNode databases = YamlFiles.requiredObject(root, "databases", file);
    for (Map.Entry<String, JsonNode> entry : databases.properties()) {
      Names.require(entry.getKey(), "database alias", file.toString());
      JsonNode node = entry.getValue();
      if (!(node instanceof ObjectNode)) {
        throw new InitiumDbException(
            "Database '" + entry.getKey() + "' in " + file + " must be a mapping.");
      }
      Map<String, String> fields = new LinkedHashMap<>();
      put(fields, "ENGINE", YamlFiles.optionalText(node, "engine", file));
      put(fields, "URL", YamlFiles.optionalText(node, "jdbcUrl", file));
      put(fields, "USER", YamlFiles.optionalText(node, "username", file));
      // Ignoring it would look the password up under another name than the file asks for.
      if (node.has("credential")) {
        throw new InitiumDbException(
            "'credential' of database '"
                + entry.getKey()
                + "' in "
                + file
                + " is not supported: remove it; the password is looked up by the alias.");
      }
      raw.put(entry.getKey(), fields);
    }
  }

  private static void put(Map<String, String> fields, String name, String value) {
    if (value != null) {
      fields.put(name, value);
    }
  }
}

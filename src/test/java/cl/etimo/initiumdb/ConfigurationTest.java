package cl.etimo.initiumdb;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Contract: README.md > "Case configuration" and "Environment configuration". */
class ConfigurationTest {

  @TempDir Path tmp;
  Fixture fx;

  @AfterEach
  void renameTheCaseBeforeCleanup() throws IOException {
    Fixture.renameBeforeCleanup(tmp.resolve("project"));
  }

  @BeforeEach
  void setUp() {
    fx = new Fixture(tmp);
    fx.write("CRM.dataset.xml", "<dataset/>");
  }

  @Test
  void aCaseWithoutVersionIsRejected() {
    // Spec: README.md > Case configuration
    // Given
    fx.writeCase("name: t\ndatabases:\n  - alias: CRM\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("version");
  }

  @Test
  void aCaseWithoutDatabaseStepsIsRejected() {
    // Spec: README.md > Case configuration
    // Given
    fx.writeCase("version: 1\ndatabases: []\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("databases");
  }

  @Test
  void aMissingCaseFileIsRejected() throws Exception {
    // Spec: README.md > Case configuration
    // Given
    java.nio.file.Files.delete(fx.caseFile());
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Case file not found");
  }

  @Test
  void aMissingEnvironmentFileIsRejected() throws Exception {
    // Spec: README.md > Environment configuration
    // Given
    java.nio.file.Files.delete(fx.configDir.resolve("dev.yml"));
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Environment file not found");
  }

  @Test
  void anEnvironmentFileDeclaringAnotherEnvironmentIsRejected() {
    // Spec: README.md > Environment configuration
    // Given
    fx.writeEnvironment(
        "version: 1\nenvironment: qa\ndatabases:\n  CRM:\n    engine: postgresql\n"
            + "    jdbcUrl: \"x\"\n    username: u\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("declares environment 'qa'");
  }

  @Test
  void anUnsupportedEngineIsRejected() {
    // Spec: README.md > Runtime and database support
    // Given
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  CRM:\n    engine: mysql\n"
            + "    jdbcUrl: \"x\"\n    username: u\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err())
        .contains("Unsupported engine 'mysql'")
        .contains("oracle")
        .contains("postgresql");
  }

  @Test
  void malformedEnvironmentYamlIsRejectedWithoutEchoingItsContent() {
    // Spec: README.md > Connections and secrets (no JDBC secrets in logs)
    // Given
    fx.writeEnvironment("jdbcUrl: \"jdbc:secret-host\nenvironment: [dev\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.out() + run.err()).doesNotContain("secret-host");
  }

  @Test
  void thePasswordOfAnAliasIsReadFromItsVariableOrFromTheSecretsFileUnderTheAlias() {
    // Spec: README.md > Environment configuration (the password is looked up by environment, alias)
    // Given: no password variable, and the secrets file keyed by alias
    fx.write("../cfg/dev.secrets.json", "{\"CRM\": \"" + Fixture.PASSWORD + "\"}");
    // When
    CliRun run = CliRun.prepare(java.util.Map.of(), fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
  }

  @Test
  void variablesOfAnotherEnvironmentAreIgnored() {
    // Spec: README.md > Environment configuration (variables name their environment)
    // Given: qa variables that would break the dev connection if they were read
    java.util.Map<String, String> env =
        java.util.Map.of(
            "IDB_DEV_CRM_PASSWORD",
            Fixture.PASSWORD,
            "IDB_QA_CRM_PASSWORD",
            "wrong",
            "IDB_QA_CRM_URL",
            "jdbc:nodriver://qa",
            "IDB_QA_CRM_USER",
            "wrong");
    // When
    CliRun run = CliRun.prepare(env, fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
  }

  @Test
  void variablesWithoutTheEnvironmentInTheirNameFailNamingTheReplacement() {
    // Spec: README.md > Environment configuration (retired variable names are rejected)
    for (String[] retired :
        new String[][] {
          {"IDB_CRM_ENGINE", "IDB_DEV_CRM_ENGINE"},
          {"IDB_CRM_URL", "IDB_DEV_CRM_URL"},
          {"IDB_CRM_USER", "IDB_DEV_CRM_USER"},
          {"IDB_CREDENTIAL_CRM", "IDB_DEV_CRM_PASSWORD"},
        }) {
      // Given
      java.util.Map<String, String> env = new java.util.HashMap<>(fx.env);
      env.put(retired[0], "retired-value");
      // When
      CliRun run = CliRun.prepare(env, fx.home, fx.prepareArgs());
      // Then
      assertThat(run.exitCode()).as(retired[0]).isEqualTo(1);
      assertThat(run.err())
          .contains(retired[0] + " is not read: use " + retired[1])
          .doesNotContain("retired-value");
    }
  }

  @Test
  void anOldNameThatIsAlsoAVariableOfAnotherEnvironmentIsNotRejected() {
    // Spec: README.md > Environment configuration (variables of other environments are ignored)
    // Given: dev has alias QA_CRM, so IDB_QA_CRM_URL is both its old name and qa's URL of CRM
    String database =
        ":\n    engine: postgresql\n    jdbcUrl: \"" + fx.url + "\"\n    username: sa\n";
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  CRM" + database + "  QA_CRM" + database);
    fx.writeCase("version: 1\ndatabases:\n  - alias: QA_CRM\n");
    fx.write("QA_CRM.queries.yml", "tables:\n  - name: CUSTOMER\n");
    fx.write("QA_CRM.dataset.xml", fx.read("CRM.dataset.xml"));
    java.util.Map<String, String> env = new java.util.HashMap<>(fx.env);
    env.put("IDB_DEV_QA_CRM_PASSWORD", Fixture.PASSWORD);
    env.put("IDB_QA_CRM_URL", "jdbc:nodriver://qa");
    // When: there is no qa environment
    CliRun withoutQa = CliRun.prepare(env, fx.home, fx.prepareArgs());
    // Then
    assertThat(withoutQa.exitCode()).isEqualTo(1);
    assertThat(withoutQa.err()).contains("IDB_QA_CRM_URL is not read");

    // When: the replacement is blank, so it does not take over the old override
    java.util.Map<String, String> blank = new java.util.HashMap<>(env);
    blank.put("IDB_DEV_QA_CRM_URL", " ");
    CliRun withBlank = CliRun.prepare(blank, fx.home, fx.prepareArgs());
    // Then
    assertThat(withBlank.exitCode()).isEqualTo(1);
    assertThat(withBlank.err()).contains("IDB_QA_CRM_URL is not read");

    // When: the replacement is set, so the old name overrides nothing
    java.util.Map<String, String> replaced = new java.util.HashMap<>(env);
    replaced.put("IDB_DEV_QA_CRM_URL", fx.url);
    CliRun withReplacement = CliRun.prepare(replaced, fx.home, fx.prepareArgs());
    // Then
    assertThat(withReplacement.exitCode()).as(withReplacement.err()).isZero();

    // When: qa is an environment of the configuration directory
    fx.write("../cfg/qa.yml", "version: 1\nenvironment: qa\ndatabases: {}\n");
    CliRun withQa = CliRun.prepare(env, fx.home, fx.prepareArgs());
    // Then
    assertThat(withQa.exitCode()).as(withQa.err()).isZero();
  }

  @Test
  void anOldNameThatCannotBelongToAnotherEnvironmentIsRejected() {
    // Spec: README.md > Environment configuration (only a real variable of qa is ambiguous)
    // Given: 2024 is not an alias, so IDB_QA_2024_URL is not a variable of qa
    fx.writeCase("version: 1\ndatabases:\n  - alias: QA_2024\n");
    fx.write("../cfg/qa.yml", "version: 1\nenvironment: qa\ndatabases: {}\n");
    java.util.Map<String, String> env = new java.util.HashMap<>(fx.env);
    env.put("IDB_QA_2024_URL", "jdbc:nodriver://old");
    // When
    CliRun run = CliRun.prepare(env, fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("IDB_QA_2024_URL is not read");
  }

  @Test
  void oldNamesOfAliasesTheCaseDoesNotUseAreNotChecked() {
    // Spec: README.md > Environment configuration (old names fail for the aliases a command uses)
    // Given: the environment file also defines BILLING, which the case does not use
    String database =
        ":\n    engine: postgresql\n    jdbcUrl: \"" + fx.url + "\"\n    username: sa\n";
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  CRM" + database + "  BILLING" + database);
    java.util.Map<String, String> env = new java.util.HashMap<>(fx.env);
    env.put("IDB_BILLING_URL", "jdbc:nodriver://old");
    // When
    CliRun run = CliRun.prepare(env, fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
  }

  @Test
  void theCredentialFieldIsRejected() {
    // Spec: README.md > Environment configuration (there is no credential field)
    // Given
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  CRM:\n    engine: postgresql\n"
            + "    jdbcUrl: x\n    username: u\n    credential: CRM\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("'credential' of database 'CRM'").contains("not supported");
  }

  @Test
  void environmentNamesAreLowerCaseLettersAndDigits() {
    // Spec: README.md > Initialization (environment names)
    for (String name : new String[] {"DEV", "qa_cl", "qa-cl", "1qa"}) {
      // When
      CliRun run =
          CliRun.prepare(
              fx.env,
              fx.home,
              "--case",
              fx.casePath().toString(),
              "--environment",
              name,
              "--config-dir",
              fx.configDir.toString());
      // Then
      assertThat(run.exitCode()).as(name).isEqualTo(1);
      assertThat(run.err()).as(name).contains("Invalid environment name");
    }
  }

  @Test
  void aliasesMustBeUpperCaseInEveryFileThatDeclaresThem() throws Exception {
    // Spec: README.md > Environment configuration (names: upper case, digits, '_')
    // Given/When/Then: environment file
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  crm:\n    engine: postgresql\n"
            + "    jdbcUrl: x\n    username: u\n");
    assertThat(fx.prepare().err()).contains("Invalid database alias 'crm'");
    // case file
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  CRM:\n    engine: postgresql\n"
            + "    jdbcUrl: x\n    username: u\n");
    fx.writeCase("version: 1\ndatabases:\n  - alias: crm\n");
    assertThat(fx.capture().err()).contains("Invalid database alias 'crm'");
  }

  @Test
  void duplicateAliasesInTheEnvironmentFileAreRejected() {
    // Spec: README.md > Environment configuration
    // Given
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n"
            + "  CRM:\n    engine: postgresql\n    jdbcUrl: x\n    username: u\n"
            + "  CRM:\n    engine: postgresql\n    jdbcUrl: x\n    username: u\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
  }

  @Test
  void aDatabaseCanBeDefinedOnlyByEnvironmentVariablesWithoutAnEnvironmentFile() throws Exception {
    // Spec: README.md > Environment configuration (IDB_<ENV>_<ALIAS>_ENGINE/URL/USER)
    // Given: no environment file at all
    java.nio.file.Files.delete(fx.configDir.resolve("dev.yml"));
    java.util.Map<String, String> env =
        java.util.Map.of(
            "IDB_DEV_CRM_PASSWORD",
            Fixture.PASSWORD,
            "IDB_DEV_CRM_ENGINE",
            "postgresql",
            "IDB_DEV_CRM_URL",
            fx.url,
            "IDB_DEV_CRM_USER",
            "sa");
    // When
    CliRun run = CliRun.prepare(env, fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
  }

  @Test
  void environmentVariablesOverrideTheEnvironmentFile() {
    // Spec: README.md > Environment configuration (variables win over the file)
    // Given: the file has a wrong user, the variable the right one
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  CRM:\n    engine: postgresql\n"
            + "    jdbcUrl: \""
            + fx.url
            + "\"\n    username: wrong\n");
    java.util.Map<String, String> env =
        java.util.Map.of("IDB_DEV_CRM_PASSWORD", Fixture.PASSWORD, "IDB_DEV_CRM_USER", "sa");
    // When
    CliRun run = CliRun.prepare(env, fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
  }

  @Test
  void aMissingFileWithIncompleteVariablesNamesTheMissingVariable() throws Exception {
    // Spec: README.md > Environment configuration
    // Given
    java.nio.file.Files.delete(fx.configDir.resolve("dev.yml"));
    java.util.Map<String, String> env =
        java.util.Map.of("IDB_DEV_CRM_ENGINE", "postgresql", "IDB_DEV_CRM_USER", "sa");
    // When
    CliRun run = CliRun.prepare(env, fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("IDB_DEV_CRM_URL");
  }
}

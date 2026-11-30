package cl.etimo.initiumdb.integration.oracle;

import static org.assertj.core.api.Assertions.assertThat;

import cl.etimo.initiumdb.integration.EngineScenario;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.oracle.OracleContainer;

/**
 * Contract: README.md > "SQL identifiers and quoting", against a disposable Oracle. Object names
 * are written as in the data dictionary; SQL follows Oracle's own case and quoting.
 */
@Tag("oracle_integration")
class OracleRoundTripTest {

  private static final OracleContainer ORACLE =
      new OracleContainer("gvenzl/oracle-free:23-slim-faststart")
          // The image takes about two minutes to open its database on a laptop; the default is 60
          // s.
          .withStartupTimeout(Duration.ofMinutes(6));

  /**
   * The schema and {@code Customer} are quoted with mixed case; {@code ACCOUNT} is unquoted (upper
   * case).
   */
  private static final String QUERIES =
      "schema: CrmOwner\n"
          + "tables:\n"
          + "  - name: Customer\n"
          + "    sql: SELECT \"Id\", \"FullName\" FROM \"Customer\" ORDER BY \"Id\"\n"
          + "  - name: ACCOUNT\n"
          + "    sql: select * from account order by account_id\n";

  @TempDir Path root;

  @BeforeAll
  static void startDatabase() throws SQLException {
    ORACLE.start();
    execute(
        "CREATE USER \"CrmOwner\" IDENTIFIED BY \"Owner#12345\" QUOTA UNLIMITED ON USERS",
        "CREATE TABLE \"CrmOwner\".\"Customer\" (\"Id\" NUMBER PRIMARY KEY,"
            + " \"FullName\" VARCHAR2(50))",
        "CREATE TABLE \"CrmOwner\".account (account_id NUMBER PRIMARY KEY, balance NUMBER)");
  }

  @AfterAll
  static void stopDatabase() {
    ORACLE.stop();
  }

  /** The disposable instance's {@code system} account owns the schema and runs InitiumDb. */
  private static Connection connection() throws SQLException {
    return DriverManager.getConnection(ORACLE.getJdbcUrl(), "system", ORACLE.getPassword());
  }

  private static void execute(String... statements) throws SQLException {
    try (Connection c = connection();
        Statement s = c.createStatement()) {
      for (String statement : statements) {
        s.execute(statement);
      }
    }
  }

  private static String scalar(String query) throws SQLException {
    try (Connection c = connection();
        Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(query)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private EngineScenario scenario(String queries) throws Exception {
    return new EngineScenario(
        root, "oracle", ORACLE.getJdbcUrl(), "system", ORACLE.getPassword(), queries);
  }

  @Test
  void capturedRowsRestoreAfterTheyAreDeleted() throws Exception {
    // Spec: README.md > "SQL identifiers and quoting"
    // Given
    execute(
        "DELETE FROM \"CrmOwner\".account",
        "DELETE FROM \"CrmOwner\".\"Customer\"",
        "INSERT INTO \"CrmOwner\".\"Customer\" VALUES (1, 'Ana')",
        "INSERT INTO \"CrmOwner\".\"Customer\" VALUES (2, 'Beto')",
        "INSERT INTO \"CrmOwner\".account VALUES (10, 500)");
    EngineScenario scenario = scenario(QUERIES);

    // When
    EngineScenario.Result captured = scenario.capture();
    execute("DELETE FROM \"CrmOwner\".account", "DELETE FROM \"CrmOwner\".\"Customer\"");
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(scenario.readDataset()).contains("<Customer").contains("FullName=\"Ana\"");
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(scalar("SELECT \"FullName\" FROM \"CrmOwner\".\"Customer\" WHERE \"Id\" = 2"))
        .isEqualTo("Beto");
    assertThat(scalar("SELECT balance FROM \"CrmOwner\".account WHERE account_id = 10"))
        .isEqualTo("500");
  }

  @Test
  void prepareUpdatesExistingRowsAndInsertsMissingOnesWithBatchedMerge() throws Exception {
    // Spec: README.md > idb-prepare (Oracle applies the dataset with MERGE in batches)
    // Given: row 1 exists with other values; the dataset has rows 1 and 3, and row 3 has no balance
    execute(
        "DELETE FROM \"CrmOwner\".account",
        "DELETE FROM \"CrmOwner\".\"Customer\"",
        "INSERT INTO \"CrmOwner\".\"Customer\" VALUES (1, 'Old')",
        "INSERT INTO \"CrmOwner\".\"Customer\" VALUES (9, 'Untouched')");
    EngineScenario scenario = scenario(QUERIES);
    java.nio.file.Files.writeString(
        scenario.dataset(),
        "<dataset><Customer Id=\"1\" FullName=\"New\"/><Customer Id=\"3\" FullName=\"Cy\"/>"
            + "<ACCOUNT ACCOUNT_ID=\"10\"/></dataset>");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out()).contains("(optimized)");
    assertThat(scalar("SELECT \"FullName\" FROM \"CrmOwner\".\"Customer\" WHERE \"Id\" = 1"))
        .isEqualTo("New");
    assertThat(scalar("SELECT \"FullName\" FROM \"CrmOwner\".\"Customer\" WHERE \"Id\" = 3"))
        .isEqualTo("Cy");
    assertThat(scalar("SELECT \"FullName\" FROM \"CrmOwner\".\"Customer\" WHERE \"Id\" = 9"))
        .isEqualTo("Untouched");
    assertThat(scalar("SELECT balance FROM \"CrmOwner\".account WHERE account_id = 10")).isNull();
  }

  @Test
  void namesThatAreNotXmlNamesRoundTripOnBothApplyPaths() throws Exception {
    // Spec: README.md > "SQL identifiers and quoting" (names that are not XML names are encoded)
    // Given: a table and a column with spaces, captured once
    execute(
        "CREATE TABLE IF NOT EXISTS \"CrmOwner\".\"Order Line\" (\"Line Id\" NUMBER PRIMARY KEY,"
            + " \"Full Name\" VARCHAR2(50))",
        "DELETE FROM \"CrmOwner\".\"Order Line\"",
        "INSERT INTO \"CrmOwner\".\"Order Line\" VALUES (1, 'Ana Pérez')");
    EngineScenario scenario = scenario("schema: CrmOwner\ntables:\n  - name: Order Line\n");
    EngineScenario.Result captured = scenario.capture();
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(scenario.readDataset())
        .contains(
            "idb-encoded=\"Order_x0020_Line Order_x0020_Line/Line_x0020_Id Order_x0020_Line/Full_x0020_Name\"")
        .contains("<Order_x0020_Line ")
        .contains("Full_x0020_Name=\"Ana Pérez\"");

    for (String refresh : new String[] {"optimized", "dbunit"}) {
      execute("DELETE FROM \"CrmOwner\".\"Order Line\"");
      // When
      EngineScenario.Result prepared = scenario.prepare(refresh);
      // Then
      assertThat(prepared.exitCode()).as(refresh + ": " + prepared.err()).isZero();
      assertThat(prepared.out()).contains("Order Line: 1 row(s)");
      assertThat(
              scalar("SELECT \"Full Name\" FROM \"CrmOwner\".\"Order Line\" WHERE \"Line Id\" = 1"))
          .as(refresh)
          .isEqualTo("Ana Pérez");
    }
  }

  @Test
  void aSchemaWrittenWithTheWrongCaseIsRejected() throws Exception {
    // Spec: README.md > "SQL identifiers and quoting" (object names are never case-folded)
    // Given
    EngineScenario scenario = scenario(QUERIES.replace("schema: CrmOwner", "schema: CRMOWNER"));

    // When
    EngineScenario.Result captured = scenario.capture();

    // Then
    assertThat(captured.exitCode()).isEqualTo(1);
    assertThat(scenario.dataset()).doesNotExist();
  }
}

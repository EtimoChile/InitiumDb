package cl.etimo.initiumdb.integration.oracle;

import static org.assertj.core.api.Assertions.assertThat;

import cl.etimo.initiumdb.integration.EngineScenario;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.oracle.OracleContainer;

/**
 * Contract: README.md > "Tables of other schemas" and DEC-029, against a disposable Oracle. The
 * case connects as {@code APP}, which owns some tables and reaches those of {@code AUD} through
 * private and public synonyms and grants; the queries file names no schema. The deletes of a table
 * wait for the tables of the case that reference it with a constraint enabled after the pre hook.
 */
@Tag("oracle_integration")
class OracleOtherSchemaTest {

  private static final OracleContainer ORACLE =
      new OracleContainer("gvenzl/oracle-free:23-slim-faststart")
          .withStartupTimeout(Duration.ofMinutes(6));

  private static final String PASSWORD = "App#12345";

  @TempDir Path root;

  @BeforeAll
  static void startDatabase() throws SQLException {
    ORACLE.start();
    execute(
        "CREATE USER APP IDENTIFIED BY \"" + PASSWORD + "\" QUOTA UNLIMITED ON USERS",
        "GRANT CREATE SESSION TO APP",
        "CREATE USER AUD IDENTIFIED BY \"Aud#12345\" QUOTA UNLIMITED ON USERS",
        "CREATE TABLE APP.PARENT (ID NUMBER(10) PRIMARY KEY, NAME VARCHAR2(20))",
        "GRANT REFERENCES ON APP.PARENT TO AUD",
        "CREATE TABLE AUD.LOG_ENTRY (ID NUMBER(10) PRIMARY KEY, MSG VARCHAR2(20))",
        "CREATE TABLE AUD.JOURNAL (ID NUMBER(10) PRIMARY KEY, MSG VARCHAR2(20))",
        "CREATE TABLE AUD.NOTE_T (ID NUMBER(10) PRIMARY KEY, PARENT_ID NUMBER(10),"
            + " CONSTRAINT NOTE_PARENT_FK FOREIGN KEY (PARENT_ID) REFERENCES APP.PARENT (ID))",
        "GRANT SELECT, INSERT, UPDATE, DELETE ON AUD.LOG_ENTRY TO APP",
        "GRANT SELECT, INSERT, UPDATE, DELETE ON AUD.JOURNAL TO APP",
        "GRANT SELECT, INSERT, UPDATE, DELETE, ALTER ON AUD.NOTE_T TO APP",
        // a private synonym of the same name, a public one, and a private one renaming the table
        "CREATE SYNONYM APP.LOG_ENTRY FOR AUD.LOG_ENTRY",
        "CREATE PUBLIC SYNONYM JOURNAL FOR AUD.JOURNAL",
        "CREATE SYNONYM APP.NOTE FOR AUD.NOTE_T",
        // the same name in both schemas, with different columns
        "CREATE TABLE APP.DUP (ID NUMBER(10) PRIMARY KEY, A VARCHAR2(20))",
        "CREATE TABLE AUD.DUP (ID NUMBER(10) PRIMARY KEY, B VARCHAR2(20))",
        "GRANT SELECT, INSERT, UPDATE, DELETE ON AUD.DUP TO APP");
  }

  @AfterAll
  static void stopDatabase() {
    ORACLE.stop();
  }

  @BeforeEach
  void emptyTables() throws SQLException {
    execute(
        "ALTER TABLE AUD.NOTE_T ENABLE NOVALIDATE CONSTRAINT NOTE_PARENT_FK",
        "DELETE FROM AUD.LOG_ENTRY",
        "DELETE FROM AUD.JOURNAL",
        "DELETE FROM AUD.NOTE_T",
        "DELETE FROM APP.PARENT",
        "DELETE FROM APP.DUP",
        "DELETE FROM AUD.DUP");
  }

  /** The disposable instance's {@code system} account sets up and checks the data. */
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

  /** A case that connects as {@code APP} and names no schema. */
  private EngineScenario scenario(String queries, String dataset) throws Exception {
    EngineScenario scenario =
        new EngineScenario(
            root, "oracle", ORACLE.getJdbcUrl(), "APP", PASSWORD, "tables:\n" + queries);
    if (dataset != null) {
      Files.writeString(
          scenario.dataset(), "<dataset>\n" + dataset + "</dataset>\n", StandardCharsets.UTF_8);
    }
    return scenario;
  }

  private static String rows(String table) throws SQLException {
    return scalar("SELECT LISTAGG(ID || '=' || MSG, ',') WITHIN GROUP (ORDER BY ID) FROM " + table);
  }

  @Test
  void aTableReachedThroughAPrivateSynonymIsCapturedAndPrepared() throws Exception {
    // Spec: README.md > Tables of other schemas (synonyms) and DEC-029
    // Given
    execute(
        "INSERT INTO AUD.LOG_ENTRY VALUES (1, 'a')", "INSERT INTO AUD.LOG_ENTRY VALUES (2, 'b')");
    EngineScenario scenario = scenario("  - name: LOG_ENTRY\n    delete: true\n", null);
    EngineScenario.Result captured = scenario.capture();
    execute(
        "UPDATE AUD.LOG_ENTRY SET MSG = 'changed' WHERE ID = 1",
        "INSERT INTO AUD.LOG_ENTRY VALUES (3, 'x')");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(scenario.readDataset()).contains("<LOG_ENTRY ID=\"1\" MSG=\"a\"/>");
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("LOG_ENTRY: merged by key ID: 1 unchanged, 1 updated, 0 inserted, 1 deleted");
    assertThat(rows("AUD.LOG_ENTRY")).isEqualTo("1=a,2=b");
  }

  @Test
  void aTableReachedThroughAPublicSynonymIsCapturedAndPrepared() throws Exception {
    // Spec: README.md > Tables of other schemas (synonyms) and DEC-029
    // Given
    execute("INSERT INTO AUD.JOURNAL VALUES (1, 'a')");
    EngineScenario scenario = scenario("  - name: JOURNAL\n    delete: true\n", null);
    EngineScenario.Result captured = scenario.capture();
    execute("INSERT INTO AUD.JOURNAL VALUES (2, 'x')");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("JOURNAL: merged by key ID: 1 unchanged, 0 updated, 0 inserted, 1 deleted");
    assertThat(rows("AUD.JOURNAL")).isEqualTo("1=a");
  }

  @Test
  void aChildReachedThroughASynonymDefersTheDeletesOfItsParent() throws Exception {
    // Spec: DEC-029 (a reference from a table of the case in another schema defers the deletes)
    // Given: the child, named by a synonym of another name, moves its reference from the
    // parent's extra row to the row the dataset keeps
    execute(
        "INSERT INTO APP.PARENT VALUES (1, 'kept')",
        "INSERT INTO APP.PARENT VALUES (2, 'gone')",
        "INSERT INTO AUD.NOTE_T VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: PARENT\n    delete: true\n  - name: NOTE\n    delete: true\n",
            "<PARENT ID=\"1\" NAME=\"kept\"/>\n<NOTE ID=\"20\" PARENT_ID=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the parent row goes after the child no longer references it
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    String out = prepared.out();
    assertThat(out)
        .contains("PARENT: merged by key ID: 1 unchanged, 0 updated, 0 inserted, 1 to delete");
    assertThat(out.indexOf("NOTE: merged by key ID: 0 unchanged, 1 updated, 0 inserted, 0 deleted"))
        .isNotNegative()
        .isLessThan(out.indexOf("PARENT: 1 deleted"));
    assertThat(scalar("SELECT LISTAGG(ID, ',') FROM APP.PARENT")).isEqualTo("1");
    assertThat(scalar("SELECT PARENT_ID FROM AUD.NOTE_T")).isEqualTo("1");
  }

  @Test
  void aPreHookThatDisablesTheReferenceLetsTheRowsOfTheParentGoInTheirOwnPass() throws Exception {
    // Spec: DEC-029 (the state of a constraint is read after the pre hook)
    // Given: the pre hook disables the constraint of the child
    execute(
        "INSERT INTO APP.PARENT VALUES (1, 'kept')",
        "INSERT INTO APP.PARENT VALUES (2, 'gone')",
        "INSERT INTO AUD.NOTE_T VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: PARENT\n    delete: true\n  - name: NOTE\n    delete: true\n",
            "<PARENT ID=\"1\" NAME=\"kept\"/>\n<NOTE ID=\"20\" PARENT_ID=\"1\"/>\n");
    scenario.writeHook("pre", "ALTER TABLE AUD.NOTE_T DISABLE CONSTRAINT NOTE_PARENT_FK;\n");
    scenario.writeHook("post", "ALTER TABLE AUD.NOTE_T ENABLE CONSTRAINT NOTE_PARENT_FK;\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: nothing waits for the child, and the post hook validates the constraint again
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("PARENT: merged by key ID: 1 unchanged, 0 updated, 0 inserted, 1 deleted")
        .doesNotContain("to delete");
    assertThat(scalar("SELECT LISTAGG(ID, ',') FROM APP.PARENT")).isEqualTo("1");
    assertThat(
            scalar("SELECT STATUS FROM ALL_CONSTRAINTS WHERE CONSTRAINT_NAME = 'NOTE_PARENT_FK'"))
        .isEqualTo("ENABLED");
  }

  @Test
  void aPreHookThatChangesTheCurrentSchemaIsFollowedWhenReadingTheTarget() throws Exception {
    // Spec: DEC-027 (the target is read from the table the merge writes) and DEC-029
    // Given: DUP in both schemas, and a pre hook that makes AUD the current schema
    execute(
        "INSERT INTO APP.DUP VALUES (1, 'app')",
        "INSERT INTO AUD.DUP VALUES (1, 'aud')",
        "INSERT INTO AUD.DUP VALUES (2, 'extra')");
    EngineScenario scenario =
        scenario("  - name: DUP\n    delete: true\n", "<DUP ID=\"1\" B=\"new\"/>\n");
    scenario.writeHook("pre", "ALTER SESSION SET CURRENT_SCHEMA = AUD;\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: only AUD.DUP is read and written
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("DUP: merged by key ID: 0 unchanged, 1 updated, 0 inserted, 1 deleted");
    assertThat(scalar("SELECT LISTAGG(ID || '=' || B, ',') FROM AUD.DUP")).isEqualTo("1=new");
    assertThat(scalar("SELECT LISTAGG(ID || '=' || A, ',') FROM APP.DUP")).isEqualTo("1=app");
  }

  @Test
  void captureRejectsANameThatReachesNoTable() throws Exception {
    // Spec: README.md > Tables of other schemas (a name must reach a table)
    // Given: neither APP nor a synonym holds the name
    EngineScenario scenario = scenario("  - name: MISSING\n", null);

    // When
    EngineScenario.Result captured = scenario.capture();

    // Then
    assertThat(captured.exitCode()).isEqualTo(1);
    assertThat(captured.err()).contains("Table 'MISSING' not found").contains("synonym");
  }
}

package cl.etimo.initiumdb.integration.postgresql;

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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Contract: README.md > "Tables of other schemas" and DEC-029, against a disposable PostgreSQL. The
 * environment's URL sets a {@code search_path} of two schemas and the queries file names no schema:
 * a case table is the one unqualified SQL reaches, and the deletes of a table wait for the tables
 * of the case that reference it with a foreign key enforced after the pre hook.
 */
@Tag("postgresql_integration")
class PostgresqlOtherSchemaTest {

  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17-alpine").withCommand("postgres", "-c", "fsync=off");

  @TempDir Path root;

  @BeforeAll
  static void startDatabase() throws SQLException {
    POSTGRES.start();
    execute(
        "CREATE SCHEMA app",
        "CREATE SCHEMA audit",
        "CREATE TABLE audit.log (id INT PRIMARY KEY, msg VARCHAR(20))",
        "CREATE TABLE app.parent (id INT PRIMARY KEY, name VARCHAR(20))",
        "CREATE TABLE audit.note (id INT PRIMARY KEY, parent_id INT REFERENCES app.parent (id))",
        // the same name in both schemas, with different columns
        "CREATE TABLE app.dup (id INT PRIMARY KEY, a VARCHAR(20))",
        "CREATE TABLE audit.dup (id INT PRIMARY KEY, b VARCHAR(20))",
        // a partitioned child, whose partition the case names
        "CREATE TABLE audit.pnote (id INT, parent_id INT REFERENCES app.parent (id))"
            + " PARTITION BY RANGE (id)",
        "CREATE TABLE audit.pnote_low PARTITION OF audit.pnote FOR VALUES FROM (0) TO (1000)",
        "ALTER TABLE audit.pnote_low ADD PRIMARY KEY (id)",
        // a partitioned parent, whose partition the case names
        "CREATE TABLE app.pparent (id INT PRIMARY KEY) PARTITION BY RANGE (id)",
        "CREATE TABLE app.pparent_low PARTITION OF app.pparent FOR VALUES FROM (0) TO (1000)",
        "CREATE TABLE audit.pchild (id INT PRIMARY KEY, pparent_id INT REFERENCES app.pparent (id))");
  }

  @AfterAll
  static void stopDatabase() {
    POSTGRES.stop();
  }

  @BeforeEach
  void emptyTables() throws SQLException {
    execute(
        "ALTER TABLE app.parent ENABLE TRIGGER ALL",
        "DELETE FROM audit.log",
        "DELETE FROM audit.note",
        "DELETE FROM audit.pnote",
        "DELETE FROM app.parent",
        "DELETE FROM app.dup",
        "DELETE FROM audit.dup",
        "DELETE FROM audit.pchild",
        "DELETE FROM app.pparent");
  }

  private static Connection connection() throws SQLException {
    return DriverManager.getConnection(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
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

  /** A case whose environment reaches {@code app} and then {@code audit} without qualifying. */
  private EngineScenario scenario(String queries, String dataset) throws Exception {
    String url = POSTGRES.getJdbcUrl();
    url += (url.contains("?") ? "&" : "?") + "currentSchema=app,audit";
    EngineScenario scenario =
        new EngineScenario(
            root,
            "postgresql",
            url,
            POSTGRES.getUsername(),
            POSTGRES.getPassword(),
            "tables:\n" + queries);
    if (dataset != null) {
      Files.writeString(
          scenario.dataset(), "<dataset>\n" + dataset + "</dataset>\n", StandardCharsets.UTF_8);
    }
    return scenario;
  }

  @Test
  void aTableOfALaterSchemaOfTheSearchPathIsCapturedAndPrepared() throws Exception {
    // Spec: README.md > Tables of other schemas (search_path) and DEC-029
    // Given: a table only the second schema of the search_path holds
    execute("INSERT INTO audit.log VALUES (1, 'a'), (2, 'b')");
    EngineScenario scenario = scenario("  - name: log\n    delete: true\n", null);
    EngineScenario.Result captured = scenario.capture();
    execute(
        "UPDATE audit.log SET msg = 'changed' WHERE id = 1",
        "INSERT INTO audit.log VALUES (3, 'x')");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(scenario.readDataset()).contains("<log id=\"1\" msg=\"a\"/>");
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("log: merged by key id: 1 unchanged, 1 updated, 0 inserted, 1 deleted");
    assertThat(scalar("SELECT string_agg(id || '=' || msg, ',' ORDER BY id) FROM audit.log"))
        .isEqualTo("1=a,2=b");
  }

  @Test
  void theFirstSchemaOfTheSearchPathWinsForATableOfTheSameName() throws Exception {
    // Spec: README.md > Tables of other schemas (the first schema wins) and DEC-029
    // Given: dup in both schemas, each with its own columns
    execute("INSERT INTO app.dup VALUES (1, 'app')", "INSERT INTO audit.dup VALUES (1, 'audit')");
    EngineScenario scenario = scenario("  - name: dup\n    delete: true\n", null);
    EngineScenario.Result captured = scenario.capture();
    execute("UPDATE app.dup SET a = 'changed'");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: only the table of the first schema is read and written
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(scenario.readDataset()).contains("<dup id=\"1\" a=\"app\"/>").doesNotContain("b=");
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(scalar("SELECT a FROM app.dup")).isEqualTo("app");
    assertThat(scalar("SELECT b FROM audit.dup")).isEqualTo("audit");
  }

  @Test
  void aChildInAnotherSchemaDefersTheDeletesOfItsParent() throws Exception {
    // Spec: DEC-029 (a reference from a table of the case in another schema defers the deletes)
    // Given: the child moves its reference from the parent's extra row to the row the dataset keeps
    execute(
        "INSERT INTO app.parent VALUES (1, 'kept'), (2, 'gone')",
        "INSERT INTO audit.note VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: parent\n    delete: true\n  - name: note\n    delete: true\n",
            "<parent id=\"1\" name=\"kept\"/>\n<note id=\"20\" parent_id=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the parent row goes after the child no longer references it
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    String out = prepared.out();
    assertThat(out)
        .contains("parent: merged by key id: 1 unchanged, 0 updated, 0 inserted, 1 to delete");
    assertThat(out.indexOf("note: merged by key id: 0 unchanged, 1 updated, 0 inserted, 0 deleted"))
        .isNotNegative()
        .isLessThan(out.indexOf("parent: 1 deleted"));
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM app.parent")).isEqualTo("1");
    assertThat(scalar("SELECT parent_id::text FROM audit.note")).isEqualTo("1");
  }

  @Test
  void aPreHookThatDisablesTheTriggersOfTheParentLetsItsRowsGoInTheirOwnPass() throws Exception {
    // Spec: DEC-029 (the state of a foreign key is read after the pre hook)
    // Given: the pre hook disables the triggers that enforce the reference from note
    execute(
        "INSERT INTO app.parent VALUES (1, 'kept'), (2, 'gone')",
        "INSERT INTO audit.note VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: parent\n    delete: true\n  - name: note\n    delete: true\n",
            "<parent id=\"1\" name=\"kept\"/>\n<note id=\"20\" parent_id=\"1\"/>\n");
    scenario.writeHook("pre", "ALTER TABLE app.parent DISABLE TRIGGER ALL;\n");
    scenario.writeHook("post", "ALTER TABLE app.parent ENABLE TRIGGER ALL;\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: nothing waits for the child
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("parent: merged by key id: 1 unchanged, 0 updated, 0 inserted, 1 deleted")
        .doesNotContain("to delete");
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM app.parent")).isEqualTo("1");
    assertThat(scalar("SELECT parent_id::text FROM audit.note")).isEqualTo("1");
  }

  @Test
  void aPreHookThatSetsTheReplicaRoleLetsTheRowsOfTheParentGoInTheirOwnPass() throws Exception {
    // Spec: DEC-029 (a reference whose triggers do not fire in the session is not enforced)
    // Given
    execute(
        "INSERT INTO app.parent VALUES (1, 'kept'), (2, 'gone')",
        "INSERT INTO audit.note VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: parent\n    delete: true\n  - name: note\n    delete: true\n",
            "<parent id=\"1\" name=\"kept\"/>\n<note id=\"20\" parent_id=\"1\"/>\n");
    scenario.writeHook("pre", "SET session_replication_role = replica;\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("parent: merged by key id: 1 unchanged, 0 updated, 0 inserted, 1 deleted")
        .doesNotContain("to delete");
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM app.parent")).isEqualTo("1");
  }

  @Test
  void aPartitionOfAChildDefersTheDeletesOfItsParent() throws Exception {
    // Spec: DEC-029 (a reference is matched against the table the case names, a partition included)
    // Given: the case names a partition of the partitioned child, which moves its reference
    execute(
        "INSERT INTO app.parent VALUES (1, 'kept'), (2, 'gone')",
        "INSERT INTO audit.pnote VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: parent\n    delete: true\n  - name: pnote_low\n    delete: true\n",
            "<parent id=\"1\" name=\"kept\"/>\n<pnote_low id=\"20\" parent_id=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("parent: merged by key id: 1 unchanged, 0 updated, 0 inserted, 1 to delete")
        .contains("parent: 1 deleted");
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM app.parent")).isEqualTo("1");
    assertThat(scalar("SELECT parent_id::text FROM audit.pnote")).isEqualTo("1");
  }

  @Test
  void aPartitionOfAParentWaitsForAChildOfThePartitionedTable() throws Exception {
    // Spec: DEC-029 (a reference to a partitioned table holds back the deletes of its partitions)
    // Given: the case names a partition of the partitioned parent
    execute("INSERT INTO app.pparent VALUES (1), (2)", "INSERT INTO audit.pchild VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: pparent_low\n    delete: true\n  - name: pchild\n    delete: true\n",
            "<pparent_low id=\"1\"/>\n<pchild id=\"20\" pparent_id=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("pparent_low: merged by key id: 1 unchanged, 0 updated, 0 inserted, 1 to delete")
        .contains("pparent_low: 1 deleted");
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM app.pparent")).isEqualTo("1");
  }

  @Test
  void aPreHookThatChangesTheSearchPathIsFollowedWhenReadingTheTarget() throws Exception {
    // Spec: DEC-027 (the target is read from the table the merge writes) and DEC-029
    // Given: dup in both schemas, and a pre hook that puts audit first in the search_path
    execute(
        "INSERT INTO app.dup VALUES (1, 'app')",
        "INSERT INTO audit.dup VALUES (1, 'audit'), (2, 'extra')");
    EngineScenario scenario =
        scenario("  - name: dup\n    delete: true\n", "<dup id=\"1\" b=\"new\"/>\n");
    scenario.writeHook("pre", "SET search_path TO audit, app;\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: only audit.dup is read and written
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("dup: merged by key id: 0 unchanged, 1 updated, 0 inserted, 1 deleted");
    assertThat(scalar("SELECT string_agg(id || '=' || b, ',') FROM audit.dup")).isEqualTo("1=new");
    assertThat(scalar("SELECT string_agg(id || '=' || a, ',') FROM app.dup")).isEqualTo("1=app");
  }

  @Test
  void captureRejectsANameThatReachesNoTable() throws Exception {
    // Spec: README.md > Tables of other schemas (a name must reach a table)
    // Given: no schema of the search_path holds the table
    EngineScenario scenario = scenario("  - name: missing\n", null);

    // When
    EngineScenario.Result captured = scenario.capture();

    // Then
    assertThat(captured.exitCode()).isEqualTo(1);
    assertThat(captured.err()).contains("Table 'missing' not found").contains("search_path");
  }
}

package cl.etimo.initiumdb.integration.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import cl.etimo.initiumdb.db.KeyOrder;
import cl.etimo.initiumdb.db.postgresql.PostgresqlEngine;
import cl.etimo.initiumdb.integration.EngineScenario;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.datatype.DataType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Contract: README.md > "Capture queries" ({@code where}, {@code key}, {@code delete}) and DEC-027,
 * against a disposable PostgreSQL. A table with {@code key} or {@code delete} is merged in Java:
 * the database returns the scope in the binary order of the key, which must agree with the order
 * InitiumDb gives the dataset rows; rows identical to the dataset are not written.
 */
@Tag("postgresql_integration")
class PostgresqlKeyedMergeTest {

  /** Logs every statement, so that a test can see the text the database received. */
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17-alpine")
          .withCommand("postgres", "-c", "fsync=off", "-c", "log_statement=all");

  @TempDir Path root;

  @BeforeAll
  static void startDatabase() throws SQLException {
    POSTGRES.start();
    execute(
        "CREATE SCHEMA km",
        "CREATE TABLE km.audit (seq INT, msg VARCHAR(20))",
        "CREATE TABLE km.parent (id INT PRIMARY KEY, name VARCHAR(20))",
        "CREATE TABLE km.child (id INT PRIMARY KEY, parent_id INT REFERENCES km.parent (id))",
        "CREATE TABLE km.owner (id INT PRIMARY KEY, name VARCHAR(20))",
        "CREATE TABLE km.item (id INT PRIMARY KEY, owner_id INT REFERENCES km.owner (id)"
            + " ON DELETE CASCADE)",
        "CREATE TABLE km.cword (w VARCHAR(20) COLLATE \"C\", note INT)",
        // a parent and a table that inherits it number their rows each on its own
        "CREATE TABLE km.part (k INT, v VARCHAR(20))",
        "CREATE TABLE km.part_child () INHERITS (km.part)",
        // a chain of three tables, none deleting in cascade
        "CREATE TABLE km.root (id INT PRIMARY KEY)",
        "CREATE TABLE km.hub (id INT PRIMARY KEY)",
        "CREATE TABLE km.twice (a INT, b INT GENERATED ALWAYS AS (a * 2) STORED)",
        "CREATE TABLE km.\"hub line\" (id INT PRIMARY KEY, hub_id INT REFERENCES km.hub (id))",
        "CREATE TABLE km.node (id INT PRIMARY KEY, parent_id INT REFERENCES km.node (id))",
        "CREATE TABLE km.mid (id INT PRIMARY KEY, root_id INT REFERENCES km.root (id))",
        "CREATE TABLE km.leaf (id INT PRIMARY KEY, mid_id INT REFERENCES km.mid (id))",
        "CREATE TABLE km.ticket (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,"
            + " title VARCHAR(20))",
        // one table per kind of key, none with a primary key
        "CREATE TABLE km.word (w VARCHAR(20), note INT)",
        "CREATE TABLE km.code (c CHAR(5), note INT)",
        "CREATE TABLE km.amount (n NUMERIC, note INT)",
        "CREATE TABLE km.ident (u UUID, note INT)",
        "CREATE TABLE km.stamp (t TIMESTAMP, d DATE, note INT)",
        "CREATE TABLE km.reading (v DOUBLE PRECISION, at TIMESTAMPTZ)",
        "CREATE TABLE km.hinted (id INT PRIMARY KEY, grp INT, note VARCHAR(20))",
        "CREATE TABLE km.grouped (id INT PRIMARY KEY, grp INT, note VARCHAR(20))",
        "CREATE TABLE km.tagged (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, grp INT,"
            + " note VARCHAR(20))",
        "CREATE TABLE km.measure (id INT PRIMARY KEY, v NUMERIC)");
  }

  @AfterAll
  static void stopDatabase() {
    POSTGRES.stop();
  }

  @BeforeEach
  void emptyTables() throws SQLException {
    execute(
        "DELETE FROM km.audit",
        "DELETE FROM km.child",
        "DELETE FROM km.parent",
        "DELETE FROM km.item",
        "DELETE FROM km.owner",
        "DELETE FROM km.ticket",
        "DELETE FROM km.word",
        "DELETE FROM km.cword",
        "DELETE FROM km.part",
        "DELETE FROM km.leaf",
        "DELETE FROM km.mid",
        "DELETE FROM km.root",
        "DELETE FROM km.node",
        "DELETE FROM km.\"hub line\"",
        "DELETE FROM km.hub",
        "DELETE FROM km.twice",
        "DELETE FROM km.code",
        "DELETE FROM km.amount",
        "DELETE FROM km.ident",
        "DELETE FROM km.stamp",
        "DELETE FROM km.hinted",
        "DELETE FROM km.grouped",
        "DELETE FROM km.tagged",
        "DELETE FROM km.measure");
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

  /** The rows of {@code km.audit}, sorted, as {@code seq=msg} pairs. */
  private static String audit() throws SQLException {
    return scalar("SELECT string_agg(seq || '=' || msg, ',' ORDER BY seq, msg) FROM km.audit");
  }

  private EngineScenario scenario(String queries, String dataset) throws Exception {
    EngineScenario scenario =
        new EngineScenario(
            root,
            "postgresql",
            POSTGRES.getJdbcUrl(),
            POSTGRES.getUsername(),
            POSTGRES.getPassword(),
            "schema: km\ntables:\n" + queries);
    if (dataset != null) {
      Files.writeString(
          scenario.dataset(), "<dataset>\n" + dataset + "</dataset>\n", StandardCharsets.UTF_8);
    }
    return scenario;
  }

  @Test
  void aTableWithoutPrimaryKeyIsMergedByItsKeyWithinTheWhereScope() throws Exception {
    // Spec: README.md > Capture queries (key, delete) and DEC-027
    // Given: the target has one duplicate too many, a changed row, an extra row and a row outside
    // the scope; the dataset holds a duplicate pair
    execute(
        "INSERT INTO km.audit VALUES (1, 'a'), (1, 'a'), (1, 'a'), (2, 'old'), (4, 'gone'),"
            + " (200, 'outside')");
    EngineScenario scenario =
        scenario(
            "  - name: audit\n    where: seq < 100\n    key: seq\n    delete: true\n",
            "<audit seq=\"1\" msg=\"a\"/>\n<audit seq=\"1\" msg=\"a\"/>\n"
                + "<audit seq=\"2\" msg=\"b\"/>\n<audit seq=\"3\" msg=\"c\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();
    EngineScenario.Result again = scenario.prepare();

    // Then: no table of the case references audit, so its extra rows go in the same pass
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("merged by key: audit")
        .contains("audit: merged by key seq: 2 unchanged, 1 updated, 1 inserted, 2 deleted");
    assertThat(audit()).isEqualTo("1=a,1=a,2=b,3=c,200=outside");
    assertThat(again.out())
        .contains("audit: merged by key seq: 4 unchanged, 0 updated, 0 inserted, 0 deleted");
  }

  @Test
  void aDatasetWhoseRowsAreNotInKeyOrderIsRejectedNamingTheRow() throws Exception {
    // Spec: DEC-027 (the dataset is read as a stream, in the order idb-capture writes it)
    // Given
    EngineScenario scenario =
        scenario(
            "  - name: audit\n    key: seq\n",
            "<audit seq=\"1\" msg=\"a\"/>\n<audit seq=\"3\" msg=\"c\"/>\n"
                + "<audit seq=\"2\" msg=\"b\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).isEqualTo(1);
    assertThat(prepared.err())
        .contains("'audit'")
        .contains("row 3 of the dataset comes before the previous row");
  }

  @Test
  void aTableLargerThanABatchIsMergedWhileItsTargetIsStillBeingRead() throws Exception {
    // Spec: DEC-027 (the target is read on its own connection while batches are committed)
    // Given: 1500 target rows, half of them changed in the dataset, 100 new and 100 extra
    execute(
        "INSERT INTO km.audit SELECT s, 'v' || s FROM generate_series(1, 1500) s",
        "INSERT INTO km.audit SELECT s, 'x' FROM generate_series(1601, 1700) s");
    StringBuilder dataset = new StringBuilder();
    for (int seq = 1; seq <= 1600; seq++) {
      String msg = seq > 1500 ? "new" : seq % 2 == 0 ? "w" + seq : "v" + seq;
      dataset.append("<audit seq=\"").append(seq).append("\" msg=\"").append(msg).append("\"/>\n");
    }
    EngineScenario scenario =
        scenario("  - name: audit\n    key: seq\n    delete: true\n", dataset.toString());

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains(
            "audit: merged by key seq: 750 unchanged, 750 updated, 100 inserted, 100 deleted");
    assertThat(scalar("SELECT count(*) FROM km.audit")).isEqualTo("1600");
    assertThat(scalar("SELECT count(*) FROM km.audit WHERE msg = 'w' || seq")).isEqualTo("750");
  }

  @Test
  void withoutDeleteTheTargetRowsMissingFromTheDatasetAreKept() throws Exception {
    // Spec: README.md > Capture queries (key without delete)
    // Given
    execute("INSERT INTO km.audit VALUES (1, 'old'), (9, 'extra')");
    EngineScenario scenario =
        scenario("  - name: audit\n    key: seq\n", "<audit seq=\"1\" msg=\"new\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("0 unchanged, 1 updated, 0 inserted, 1 not in the dataset, kept");
    assertThat(audit()).isEqualTo("1=new,9=extra");
  }

  @Test
  void aParentWhoseChildInTheCaseDoesNotCascadeIsDeletedAfterEveryTable() throws Exception {
    // Spec: DEC-027 (deletes wait while a child in the case references the table without cascade)
    // Given: the target has a parent and its child that the dataset no longer holds
    execute(
        "INSERT INTO km.parent VALUES (1, 'kept'), (2, 'gone')",
        "INSERT INTO km.child VALUES (10, 1), (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: parent\n    delete: true\n  - name: child\n    delete: true\n",
            "<parent id=\"1\" name=\"kept\"/>\n<child id=\"10\" parent_id=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the child, which nothing references, loses its row in its own pass
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    String out = prepared.out();
    assertThat(out)
        .contains("parent: merged by key id: 1 unchanged, 0 updated, 0 inserted, 1 to delete");
    assertThat(
            out.indexOf("child: merged by key id: 1 unchanged, 0 updated, 0 inserted, 1 deleted"))
        .isNotNegative()
        .isLessThan(out.indexOf("parent: 1 deleted"));
    assertThat(scalar("SELECT string_agg(id::text, ',' ORDER BY id) FROM km.parent"))
        .isEqualTo("1");
    assertThat(scalar("SELECT string_agg(id::text, ',' ORDER BY id) FROM km.child"))
        .isEqualTo("10");
  }

  @Test
  void aParentWhoseChildrenDeleteInCascadeIsDeletedInItsOwnPass() throws Exception {
    // Spec: DEC-027 (every reference from the case is ON DELETE CASCADE)
    // Given
    execute(
        "INSERT INTO km.owner VALUES (1, 'kept'), (2, 'gone')",
        "INSERT INTO km.item VALUES (10, 1), (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: owner\n    delete: true\n  - name: item\n    delete: true\n",
            "<owner id=\"1\" name=\"kept\"/>\n<item id=\"10\" owner_id=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the cascade has already removed the child row when its table is read
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("owner: merged by key id: 1 unchanged, 0 updated, 0 inserted, 1 deleted")
        .contains("item: merged by key id: 1 unchanged, 0 updated, 0 inserted, 0 deleted");
    assertThat(scalar("SELECT string_agg(id::text, ',' ORDER BY id) FROM km.owner")).isEqualTo("1");
    assertThat(scalar("SELECT string_agg(id::text, ',' ORDER BY id) FROM km.item")).isEqualTo("10");
  }

  @Test
  void aTableWithDeleteThatHasNoRowsInTheDatasetLosesItsWholeScope() throws Exception {
    // Spec: DEC-027 (a capture writes no element for an empty table)
    // Given: an empty scope captured, then rows added to it
    EngineScenario scenario =
        scenario("  - name: audit\n    where: seq < 100\n    key: seq\n    delete: true\n", null);
    EngineScenario.Result captured = scenario.capture();
    execute("INSERT INTO km.audit VALUES (1, 'new'), (500, 'outside')");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("audit: merged by key seq: 0 unchanged, 0 updated, 0 inserted, 1 deleted");
    assertThat(audit()).isEqualTo("500=outside");
  }

  @Test
  void anIdentityColumnIsInsertedWithTheDatasetValue() throws Exception {
    // Spec: DEC-027 (inserted with the database's override of generated values)
    // Given
    EngineScenario scenario =
        scenario(
            "  - name: ticket\n    delete: true\n",
            "<ticket id=\"5\" title=\"five\"/>\n<ticket id=\"7\" title=\"seven\"/>\n");
    execute("INSERT INTO km.ticket (id, title) OVERRIDING SYSTEM VALUE VALUES (7, 'changed')");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(scalar("SELECT string_agg(id || '=' || title, ',' ORDER BY id) FROM km.ticket"))
        .isEqualTo("5=five,7=seven");
  }

  @Test
  void theDatabaseOrderOfEveryKeyTypeAgreesWithTheOrderOfTheDataset() throws Exception {
    // Spec: DEC-027 (binary key order in the database and the same order in Java)
    // Given: keys whose collation order differs from their binary order, NULLs and duplicates
    execute(
        "INSERT INTO km.word VALUES ('a', 1), ('B', 2), ('á', 3), ('Á', 4), ('ñ', 5), ('n', 6),"
            + " ('z', 7), ('😀', 8), ('𝄞', 9), ('', 10), (NULL, 11), ('a ', 12), ('ab', 13),"
            + " ('Z', 14), ('~', 15), ('a', 16), ('�', 17), ('ｚ', 18)",
        "INSERT INTO km.code VALUES ('a', 1), ('a  ', 2), ('b', 3), ('A', 4), (NULL, 5), ('', 6),"
            + " (' a', 7)",
        "INSERT INTO km.amount VALUES (-10, 1), (-1.5, 2), (-1.50, 3), (0, 4), (0.001, 5),"
            + " (2, 6), (10, 7), (10.000, 8), (NULL, 9), (-0.001, 10), (999999999.999, 11),"
            + " ('NaN', 12), ('Infinity', 13), ('-Infinity', 14)",
        "INSERT INTO km.ident VALUES ('A0000000-0000-0000-0000-000000000000', 1),"
            + " ('0fffffff-ffff-ffff-ffff-ffffffffffff', 2), ('b0000000-0000-0000-0000-000000000000',"
            + " 3), (NULL, 4)",
        "INSERT INTO km.stamp VALUES ('2024-01-01 10:00:00.5', '2024-01-01', 1),"
            + " ('1969-12-31 23:59:59', '1969-12-31', 2), ('2024-01-01 10:00:00.25', '2024-01-01',"
            + " 3), (NULL, NULL, 4)");
    EngineScenario scenario =
        scenario(
            "  - name: word\n    key: w\n    delete: true\n"
                + "  - name: code\n    key: c\n    delete: true\n"
                + "  - name: amount\n    key: n\n    delete: true\n"
                + "  - name: ident\n    key: u\n    delete: true\n"
                + "  - name: stamp\n    key: [t, d]\n    delete: true\n",
            null);
    EngineScenario.Result captured = scenario.capture();

    // When: applied over the rows it was captured from
    EngineScenario.Result prepared = scenario.prepare();

    // Then: every row is matched with itself
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("word: merged by key w: 18 unchanged, 0 updated, 0 inserted, 0 deleted")
        .contains("code: merged by key c: 7 unchanged, 0 updated, 0 inserted, 0 deleted")
        .contains("amount: merged by key n: 14 unchanged, 0 updated, 0 inserted, 0 deleted")
        .contains("ident: merged by key u: 4 unchanged, 0 updated, 0 inserted, 0 deleted")
        .contains("stamp: merged by key t, d: 4 unchanged, 0 updated, 0 inserted, 0 deleted");
  }

  @Test
  void aTextKeyIsOrderedAsStoredWhenItsCollationSortsByCodePoint() throws Exception {
    // Spec: DEC-027 (the native order is used where it equals the canonical order)
    // Given: a column with the C collation and one with the database's linguistic default
    execute(
        "INSERT INTO km.cword VALUES ('a', 1), ('B', 2), ('á', 3), ('😀', 4), (NULL, 5), ('Z', 6)");
    PostgresqlEngine engine = new PostgresqlEngine();
    String c;
    String linguistic;
    try (Connection connection = connection()) {
      engine.useSchema(connection, "km");
      c = KeyOrder.orderBy(engine, connection, "cword", List.of(text("w")));
      linguistic = KeyOrder.orderBy(engine, connection, "word", List.of(text("w")));
    }
    EngineScenario scenario = scenario("  - name: cword\n    key: w\n    delete: true\n", null);
    EngineScenario.Result captured = scenario.capture();

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the plain column can be served by an index; the other is ordered with COLLATE "C"
    assertThat(c).isEqualTo("\"w\" NULLS LAST");
    assertThat(linguistic).isEqualTo("\"w\" COLLATE \"C\" NULLS LAST");
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("cword: merged by key w: 6 unchanged, 0 updated, 0 inserted, 0 deleted");
  }

  private static Column text(String name) {
    return new Column(name, DataType.VARCHAR, "varchar", Column.NULLABLE);
  }

  @Test
  void aKeyThatCannotBeOrderedTheSameWayIsRejectedBeforeAnythingIsWritten() throws Exception {
    // Spec: DEC-027 (floating-point and time zone keys are rejected)
    // Given
    EngineScenario floating = scenario("  - name: reading\n    key: v\n", "<reading v=\"1.5\"/>\n");

    // When
    EngineScenario.Result prepared = floating.prepare();

    // Then
    assertThat(prepared.exitCode()).isEqualTo(1);
    assertThat(prepared.err()).contains("'v'").contains("cannot be a key");
    assertThat(scalar("SELECT count(*) FROM km.reading")).isEqualTo("0");
  }

  @Test
  void eachRowOfAnInheritedTableIsWrittenInTheTableThatHoldsIt() throws Exception {
    // Spec: DEC-027 (rows are updated and deleted by locator)
    // Given: the rows of the parent share their ctids with those of the inheriting table
    execute(
        "INSERT INTO km.part VALUES (1, 'old'), (2, 'gone')",
        "INSERT INTO km.part_child VALUES (100, 'kept'), (101, 'kept')");
    EngineScenario scenario =
        scenario(
            "  - name: part\n    key: k\n    delete: true\n",
            "<part k=\"1\" v=\"new\"/>\n<part k=\"100\" v=\"kept\"/>\n<part k=\"101\" v=\"kept\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("part: merged by key k: 2 unchanged, 1 updated, 0 inserted, 1 deleted");
    assertThat(scalar("SELECT string_agg(k || '=' || v, ',' ORDER BY k) FROM km.part"))
        .isEqualTo("1=new,100=kept,101=kept");
  }

  @Test
  void aCharacterKeyIgnoresOnlyTrailingSpaces() throws Exception {
    // Spec: DEC-027 (PostgreSQL char(n) compares without its trailing space padding)
    // Given: a key that differs from the stored one by a trailing tab
    execute("INSERT INTO km.code VALUES ('a', 1)");
    EngineScenario scenario =
        scenario(
            "  - name: code\n    key: c\n    delete: true\n", "<code c=\"a&#9;\" note=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the tab is significant, so the stored row is not the dataset's
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("code: merged by key c: 0 unchanged, 0 updated, 1 inserted, 1 deleted");
    assertThat(scalar("SELECT string_agg(replace(c, chr(9), '<tab>'), ',') FROM km.code"))
        .isEqualTo("a<tab>");
  }

  @Test
  void deferredDeletesFollowTheDeclaredOrderWhenATableIsAbsentFromTheDataset() throws Exception {
    // Spec: DEC-027 (deferred deletes run in reverse table order)
    // Given: the root is declared first but, absent from the dataset, merged last; the middle
    // table has an extra row that references the root
    execute(
        "INSERT INTO km.root VALUES (1)",
        "INSERT INTO km.mid VALUES (10, 1), (11, NULL)",
        "INSERT INTO km.leaf VALUES (100, 10), (101, 11)");
    EngineScenario scenario =
        scenario(
            "  - name: root\n    delete: true\n  - name: mid\n    delete: true\n"
                + "  - name: leaf\n    delete: true\n",
            "<mid id=\"11\"/>\n<leaf id=\"101\" mid_id=\"11\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the middle row goes before the root row it references
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out().indexOf("mid: 1 deleted"))
        .isNotNegative()
        .isLessThan(prepared.out().indexOf("root: 1 deleted"));
    assertThat(scalar("SELECT count(*) FROM km.root")).isEqualTo("0");
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM km.mid")).isEqualTo("11");
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM km.leaf")).isEqualTo("101");
  }

  @Test
  void rowsOfATableThatReferencesItselfAreDeletedChildrenFirst() throws Exception {
    // Spec: DEC-027 (a table referencing itself deletes a row once no other row references it)
    // Given: a chain 1 <- 2 <- 3 whose children have higher keys, a row 5 that references the
    // higher row 6, and a row 10 kept by the dataset
    execute("INSERT INTO km.node VALUES (1, NULL), (2, 1), (3, 2), (6, NULL), (5, 6), (10, NULL)");
    EngineScenario scenario = scenario("  - name: node\n    delete: true\n", "<node id=\"10\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: every extra row is deleted without breaking the reference
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out()).contains("node: 5 deleted");
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM km.node")).isEqualTo("10");
  }

  @Test
  void aChildWhoseNameTheDatasetStoresEncodedDefersTheDeletesOfItsParent() throws Exception {
    // Spec: DEC-027 (a table of the case referencing the table defers its deletes)
    // Given: the child "hub line", applied by refresh and stored encoded, moves its reference
    // from the parent's extra row to a row the dataset keeps
    execute("INSERT INTO km.hub VALUES (1), (2)", "INSERT INTO km.\"hub line\" VALUES (10, 2)");
    EngineScenario scenario = scenario("  - name: hub\n    delete: true\n", null);
    Files.writeString(
        scenario.dataset(),
        "<dataset idb-encoded=\"hub_x0020_line\">\n<hub id=\"1\"/>\n"
            + "<hub_x0020_line id=\"10\" hub_id=\"1\"/>\n</dataset>\n",
        StandardCharsets.UTF_8);

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the parent row goes once the child no longer references it
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out()).contains("hub: 1 deleted");
    assertThat(scalar("SELECT string_agg(id::text, ',') FROM km.hub")).isEqualTo("1");
    assertThat(scalar("SELECT hub_id::text FROM km.\"hub line\"")).isEqualTo("1");
  }

  @Test
  void theHintOfATableReachesTheDatabaseAfterSelectAndChangesNoRow() throws Exception {
    // Spec: README.md > Capture queries (hint: read by pg_hint_plan, a comment without it) and
    // DEC-028
    // Given: a hint this database, without pg_hint_plan, reads as a comment
    execute(
        "INSERT INTO km.hinted VALUES (1, 1, 'a')",
        "INSERT INTO km.hinted VALUES (2, 1, 'b')",
        "INSERT INTO km.hinted VALUES (3, 2, 'c')");
    EngineScenario scenario =
        scenario(
            "  - name: hinted\n    where: grp = 1\n    delete: true\n"
                + "    hint: IndexScan(hinted hinted_pkey)\n",
            null);
    EngineScenario.Result captured = scenario.capture();
    execute("UPDATE km.hinted SET note = 'changed' WHERE id = 2");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: both the capture query and the read of the target begin with the hint
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("hinted: merged by key id: 1 unchanged, 1 updated, 0 inserted, 0 deleted");
    String log = POSTGRES.getLogs();
    assertThat(log)
        .contains("SELECT /*+ IndexScan(hinted hinted_pkey) */ * FROM \"hinted\"")
        .contains("SELECT /*+ IndexScan(hinted hinted_pkey) */ tableoid::text");
    assertThat(scalar("SELECT note FROM km.hinted WHERE id = 2")).isEqualTo("b");
  }

  @Test
  void rowsSharingADeclaredKeyArePairedByTheirPrimaryKey() throws Exception {
    // Spec: README.md > Capture queries (rows of a key are paired by primary key first) and DEC-027
    // Given: a key that is not the primary key, and two groups stored in opposite orders, so that
    // one of them is read in another order than the dataset holds it
    execute(
        "INSERT INTO km.grouped VALUES (2, 1, 'old')",
        "INSERT INTO km.grouped VALUES (1, 1, 'old')",
        "INSERT INTO km.grouped VALUES (3, 2, 'old')",
        "INSERT INTO km.grouped VALUES (4, 2, 'old')");
    EngineScenario scenario =
        scenario(
            "  - name: grouped\n    key: grp\n",
            "<grouped id=\"1\" grp=\"1\" note=\"one\"/>\n"
                + "<grouped id=\"2\" grp=\"1\" note=\"two\"/>\n"
                + "<grouped id=\"3\" grp=\"2\" note=\"three\"/>\n"
                + "<grouped id=\"4\" grp=\"2\" note=\"four\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: neither update takes the other row's primary key
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out()).contains("0 unchanged, 4 updated, 0 inserted");
    assertThat(scalar("SELECT note FROM km.grouped WHERE id = 1")).isEqualTo("one");
    assertThat(scalar("SELECT note FROM km.grouped WHERE id = 2")).isEqualTo("two");
    assertThat(scalar("SELECT note FROM km.grouped WHERE id = 3")).isEqualTo("three");
    assertThat(scalar("SELECT note FROM km.grouped WHERE id = 4")).isEqualTo("four");
  }

  @Test
  void aComputedKeyColumnIsRejectedByCaptureAndPrepare() throws Exception {
    // Spec: DEC-027 (a computed column, never written, cannot be a key)
    // Given: a key declared on a stored generated column
    execute("INSERT INTO km.twice (a) VALUES (1)");
    EngineScenario scenario =
        scenario("  - name: twice\n    key: b\n    delete: true\n", "<twice a=\"1\" b=\"2\"/>\n");

    // When
    EngineScenario.Result captured = scenario.capture();
    EngineScenario.Result prepared = scenario.prepare();

    // Then: both name the column, and nothing is written
    assertThat(captured.exitCode()).isEqualTo(1);
    assertThat(captured.err()).contains("'b'").contains("computed column");
    assertThat(prepared.exitCode()).isEqualTo(1);
    assertThat(prepared.err()).contains("'b'").contains("computed column");
    assertThat(scalar("SELECT string_agg(a || '=' || b, ',') FROM km.twice")).isEqualTo("1=2");
  }

  @Test
  void rowsWithAnIdentityPrimaryKeyAreNotTakenForOneAnother() throws Exception {
    // Spec: README.md > Capture queries (rows of a key are paired by primary key first) and DEC-027
    // Given: an identity primary key outside the declared key, and two rows with swapped notes
    execute(
        "INSERT INTO km.tagged (id, grp, note) OVERRIDING SYSTEM VALUE VALUES (1, 7, 'b')",
        "INSERT INTO km.tagged (id, grp, note) OVERRIDING SYSTEM VALUE VALUES (2, 7, 'a')");
    EngineScenario scenario =
        scenario(
            "  - name: tagged\n    key: grp\n",
            "<tagged id=\"1\" grp=\"7\" note=\"a\"/>\n"
                + "<tagged id=\"2\" grp=\"7\" note=\"b\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();
    EngineScenario.Result again = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out()).contains("0 unchanged, 2 updated, 0 inserted");
    assertThat(scalar("SELECT note FROM km.tagged WHERE id = 1")).isEqualTo("a");
    assertThat(scalar("SELECT note FROM km.tagged WHERE id = 2")).isEqualTo("b");
    assertThat(again.out()).contains("2 unchanged, 0 updated, 0 inserted");
  }

  @Test
  void aNumericColumnMovesBetweenFiniteAndSpecialValues() throws Exception {
    // Spec: DEC-027 (a non-key column is compared by value, NaN and the infinities included)
    // Given: rows whose non-key numeric value goes from a number to a special value and back, and
    // rows that already agree
    execute(
        "INSERT INTO km.measure VALUES (1, 1.5), (2, 'NaN'), (3, 'Infinity'), (4, 2), (5, 'NaN')");
    EngineScenario scenario =
        scenario(
            "  - name: measure\n    key: id\n",
            "<measure id=\"1\" v=\"NaN\"/>\n<measure id=\"2\" v=\"2.5\"/>\n"
                + "<measure id=\"3\" v=\"-Infinity\"/>\n<measure id=\"4\" v=\"2.00\"/>\n"
                + "<measure id=\"5\" v=\"NaN\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();
    EngineScenario.Result again = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out()).contains("2 unchanged, 3 updated, 0 inserted");
    assertThat(scalar("SELECT string_agg(v::text, ',' ORDER BY id) FROM km.measure"))
        .isEqualTo("NaN,2.5,-Infinity,2,NaN");
    assertThat(again.out()).contains("5 unchanged, 0 updated, 0 inserted");
  }
}

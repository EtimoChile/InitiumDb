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
 * Contract: README.md > "Capture queries" ({@code where}, {@code key}, {@code delete}) and DEC-027,
 * against a disposable Oracle. A table with {@code key} or {@code delete} is merged in Java: the
 * database returns the scope in the binary order of the key, which must agree with the order
 * InitiumDb gives the dataset rows; rows identical to the dataset are not written, and a LOB is
 * written only when it differs.
 */
@Tag("oracle_integration")
class OracleKeyedMergeTest {

  private static final OracleContainer ORACLE =
      new OracleContainer("gvenzl/oracle-free:23-slim-faststart")
          .withStartupTimeout(Duration.ofMinutes(6));

  @TempDir Path root;

  @BeforeAll
  static void startDatabase() throws SQLException {
    ORACLE.start();
    execute(
        "CREATE USER KM IDENTIFIED BY \"Owner#12345\" QUOTA UNLIMITED ON USERS",
        "CREATE TABLE KM.EVENT_LOG (SEQ NUMBER(10), MSG VARCHAR2(20))",
        "CREATE TABLE KM.PARENT (ID NUMBER(10) PRIMARY KEY, NAME VARCHAR2(20))",
        "CREATE TABLE KM.CHILD (ID NUMBER(10) PRIMARY KEY, PARENT_ID NUMBER(10) REFERENCES"
            + " KM.PARENT (ID))",
        "CREATE TABLE KM.OWNER (ID NUMBER(10) PRIMARY KEY, NAME VARCHAR2(20))",
        "CREATE TABLE KM.ITEM (ID NUMBER(10) PRIMARY KEY, OWNER_ID NUMBER(10) REFERENCES"
            + " KM.OWNER (ID) ON DELETE CASCADE)",
        "CREATE TABLE KM.DOC (ID NUMBER(10) PRIMARY KEY, TITLE VARCHAR2(20), BODY CLOB,"
            + " DATA BLOB)",
        // one table per kind of key, none with a primary key
        "CREATE TABLE KM.WORD (W VARCHAR2(20 CHAR), NOTE NUMBER(5))",
        "CREATE TABLE KM.NWORD (W NVARCHAR2(20), NOTE NUMBER(5))",
        "CREATE TABLE KM.CODE (C CHAR(5 CHAR), NOTE NUMBER(5))",
        "CREATE TABLE KM.AMOUNT (N NUMBER(12, 3), NOTE NUMBER(5))",
        "CREATE TABLE KM.STAMP (T TIMESTAMP, D DATE, NOTE NUMBER(5))",
        "CREATE TABLE KM.READING (V BINARY_DOUBLE)",
        "CREATE TABLE KM.NODE (ID NUMBER(10) PRIMARY KEY, PARENT_ID NUMBER(10) REFERENCES"
            + " KM.NODE (ID))",
        "CREATE TABLE KM.HINTED (ID NUMBER(10) PRIMARY KEY, GRP NUMBER(10), NOTE VARCHAR2(20))",
        "CREATE INDEX KM.HINTED_GRP_IX ON KM.HINTED (GRP)",
        "CREATE TABLE KM.GROUPED (ID NUMBER(10) PRIMARY KEY, GRP NUMBER(10), NOTE VARCHAR2(20))");
  }

  @AfterAll
  static void stopDatabase() {
    ORACLE.stop();
  }

  @BeforeEach
  void emptyTables() throws SQLException {
    execute(
        "DELETE FROM KM.EVENT_LOG",
        "DELETE FROM KM.CHILD",
        "DELETE FROM KM.PARENT",
        "DELETE FROM KM.ITEM",
        "DELETE FROM KM.OWNER",
        "DELETE FROM KM.DOC",
        "DELETE FROM KM.WORD",
        "DELETE FROM KM.NWORD",
        "DELETE FROM KM.CODE",
        "DELETE FROM KM.AMOUNT",
        "DELETE FROM KM.STAMP",
        "DELETE FROM KM.NODE",
        "DELETE FROM KM.HINTED",
        "DELETE FROM KM.GROUPED");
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

  /** The rows of {@code KM.EVENT_LOG}, sorted, as {@code SEQ=MSG} pairs. */
  private static String audit() throws SQLException {
    return scalar(
        "SELECT LISTAGG(SEQ || '=' || MSG, ',') WITHIN GROUP (ORDER BY SEQ, MSG) FROM KM.EVENT_LOG");
  }

  private EngineScenario scenario(String queries, String dataset) throws Exception {
    EngineScenario scenario =
        new EngineScenario(
            root,
            "oracle",
            ORACLE.getJdbcUrl(),
            "system",
            ORACLE.getPassword(),
            "schema: KM\ntables:\n" + queries);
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
        "INSERT INTO KM.EVENT_LOG VALUES (1, 'a')",
        "INSERT INTO KM.EVENT_LOG VALUES (1, 'a')",
        "INSERT INTO KM.EVENT_LOG VALUES (1, 'a')",
        "INSERT INTO KM.EVENT_LOG VALUES (2, 'old')",
        "INSERT INTO KM.EVENT_LOG VALUES (4, 'gone')",
        "INSERT INTO KM.EVENT_LOG VALUES (200, 'outside')");
    EngineScenario scenario =
        scenario(
            "  - name: EVENT_LOG\n    where: SEQ < 100\n    key: SEQ\n    delete: true\n",
            "<EVENT_LOG SEQ=\"1\" MSG=\"a\"/>\n<EVENT_LOG SEQ=\"1\" MSG=\"a\"/>\n"
                + "<EVENT_LOG SEQ=\"2\" MSG=\"b\"/>\n<EVENT_LOG SEQ=\"3\" MSG=\"c\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();
    EngineScenario.Result again = scenario.prepare();

    // Then: no table of the case references EVENT_LOG, so its extra rows go in the same pass
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("merged by key: EVENT_LOG")
        .contains("EVENT_LOG: merged by key SEQ: 2 unchanged, 1 updated, 1 inserted, 2 deleted");
    assertThat(audit()).isEqualTo("1=a,1=a,2=b,3=c,200=outside");
    assertThat(again.out())
        .contains("EVENT_LOG: merged by key SEQ: 4 unchanged, 0 updated, 0 inserted, 0 deleted");
  }

  @Test
  void aDatasetWhoseRowsAreNotInKeyOrderIsRejectedNamingTheRow() throws Exception {
    // Spec: DEC-027 (the dataset is read as a stream, in the order idb-capture writes it)
    // Given
    EngineScenario scenario =
        scenario(
            "  - name: EVENT_LOG\n    key: SEQ\n",
            "<EVENT_LOG SEQ=\"1\" MSG=\"a\"/>\n<EVENT_LOG SEQ=\"3\" MSG=\"c\"/>\n"
                + "<EVENT_LOG SEQ=\"2\" MSG=\"b\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).isEqualTo(1);
    assertThat(prepared.err())
        .contains("'EVENT_LOG'")
        .contains("row 3 of the dataset comes before the previous row");
  }

  @Test
  void aTableLargerThanABatchIsMergedWhileItsTargetIsStillBeingRead() throws Exception {
    // Spec: DEC-027 (the target is read on its own connection while batches are committed)
    // Given: 1500 target rows, half of them changed in the dataset, 100 new and 100 extra
    execute(
        "INSERT INTO KM.EVENT_LOG SELECT LEVEL, 'v' || LEVEL FROM DUAL CONNECT BY LEVEL <= 1500",
        "INSERT INTO KM.EVENT_LOG SELECT 1600 + LEVEL, 'x' FROM DUAL CONNECT BY LEVEL <= 100");
    StringBuilder dataset = new StringBuilder();
    for (int seq = 1; seq <= 1600; seq++) {
      String msg = seq > 1500 ? "new" : seq % 2 == 0 ? "w" + seq : "v" + seq;
      dataset
          .append("<EVENT_LOG SEQ=\"")
          .append(seq)
          .append("\" MSG=\"")
          .append(msg)
          .append("\"/>\n");
    }
    EngineScenario scenario =
        scenario("  - name: EVENT_LOG\n    key: SEQ\n    delete: true\n", dataset.toString());

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains(
            "EVENT_LOG: merged by key SEQ: 750 unchanged, 750 updated, 100 inserted, 100 deleted");
    assertThat(scalar("SELECT COUNT(*) FROM KM.EVENT_LOG")).isEqualTo("1600");
    assertThat(scalar("SELECT COUNT(*) FROM KM.EVENT_LOG WHERE MSG = 'w' || SEQ")).isEqualTo("750");
  }

  @Test
  void aParentWhoseChildrenDeleteInCascadeIsDeletedInItsOwnPass() throws Exception {
    // Spec: DEC-027 (every reference from the case is ON DELETE CASCADE)
    // Given
    execute(
        "INSERT INTO KM.OWNER VALUES (1, 'kept')",
        "INSERT INTO KM.OWNER VALUES (2, 'gone')",
        "INSERT INTO KM.ITEM VALUES (10, 1)",
        "INSERT INTO KM.ITEM VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: OWNER\n    delete: true\n  - name: ITEM\n    delete: true\n",
            "<OWNER ID=\"1\" NAME=\"kept\"/>\n<ITEM ID=\"10\" OWNER_ID=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the cascade has already removed the child row when its table is read
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("OWNER: merged by key ID: 1 unchanged, 0 updated, 0 inserted, 1 deleted")
        .contains("ITEM: merged by key ID: 1 unchanged, 0 updated, 0 inserted, 0 deleted");
    assertThat(scalar("SELECT COUNT(*) FROM KM.OWNER")).isEqualTo("1");
    assertThat(scalar("SELECT COUNT(*) FROM KM.ITEM")).isEqualTo("1");
  }

  @Test
  void aParentWhoseChildInTheCaseDoesNotCascadeIsDeletedAfterEveryTable() throws Exception {
    // Spec: DEC-027 (deletes wait while a child in the case references the table without cascade)
    // Given: the target has a parent and its child that the dataset no longer holds
    execute(
        "INSERT INTO KM.PARENT VALUES (1, 'kept')",
        "INSERT INTO KM.PARENT VALUES (2, 'gone')",
        "INSERT INTO KM.CHILD VALUES (10, 1)",
        "INSERT INTO KM.CHILD VALUES (20, 2)");
    EngineScenario scenario =
        scenario(
            "  - name: PARENT\n    delete: true\n  - name: CHILD\n    delete: true\n",
            "<PARENT ID=\"1\" NAME=\"kept\"/>\n<CHILD ID=\"10\" PARENT_ID=\"1\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: the child, which nothing references, loses its row in its own pass
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    String out = prepared.out();
    assertThat(out)
        .contains("PARENT: merged by key ID: 1 unchanged, 0 updated, 0 inserted, 1 to delete");
    assertThat(
            out.indexOf("CHILD: merged by key ID: 1 unchanged, 0 updated, 0 inserted, 1 deleted"))
        .isNotNegative()
        .isLessThan(out.indexOf("PARENT: 1 deleted"));
    assertThat(scalar("SELECT COUNT(*) FROM KM.PARENT")).isEqualTo("1");
    assertThat(scalar("SELECT COUNT(*) FROM KM.CHILD")).isEqualTo("1");
  }

  @Test
  void aLobIsWrittenOnlyWhenItDiffers() throws Exception {
    // Spec: DEC-027 (a pair that differs only in LOBs gets a guarded LOB update)
    // Given: row 1 is identical, row 2 differs only in its CLOB, row 3 only in its BLOB
    execute(
        "INSERT INTO KM.DOC VALUES (1, 't', 'same', HEXTORAW('010203'))",
        "INSERT INTO KM.DOC VALUES (2, 't', 'old', HEXTORAW('010203'))",
        "INSERT INTO KM.DOC VALUES (3, 't', 'same', HEXTORAW('FF'))");
    EngineScenario scenario =
        scenario(
            "  - name: DOC\n    delete: true\n",
            "<DOC ID=\"1\" TITLE=\"t\" BODY=\"same\" DATA=\"AQID\"/>\n"
                + "<DOC ID=\"2\" TITLE=\"t\" BODY=\"new text\" DATA=\"AQID\"/>\n"
                + "<DOC ID=\"3\" TITLE=\"t\" BODY=\"same\" DATA=\"AQID\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("DOC: merged by key ID: 1 unchanged, 2 updated, 0 inserted, 0 deleted");
    assertThat(scalar("SELECT DBMS_LOB.SUBSTR(BODY, 20) FROM KM.DOC WHERE ID = 2"))
        .isEqualTo("new text");
    assertThat(scalar("SELECT RAWTOHEX(DBMS_LOB.SUBSTR(DATA, 10)) FROM KM.DOC WHERE ID = 3"))
        .isEqualTo("010203");
  }

  @Test
  void aTableWithDeleteThatHasNoRowsInTheDatasetLosesItsWholeScope() throws Exception {
    // Spec: DEC-027 (a capture writes no element for an empty table)
    // Given: an empty scope captured, then rows added to it
    EngineScenario scenario =
        scenario(
            "  - name: EVENT_LOG\n    where: SEQ < 100\n    key: SEQ\n    delete: true\n", null);
    EngineScenario.Result captured = scenario.capture();
    execute(
        "INSERT INTO KM.EVENT_LOG VALUES (1, 'new')",
        "INSERT INTO KM.EVENT_LOG VALUES (500, 'out')");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("EVENT_LOG: merged by key SEQ: 0 unchanged, 0 updated, 0 inserted, 1 deleted");
    assertThat(audit()).isEqualTo("500=out");
  }

  @Test
  void theDatabaseOrderOfEveryKeyTypeAgreesWithTheOrderOfTheDataset() throws Exception {
    // Spec: DEC-027 (binary key order in the database and the same order in Java)
    // Given: keys whose linguistic order differs from their binary order, NULLs and duplicates
    String[] words = {
      "'a'", "'B'", "'á'", "'Á'", "'ñ'", "'n'", "'z'", "'😀'", "'𝄞'", "NULL", "'a '", "'ab'",
      "'Z'", "'~'", "'a'", "'�'", "'ｚ'"
    };
    for (int i = 0; i < words.length; i++) {
      execute(
          "INSERT INTO KM.WORD VALUES (" + words[i] + ", " + i + ")",
          "INSERT INTO KM.NWORD VALUES (" + words[i] + ", " + i + ")");
    }
    for (String code : new String[] {"'a'", "'a  '", "'b'", "'A'", "NULL", "' a'"}) {
      execute("INSERT INTO KM.CODE VALUES (" + code + ", 1)");
    }
    for (String n :
        new String[] {
          "-10",
          "-1.5",
          "-1.50",
          "0",
          "0.001",
          "2",
          "10",
          "10.000",
          "NULL",
          "-0.001",
          "999999999.999"
        }) {
      execute("INSERT INTO KM.AMOUNT VALUES (" + n + ", 1)");
    }
    execute(
        "INSERT INTO KM.STAMP VALUES (TIMESTAMP '2024-01-01 10:00:00.5', DATE '2024-01-01', 1)",
        "INSERT INTO KM.STAMP VALUES (TIMESTAMP '1969-12-31 23:59:59', DATE '1969-12-31', 2)",
        "INSERT INTO KM.STAMP VALUES (TIMESTAMP '2024-01-01 10:00:00.25', DATE '2024-01-01', 3)",
        "INSERT INTO KM.STAMP VALUES (NULL, NULL, 4)");
    EngineScenario scenario =
        scenario(
            "  - name: WORD\n    key: W\n    delete: true\n"
                + "  - name: NWORD\n    key: W\n    delete: true\n"
                + "  - name: CODE\n    key: C\n    delete: true\n"
                + "  - name: AMOUNT\n    key: N\n    delete: true\n"
                + "  - name: STAMP\n    key: [T, D]\n    delete: true\n",
            null);
    EngineScenario.Result captured = scenario.capture();

    // When: applied over the rows it was captured from
    EngineScenario.Result prepared = scenario.prepare();

    // Then: every row is matched with itself
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("WORD: merged by key W: 17 unchanged, 0 updated, 0 inserted, 0 deleted")
        .contains("NWORD: merged by key W: 17 unchanged, 0 updated, 0 inserted, 0 deleted")
        .contains("CODE: merged by key C: 6 unchanged, 0 updated, 0 inserted, 0 deleted")
        .contains("AMOUNT: merged by key N: 11 unchanged, 0 updated, 0 inserted, 0 deleted")
        .contains("STAMP: merged by key T, D: 4 unchanged, 0 updated, 0 inserted, 0 deleted");
  }

  /** How many cached plans of statements that start with {@code prefix} use {@code object}. */
  private static String plansUsing(String prefix, String object) throws SQLException {
    return scalar(
        "SELECT COUNT(*) FROM V$SQL S JOIN V$SQL_PLAN P ON P.SQL_ID = S.SQL_ID"
            + " AND P.CHILD_NUMBER = S.CHILD_NUMBER WHERE SUBSTR(S.SQL_TEXT, 1, "
            + prefix.length()
            + ") = '"
            + prefix
            + "' AND P.OBJECT_NAME = '"
            + object
            + "'");
  }

  @Test
  void theHintOfATableSteersTheCaptureQueryAndTheReadOfItsTarget() throws Exception {
    // Spec: README.md > Capture queries (hint) and DEC-028
    // Given: an index the optimizer would not choose for a two-row scope ordered by ID
    execute(
        "INSERT INTO KM.HINTED VALUES (1, 1, 'a')",
        "INSERT INTO KM.HINTED VALUES (2, 1, 'b')",
        "INSERT INTO KM.HINTED VALUES (3, 2, 'c')");
    EngineScenario scenario =
        scenario(
            "  - name: HINTED\n    where: GRP = 1\n    delete: true\n"
                + "    hint: INDEX(HINTED HINTED_GRP_IX)\n",
            null);
    EngineScenario.Result captured = scenario.capture();
    execute("UPDATE KM.HINTED SET NOTE = 'changed' WHERE ID = 2");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: both queries carry the hint after SELECT, and the database followed it
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out())
        .contains("HINTED: merged by key ID: 1 unchanged, 1 updated, 0 inserted, 0 deleted");
    assertThat(plansUsing("SELECT /*+ INDEX(HINTED HINTED_GRP_IX) */ * ", "HINTED_GRP_IX"))
        .isNotEqualTo("0");
    assertThat(plansUsing("SELECT /*+ INDEX(HINTED HINTED_GRP_IX) */ ROWIDTOCHAR", "HINTED_GRP_IX"))
        .isNotEqualTo("0");
    assertThat(scalar("SELECT NOTE FROM KM.HINTED WHERE ID = 2")).isEqualTo("b");
  }

  @Test
  void aKeyThatCannotBeOrderedTheSameWayIsRejectedBeforeAnythingIsWritten() throws Exception {
    // Spec: DEC-027 (floating-point keys are rejected)
    // Given
    EngineScenario floating = scenario("  - name: READING\n    key: V\n", "<READING V=\"1.5\"/>\n");

    // When
    EngineScenario.Result prepared = floating.prepare();

    // Then
    assertThat(prepared.exitCode()).isEqualTo(1);
    assertThat(prepared.err()).contains("'V'").contains("cannot be a key");
    assertThat(scalar("SELECT COUNT(*) FROM KM.READING")).isEqualTo("0");
  }

  @Test
  void rowsOfATableThatReferencesItselfAreDeletedChildrenFirst() throws Exception {
    // Spec: DEC-027 (a table referencing itself deletes a row once no other row references it)
    // Given: a chain 1 <- 2 <- 3 whose children have higher keys, a row 5 that references the
    // higher row 6, and a row 10 kept by the dataset
    execute(
        "INSERT INTO KM.NODE VALUES (1, NULL)",
        "INSERT INTO KM.NODE VALUES (2, 1)",
        "INSERT INTO KM.NODE VALUES (3, 2)",
        "INSERT INTO KM.NODE VALUES (6, NULL)",
        "INSERT INTO KM.NODE VALUES (5, 6)",
        "INSERT INTO KM.NODE VALUES (10, NULL)");
    EngineScenario scenario = scenario("  - name: NODE\n    delete: true\n", "<NODE ID=\"10\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: every extra row is deleted without breaking the reference
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out()).contains("NODE: 5 deleted");
    assertThat(scalar("SELECT COUNT(*) FROM KM.NODE")).isEqualTo("1");
    assertThat(scalar("SELECT ID FROM KM.NODE")).isEqualTo("10");
  }

  @Test
  void rowsSharingADeclaredKeyArePairedByTheirPrimaryKey() throws Exception {
    // Spec: README.md > Capture queries (rows of a key are paired by primary key first) and DEC-027
    // Given: a key that is not the primary key, and two groups stored in opposite orders, so that
    // one of them is read in another order than the dataset holds it
    execute(
        "INSERT INTO KM.GROUPED VALUES (2, 1, 'old')",
        "INSERT INTO KM.GROUPED VALUES (1, 1, 'old')",
        "INSERT INTO KM.GROUPED VALUES (3, 2, 'old')",
        "INSERT INTO KM.GROUPED VALUES (4, 2, 'old')");
    EngineScenario scenario =
        scenario(
            "  - name: GROUPED\n    key: GRP\n",
            "<GROUPED ID=\"1\" GRP=\"1\" NOTE=\"one\"/>\n"
                + "<GROUPED ID=\"2\" GRP=\"1\" NOTE=\"two\"/>\n"
                + "<GROUPED ID=\"3\" GRP=\"2\" NOTE=\"three\"/>\n"
                + "<GROUPED ID=\"4\" GRP=\"2\" NOTE=\"four\"/>\n");

    // When
    EngineScenario.Result prepared = scenario.prepare();

    // Then: neither update takes the other row's primary key
    assertThat(prepared.exitCode()).as(prepared.err()).isZero();
    assertThat(prepared.out()).contains("0 unchanged, 4 updated, 0 inserted");
    assertThat(scalar("SELECT note FROM KM.GROUPED WHERE id = 1")).isEqualTo("one");
    assertThat(scalar("SELECT note FROM KM.GROUPED WHERE id = 2")).isEqualTo("two");
    assertThat(scalar("SELECT note FROM KM.GROUPED WHERE id = 3")).isEqualTo("three");
    assertThat(scalar("SELECT note FROM KM.GROUPED WHERE id = 4")).isEqualTo("four");
  }
}

package cl.etimo.initiumdb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cl.etimo.initiumdb.core.InitiumDbException;
import cl.etimo.initiumdb.core.MasterKey;
import cl.etimo.initiumdb.core.SecretCipher;
import cl.etimo.initiumdb.core.SqlScript;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Contract: README.md > "idb-prepare". */
class PrepareTest {

  private static final String DATASET =
      "<dataset>\n"
          + "  <CUSTOMER CUSTOMER_ID=\"1001\" NAME=\"New One\" STATUS=\"ACTIVE\"/>\n"
          + "  <CUSTOMER CUSTOMER_ID=\"1002\" NAME=\"New Two\" STATUS=\"ACTIVE\"/>\n"
          + "  <ACCOUNT ACCOUNT_ID=\"2001\" CUSTOMER_ID=\"1001\" BALANCE=\"50000\"/>\n"
          + "</dataset>\n";

  @TempDir Path tmp;
  Fixture fx;

  @AfterEach
  void renameTheCaseBeforeCleanup() throws IOException {
    Fixture.renameBeforeCleanup(tmp.resolve("project"));
  }

  @BeforeEach
  void setUp() {
    fx = new Fixture(tmp);
    fx.write("CRM.dataset.xml", DATASET);
  }

  @Test
  void prepareReportsRowsPerTableAndKeepsColumnsThatAppearAfterTheFirstRow() {
    // Spec: README.md > idb-prepare (progress per table; null values are absent in Flat XML)
    // Given: the first row has no STATUS, the second does
    fx.write(
        "CRM.dataset.xml",
        "<dataset>"
            + "<CUSTOMER CUSTOMER_ID=\"1001\" NAME=\"A\"/>"
            + "<CUSTOMER CUSTOMER_ID=\"1002\" NAME=\"B\" STATUS=\"VIP\"/>"
            + "<ACCOUNT ACCOUNT_ID=\"2001\" CUSTOMER_ID=\"1001\" BALANCE=\"5\"/>"
            + "</dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT STATUS FROM CUSTOMER WHERE CUSTOMER_ID = 1002")).isEqualTo("VIP");
    assertThat(run.out()).contains("CUSTOMER: 2 row(s)").contains("ACCOUNT: 1 row(s)");
  }

  @Test
  void aColumnThatIsNullInEveryCapturedRowStaysNullAfterPrepare() {
    // Spec: README.md > Captured dataset (columns are declared even when every value is NULL)
    // Given: a captured row whose STATUS is NULL, then the database drifts
    fx.sql("INSERT INTO CUSTOMER VALUES (1005, 'Only', NULL)");
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n    where: CUSTOMER_ID = 1005\n");
    assertThat(fx.capture().exitCode()).isZero();
    fx.sql("UPDATE CUSTOMER SET STATUS = 'DRIFT' WHERE CUSTOMER_ID = 1005");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT STATUS FROM CUSTOMER WHERE CUSTOMER_ID = 1005")).isNull();
  }

  @Test
  void aDatasetWithoutTheColumnDeclarationsStillLoads() {
    // Spec: README.md > Captured dataset (older datasets have no declarations)
    // Given: no DTD, the column only appears in the second row
    fx.write(
        "CRM.dataset.xml",
        "<dataset><CUSTOMER CUSTOMER_ID=\"7\" NAME=\"A\"/>"
            + "<CUSTOMER CUSTOMER_ID=\"8\" NAME=\"B\" STATUS=\"S\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT STATUS FROM CUSTOMER WHERE CUSTOMER_ID = 8")).isEqualTo("S");
  }

  @Test
  void encodedNamesRoundTripToTheRealTableAndColumns() {
    // Spec: README.md > "SQL identifiers and quoting" (idb-prepare decodes the names)
    // Given: a table whose names are not XML names, captured, then the database drifts
    fx.sql(
        "CREATE TABLE \"Order Line\" (\"Line Id\" INT PRIMARY KEY, \"Full Name\" VARCHAR(20),"
            + " \"1st\" VARCHAR(10), \"a_x0020_b\" VARCHAR(10))",
        "INSERT INTO \"Order Line\" VALUES (1, 'Ana Pérez', 'first', 'literal')");
    fx.write("CRM.queries.yml", "tables:\n  - name: Order Line\n");
    assertThat(fx.capture().exitCode()).isZero();
    fx.sql(
        "UPDATE \"Order Line\" SET \"Full Name\" = 'drift', \"1st\" = 'drift',"
            + " \"a_x0020_b\" = 'drift'");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(run.out()).contains("Order Line: 1 row(s)");
    assertThat(fx.value("SELECT \"Full Name\" FROM \"Order Line\"")).isEqualTo("Ana Pérez");
    assertThat(fx.value("SELECT \"1st\" FROM \"Order Line\"")).isEqualTo("first");
    assertThat(fx.value("SELECT \"a_x0020_b\" FROM \"Order Line\"")).isEqualTo("literal");
  }

  @Test
  void aDatasetDecodesOnlyTheNamesItListsAsEncoded() {
    // Spec: README.md > "SQL identifiers and quoting" (only listed names are decoded)
    // Given: a hand-written dataset listing one encoded column; the other column's real name
    // holds the text of an escape and is not listed
    fx.sql(
        "CREATE TABLE \"T_x\" (ID INT PRIMARY KEY, \"Full Name\" VARCHAR(10),"
            + " \"v_x0020_w\" VARCHAR(10))");
    fx.write(
        "CRM.dataset.xml",
        "<dataset idb-encoded=\"T_x/Full_x0020_Name\">"
            + "<T_x ID=\"1\" Full_x0020_Name=\"decoded\" v_x0020_w=\"literal\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT \"Full Name\" FROM \"T_x\"")).isEqualTo("decoded");
    assertThat(fx.value("SELECT \"v_x0020_w\" FROM \"T_x\"")).isEqualTo("literal");
  }

  @Test
  void aDatasetWithoutTheEncodedNamesListIsReadAsWritten() {
    // Spec: README.md > "SQL identifiers and quoting" (datasets without the list are read as
    // written)
    // Given: a dataset written before encoding existed, with a real name that looks like an escape
    fx.sql("CREATE TABLE \"T_x\" (ID INT PRIMARY KEY, \"v_x0020_w\" VARCHAR(10))");
    fx.write("CRM.dataset.xml", "<dataset><T_x ID=\"1\" v_x0020_w=\"kept\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT \"v_x0020_w\" FROM \"T_x\"")).isEqualTo("kept");
  }

  @Test
  void aDatasetUnescapesTextOnlyInTheColumnsItLists() {
    // Spec: README.md > Captured dataset (only values of listed columns are unescaped)
    // Given: a hand-written dataset listing NAME (under an encoded table name) but not STATUS
    fx.sql("CREATE TABLE \"My T\" (ID INT PRIMARY KEY, NAME VARCHAR(10), STATUS VARCHAR(20))");
    fx.write(
        "CRM.dataset.xml",
        "<dataset idb-encoded=\"My_x0020_T\" idb-encoded-values=\"My_x0020_T/NAME\">"
            + "<My_x0020_T ID=\"1\" NAME=\"a_x0007_b\" STATUS=\"c_x0007_d\"/>"
            + "<My_x0020_T ID=\"2\" STATUS=\"no name\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT NAME FROM \"My T\" WHERE ID = 1")).isEqualTo("a\u0007b");
    assertThat(fx.value("SELECT STATUS FROM \"My T\" WHERE ID = 1")).isEqualTo("c_x0007_d");
    assertThat(fx.value("SELECT NAME FROM \"My T\" WHERE ID = 2")).isNull();
  }

  @Test
  void aDatasetWithoutTheEscapedColumnsListReadsTextAsWritten() {
    // Spec: README.md > Captured dataset (datasets without the list are read as written)
    // Given: a dataset written before escaping existed, holding text that looks like an escape
    fx.write(
        "CRM.dataset.xml", "<dataset><CUSTOMER CUSTOMER_ID=\"1\" NAME=\"a_x0007_b\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1")).isEqualTo("a_x0007_b");
  }

  @Test
  void aMalformedDatasetFailsBeforeThePreHookRuns() {
    // Spec: README.md > idb-prepare (the dataset is validated before any SQL runs)
    // Given: a truncated dataset and a pre hook with a visible effect
    fx.write("CRM.dataset.xml", "<dataset><CUSTOMER CUSTOMER_ID=\"7\" NAME=\"A\"/>");
    fx.write("CRM.pre.sql", "INSERT INTO CUSTOMER VALUES (99, 'pre', NULL);");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("not valid Flat XML");
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER WHERE CUSTOMER_ID = 99")).isEqualTo("0");
  }

  @Test
  void prepareReportsTimesForTablesDatasetAndStep() {
    // Spec: README.md > idb-prepare (timing in the progress output)
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(run.out())
        .containsPattern("CUSTOMER: 2 row\\(s\\) in \\d+\\.\\d\\d s")
        .containsPattern("dataset: 3 row\\(s\\) in \\d+\\.\\d\\d s \\((dbunit|optimized)\\)")
        .containsPattern("prepared \\d+ table\\(s\\), 3 row\\(s\\) from .* in \\d+\\.\\d\\d s");
  }

  @Test
  void refreshDbunitForcesTheOriginalOperationAndGivesTheSameResult() {
    // Spec: README.md > idb-prepare (--refresh optimized|dbunit)
    // Given
    fx.sql("INSERT INTO CUSTOMER VALUES (1001, 'Old', 'INACTIVE')");
    String[] args = java.util.Arrays.copyOf(fx.args(), fx.args().length + 2);
    args[args.length - 2] = "--refresh";
    args[args.length - 1] = "dbunit";
    // When
    CliRun run = CliRun.prepare(fx.env, fx.home, args);
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(run.out()).contains("(dbunit)");
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1001")).isEqualTo("New One");
  }

  @Test
  void refreshRejectsUnknownValues() {
    // Spec: README.md > idb-prepare (--refresh optimized|dbunit)
    // Given
    String[] args = java.util.Arrays.copyOf(fx.args(), fx.args().length + 2);
    args[args.length - 2] = "--refresh";
    args[args.length - 1] = "fast";
    // When
    CliRun run = CliRun.prepare(fx.env, fx.home, args);
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("--refresh").contains("optimized or dbunit");
  }

  @Test
  void prepareUpdatesMatchingRowsAndInsertsMissingOnes() {
    // Spec: README.md > idb-prepare (REFRESH)
    // Given
    fx.sql("INSERT INTO CUSTOMER VALUES (1001, 'Old', 'INACTIVE')");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isZero();
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1001")).isEqualTo("New One");
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1002")).isEqualTo("New Two");
    assertThat(fx.value("SELECT BALANCE FROM ACCOUNT WHERE ACCOUNT_ID = 2001")).startsWith("50000");
  }

  @Test
  void prepareDoesNotDeleteRowsOutsideTheDataset() {
    // Spec: README.md > idb-prepare (an upsert does not delete extra rows)
    // Given
    fx.sql("INSERT INTO CUSTOMER VALUES (1999, 'Extra', 'ACTIVE')");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isZero();
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1999")).isEqualTo("Extra");
  }

  @Test
  void prepareIsRepeatable() {
    // Spec: README.md > Errors, repeatability and observability
    // When
    CliRun first = fx.prepare();
    CliRun second = fx.prepare();
    // Then
    assertThat(first.exitCode()).isZero();
    assertThat(second.exitCode()).isZero();
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("2");
  }

  @Test
  void prepareFollowsDeclaredTableOrderWithoutReorderingByDependency() {
    // Spec: README.md > Design principles (no automatic dependency discovery)
    // Given: the child table is declared before its parent
    fx.write(
        "CRM.dataset.xml",
        "<dataset>\n  <ACCOUNT ACCOUNT_ID=\"2001\" CUSTOMER_ID=\"1001\" BALANCE=\"1\"/>\n"
            + "  <CUSTOMER CUSTOMER_ID=\"1001\" NAME=\"N\" STATUS=\"ACTIVE\"/>\n</dataset>\n");
    // When
    CliRun run = fx.prepare();
    // Then: the database constraint fails the run on the first table, before anything is applied
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("0");
  }

  @Test
  void prepareRunsPreSqlBeforeAndPostSqlAfterTheDataset() {
    // Spec: README.md > idb-prepare (step 4)
    // Given
    fx.sql("INSERT INTO CUSTOMER VALUES (1001, 'Old', 'INACTIVE')");
    fx.write("CRM.pre.sql", "UPDATE CUSTOMER SET STATUS = 'PRE' WHERE CUSTOMER_ID = 1001;");
    fx.write("CRM.post.sql", "UPDATE CUSTOMER SET STATUS = 'POST' WHERE CUSTOMER_ID = 1002;");
    // When
    CliRun run = fx.prepare();
    // Then: pre ran first (dataset then overwrote its effect); post ran last
    assertThat(run.exitCode()).isZero();
    assertThat(fx.value("SELECT STATUS FROM CUSTOMER WHERE CUSTOMER_ID = 1001"))
        .isEqualTo("ACTIVE");
    assertThat(fx.value("SELECT STATUS FROM CUSTOMER WHERE CUSTOMER_ID = 1002")).isEqualTo("POST");
  }

  @Test
  void emptyAndCommentOnlyHooksAreAccepted() {
    // Spec: README.md > idb-prepare (SQL hooks; idb-init creates them empty)
    // Given
    fx.write("CRM.pre.sql", "");
    fx.write("CRM.post.sql", "-- nothing to run yet\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isZero();
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("2");
  }

  @Test
  void sqlHooksSupportSemicolonsInsideLiteralsAndComments() {
    // Spec: README.md > idb-prepare (SQL hooks)
    // Given
    fx.write(
        "CRM.post.sql",
        "-- a comment; with a semicolon\n"
            + "UPDATE CUSTOMER SET NAME = 'a;b' /* x; y */ WHERE CUSTOMER_ID = 1001;\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isZero();
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1001")).isEqualTo("a;b");
  }

  private static List<String> plain(String script) {
    return SqlScript.statements(script).stream().map(SqlScript.Statement::sql).toList();
  }

  @Test
  void sqlScriptParsesConditionalDirectivesAndKeepsOtherComments() {
    // Spec: README.md > Conditional statements
    var statements =
        SqlScript.statements(
            "-- note\n-- idb:skip-if SELECT 1 FROM t WHERE a = 'x;y';\n/* hint */ INSERT INTO t VALUES (1);\n"
                + "-- idb:run-if   SELECT 2 FROM t\nDELETE FROM t;\nDROP TABLE t;");
    assertThat(statements).hasSize(3);
    assertThat(statements.get(0).sql()).isEqualTo("-- note\n\n/* hint */ INSERT INTO t VALUES (1)");
    assertThat(statements.get(0).guard())
        .isEqualTo(new SqlScript.Guard(false, "SELECT 1 FROM t WHERE a = 'x;y'"));
    assertThat(statements.get(1).sql()).isEqualTo("DELETE FROM t");
    assertThat(statements.get(1).guard()).isEqualTo(new SqlScript.Guard(true, "SELECT 2 FROM t"));
    assertThat(statements.get(2).guard()).isNull();
    // other idb-looking text is only a directive as a line comment starting with idb:
    assertThat(SqlScript.statements("/* idb:run-if x */ SELECT 1;").get(0).guard()).isNull();
    assertThat(SqlScript.statements("SELECT 'idb:run-if x';").get(0).guard()).isNull();
  }

  @Test
  void sqlScriptRejectsMalformedDirectives() {
    // Spec: README.md > Conditional statements (a typo must not run a statement unconditionally)
    for (String bad :
        List.of(
            "-- idb:runif SELECT 1\nSELECT 2;",
            "-- idb:run-if\nSELECT 2;",
            "-- idb:run-if SELECT 1\n-- idb:skip-if SELECT 1\nSELECT 2;",
            "-- idb:run-if SELECT 1\n;SELECT 2;",
            "-- idb:run-if SELECT 1\n",
            "SELECT 2 -- idb:run-if SELECT 1\n;")) {
      assertThatThrownBy(() -> SqlScript.statements(bad))
          .as(bad)
          .isInstanceOf(InitiumDbException.class);
    }
  }

  @Test
  void sqlScriptSplitsStatementsAndRejectsUnterminatedLiterals() {
    // Spec: README.md > idb-prepare (SQL hooks)
    assertThat(plain("SELECT 1; ;SELECT 'a;b';\n-- end;"))
        .isEqualTo(List.of("SELECT 1", "SELECT 'a;b'"));
    assertThatThrownBy(() -> plain("SELECT 'oops;")).isInstanceOf(InitiumDbException.class);
  }

  @Test
  void sqlScriptKeepsCommentsInsideStatementsAndDropsCommentOnlyChunks() {
    // Spec: README.md > idb-prepare (SQL hooks keep their comments, e.g. optimizer hints)
    assertThat(
            plain(
                "-- header; kept\nSELECT /*+ FIRST_ROWS(1) */ 1 FROM t; -- tail\n/* only a comment */"))
        .isEqualTo(List.of("-- header; kept\nSELECT /*+ FIRST_ROWS(1) */ 1 FROM t"));
    assertThat(plain("-- nothing\n/* here */\n")).isEmpty();
  }

  @Test
  void sqlScriptKeepsSemicolonsAndEscapedQuotesInsideQuotedIdentifiers() {
    // Spec: README.md > idb-prepare (SQL hooks); "SQL identifiers and quoting"
    assertThat(plain("SELECT \"a;b\" FROM t; SELECT \"x\"\";y\" FROM t;"))
        .isEqualTo(List.of("SELECT \"a;b\" FROM t", "SELECT \"x\"\";y\" FROM t"));
    assertThatThrownBy(() -> plain("SELECT \"oops;"))
        .isInstanceOf(InitiumDbException.class)
        .hasMessageContaining("quoted identifier");
  }

  @Test
  void aQuotedIdentifierWithASemicolonWorksInAHook() {
    // Spec: README.md > idb-prepare (SQL hooks)
    // Given: a column alias containing a semicolon, inside a statement
    fx.write(
        "CRM.post.sql",
        "UPDATE CUSTOMER SET NAME = (SELECT MAX(NAME) AS \"a;b\" FROM CUSTOMER)"
            + " WHERE CUSTOMER_ID = 1001;\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1001")).isEqualTo("New Two");
  }

  @Test
  void aFailingPostSqlKeepsTheDatasetAlreadyApplied() {
    // Spec: README.md > idb-prepare (hooks run in autocommit; failure stops the run)
    // Given
    fx.write(
        "CRM.post.sql", "-- first a comment\n/* and a block */\nUPDATE NO_SUCH_TABLE SET X = 1;");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("post hook statement 1 failed").contains("UPDATE NO_SUCH_TABLE");
    assertThat(run.err()).contains("[SQL: UPDATE NO_SUCH_TABLE SET X = 1]");
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("2");
  }

  @Test
  void aFailingTableKeepsTheTablesAndPreSqlBeforeItAndARerunConverges() {
    // Spec: README.md > idb-prepare (the dataset is committed in batches; re-running recovers)
    // and DEC-022
    // Given: an idempotent preSql inserts a row; the dataset's second table references a
    // missing customer
    fx.write(
        "CRM.pre.sql",
        "DELETE FROM CUSTOMER WHERE CUSTOMER_ID = 9000;\n"
            + "INSERT INTO CUSTOMER VALUES (9000, 'Pre', 'ACTIVE');");
    fx.write(
        "CRM.dataset.xml",
        "<dataset>\n"
            + "  <CUSTOMER CUSTOMER_ID=\"1001\" NAME=\"New One\" STATUS=\"ACTIVE\"/>\n"
            + "  <ACCOUNT ACCOUNT_ID=\"2001\" CUSTOMER_ID=\"1999\" BALANCE=\"5\"/>\n"
            + "  <ACCOUNT ACCOUNT_ID=\"2002\" CUSTOMER_ID=\"1001\" BALANCE=\"6\"/>\n"
            + "</dataset>\n");
    // When
    CliRun failed = fx.prepare();
    // Then: the customer table stays committed; nothing of the failing table does
    assertThat(failed.exitCode()).isEqualTo(1);
    assertThat(failed.err()).contains("ACCOUNT");
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("2");
    assertThat(fx.value("SELECT COUNT(*) FROM ACCOUNT")).isEqualTo("0");

    // When: the dataset is corrected and the whole command runs again
    fx.write(
        "CRM.dataset.xml",
        "<dataset>\n"
            + "  <CUSTOMER CUSTOMER_ID=\"1001\" NAME=\"New One\" STATUS=\"ACTIVE\"/>\n"
            + "  <ACCOUNT ACCOUNT_ID=\"2001\" CUSTOMER_ID=\"1001\" BALANCE=\"5\"/>\n"
            + "  <ACCOUNT ACCOUNT_ID=\"2002\" CUSTOMER_ID=\"1001\" BALANCE=\"6\"/>\n"
            + "</dataset>\n");
    CliRun rerun = fx.prepare();
    // Then
    assertThat(rerun.exitCode()).as(rerun.err()).isZero();
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("2");
    assertThat(fx.value("SELECT SUM(BALANCE) FROM ACCOUNT")).isEqualTo("11.00");
  }

  @Test
  void aFailingStepStopsTheRunButEarlierStepsStayCommitted() {
    // Spec: README.md > idb-prepare (no distributed transaction)
    // Given: alias 1 is valid, alias 2 fails
    fx.write("BILLING.dataset.xml", DATASET);
    fx.write("BILLING.post.sql", "UPDATE NO_SUCH_TABLE SET X = 1;");
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n"
            + "  CRM:\n    engine: postgresql\n    jdbcUrl: \""
            + fx.url
            + "\"\n    username: \"sa\"\n"
            + "  BILLING:\n    engine: postgresql\n    jdbcUrl: \""
            + fx.url
            + "\"\n    username: \"sa\"\n");
    fx.writeCase("version: 1\ndatabases:\n  - alias: CRM\n  - alias: BILLING\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.out()).contains("Alias CRM (dev) 1 of 2: prepared");
    assertThat(run.err()).contains("Alias BILLING (dev) 2 of 2");
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("2");
  }

  @Test
  void prepareFailsWhenTheDatasetFileIsMissing() throws IOException {
    // Spec: README.md > Errors, repeatability and observability
    // Given
    Files.delete(fx.path("CRM.dataset.xml"));
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Dataset not found");
  }

  @Test
  void conditionalStatementsRunOnlyWhenTheirGuardAllows() {
    // Spec: README.md > Conditional statements (-- idb:run-if / -- idb:skip-if)
    // Given: the dataset leaves CUSTOMER 1001 present and 1002 absent; hooks are non-idempotent
    fx.write(
        "CRM.post.sql",
        "-- idb:run-if SELECT 1 FROM CUSTOMER WHERE CUSTOMER_ID = 1001\n"
            + "INSERT INTO ACCOUNT VALUES (3001, 1001, 1);\n"
            + "-- idb:run-if SELECT 1 FROM CUSTOMER WHERE CUSTOMER_ID = 4242\n"
            + "INSERT INTO ACCOUNT VALUES (3002, 1001, 1);\n"
            + "-- idb:skip-if SELECT 1 FROM ACCOUNT WHERE ACCOUNT_ID = 3001;\n"
            + "INSERT INTO ACCOUNT VALUES (3003, 1001, 1);\n"
            + "-- idb:skip-if SELECT 1 FROM CUSTOMER WHERE CUSTOMER_ID = 4242\n"
            + "INSERT INTO ACCOUNT VALUES (3004, 1001, 1);\n"
            + "INSERT INTO ACCOUNT VALUES (3005, 1001, 1);\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(
            fx.value(
                "SELECT LISTAGG(ACCOUNT_ID, ',') WITHIN GROUP (ORDER BY ACCOUNT_ID)"
                    + " FROM ACCOUNT WHERE ACCOUNT_ID >= 3000"))
        .isEqualTo("3001,3004,3005");
  }

  @Test
  void aMalformedOrDanglingDirectiveFailsBeforeAnythingRuns() {
    // Spec: README.md > Conditional statements (a typo must never run a statement unconditionally)
    // Given
    fx.write("CRM.pre.sql", "INSERT INTO CUSTOMER VALUES (9000, 'Pre', 'ACTIVE');");
    fx.write(
        "CRM.post.sql", "-- idb:runif SELECT 1\nINSERT INTO CUSTOMER VALUES (9001, 'P', 'X');\n");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Unknown directive 'idb:runif'");
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("0");
  }

  @Test
  void prepareUsesThePasswordFromTheEncryptedSecretsFile() {
    // Spec: README.md > Local secrets
    // Given: the password only lives, encrypted, in the secrets file
    fx.write("../cfg/dev.secrets.json", "{\"CRM\": \"" + Fixture.PASSWORD + "\"}");
    CliRun crypt =
        CliRun.crypt(
            Map.of(), fx.home, "--environment", "dev", "--config-dir", fx.configDir.toString());
    // When
    CliRun run = CliRun.prepare(Map.of(), fx.home, fx.prepareArgs());
    // Then
    assertThat(crypt.exitCode()).isZero();
    assertThat(run.exitCode()).isZero();
    assertThat(fx.value("SELECT COUNT(*) FROM CUSTOMER")).isEqualTo("2");
  }

  @Test
  void prepareEncryptsCleartextSecretsOnTheFlyAndStillConnects() throws Exception {
    // Spec: README.md > Local secrets (cleartext values are encrypted when a command finds them)
    // Given
    fx.write("../cfg/dev.secrets.json", "{\"CRM\": \"" + Fixture.PASSWORD + "\"}");
    // When
    CliRun run = CliRun.prepare(Map.of(), fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("../cfg/dev.secrets.json"))
        .doesNotContain("\"" + Fixture.PASSWORD + "\"")
        .contains("enc:v1:");
    assertThat(run.err()).contains("encrypted");
  }

  @Test
  void prepareFailsWithoutCreatingAMasterKeyWhenSecretsAreEncryptedButNoKeyExists() {
    // Spec: README.md > Local secrets
    // Given
    String token = SecretCipher.encrypt(Fixture.PASSWORD, new byte[32]);
    fx.write("../cfg/dev.secrets.json", "{\"CRM\": \"" + token + "\"}");
    // When
    CliRun run = CliRun.prepare(Map.of(), fx.home, fx.prepareArgs());
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("No master key");
    assertThat(MasterKey.keyPath(fx.home)).doesNotExist();
  }

  @Test
  void prepareRequiresTheCaseAndEnvironmentOptions() {
    // Spec: README.md > Commands
    // When
    CliRun run = CliRun.prepare(Map.of(), fx.home, "--environment", "dev");
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("--case").contains("Usage:");
  }
}

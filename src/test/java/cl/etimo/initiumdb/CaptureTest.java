package cl.etimo.initiumdb;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Contract: README.md > "idb-capture". */
class CaptureTest {

  @TempDir Path tmp;
  Fixture fx;

  @AfterEach
  void renameTheCaseBeforeCleanup() throws IOException {
    Fixture.renameBeforeCleanup(tmp.resolve("project"));
  }

  @BeforeEach
  void setUp() {
    fx = new Fixture(tmp);
    fx.sql(
        "INSERT INTO CUSTOMER VALUES (1001, 'Demo One', 'ACTIVE')",
        "INSERT INTO CUSTOMER VALUES (1002, 'Demo Two', 'ACTIVE')",
        "INSERT INTO CUSTOMER VALUES (1003, 'Not Selected', 'ACTIVE')",
        "INSERT INTO ACCOUNT VALUES (2001, 1001, 50000)");
  }

  @Test
  void capturedDatasetContainsOnlyTheSelectedRows() {
    // Spec: README.md > idb-capture (step 3-4)
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isZero();
    String dataset = fx.read("CRM.dataset.xml");
    assertThat(dataset).contains("Demo One").contains("Demo Two").doesNotContain("Not Selected");
    assertThat(dataset).contains("ACCOUNT_ID=\"2001\"");
  }

  @Test
  void captureReportsTheDatasetTotalAndTheStepSummaryAsPrepareDoes() {
    // Spec: README.md > idb-capture (a dataset line and an alias line with tables and rows)
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(run.out())
        .containsPattern("  dataset: \\d+ row\\(s\\) in \\d+\\.\\d\\d s")
        .containsPattern("captured \\d+ table\\(s\\), \\d+ row\\(s\\) into .* in \\d+\\.\\d\\d s");
  }

  @Test
  void capturedDatasetDeclaresEveryColumnEvenWhenAllValuesAreNull() {
    // Spec: README.md > Captured dataset (Flat XML omits NULLs, so columns are declared)
    // Given
    fx.sql("UPDATE CUSTOMER SET STATUS = NULL");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml"))
        .contains("<!ATTLIST CUSTOMER CUSTOMER_ID CDATA #IMPLIED NAME CDATA #IMPLIED STATUS")
        .doesNotContain("STATUS=");
  }

  @Test
  void capturedDatasetPreservesConfiguredTableOrder() {
    // Spec: README.md > Captured dataset (table order)
    // Given: ACCOUNT is configured before CUSTOMER
    fx.write("CRM.queries.yml", "tables:\n  - name: ACCOUNT\n  - name: CUSTOMER\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isZero();
    String dataset = fx.read("CRM.dataset.xml");
    assertThat(dataset.indexOf("<ACCOUNT")).isPositive().isLessThan(dataset.indexOf("<CUSTOMER"));
  }

  @Test
  void aTableWithoutWhereIsCapturedWholeAndKeepsTheConfiguredName() {
    // Spec: README.md > Capture queries (where optional, absent means the whole table)
    // Given
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n  - name: ACCOUNT\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml")).contains("Not Selected").contains("ACCOUNT_ID=\"2001\"");
  }

  @Test
  void captureOfAnEmptyResultStillSucceeds() {
    // Spec: README.md > idb-capture
    // Given
    fx.sql("DELETE FROM ACCOUNT");
    fx.write("CRM.queries.yml", "tables:\n  - name: ACCOUNT\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isZero();
    assertThat(fx.path("CRM.dataset.xml")).exists();
  }

  @Test
  void failedCaptureKeepsTheExistingDataset() {
    // Spec: README.md > Errors, repeatability and observability
    // Given
    fx.write("CRM.dataset.xml", "<dataset><CUSTOMER CUSTOMER_ID=\"1\"/></dataset>");
    fx.write(
        "CRM.queries.yml",
        "tables:\n  - name: CUSTOMER\n  - name: ACCOUNT\n    where: NO_SUCH_COLUMN = 1\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(fx.read("CRM.dataset.xml"))
        .isEqualTo("<dataset><CUSTOMER CUSTOMER_ID=\"1\"/></dataset>");
    assertThat(run.err()).contains("Alias CRM (dev) 1 of 1");
    assertThat(run.err())
        .contains("Table 'ACCOUNT' query failed")
        .contains("SELECT * FROM \"ACCOUNT\" WHERE ( NO_SUCH_COLUMN = 1 )");
  }

  @Test
  void captureRejectsATableWithoutPrimaryKeyNamingItAndKeepsTheDataset() {
    // Spec: README.md > idb-capture (a table needs a primary key or a declared key), DEC-023 and
    // DEC-027
    // Given: a keyless table after a valid one, and an existing good dataset
    fx.sql("CREATE TABLE AUDIT_LOG (MESSAGE VARCHAR(30))", "INSERT INTO AUDIT_LOG VALUES ('x')");
    fx.write("CRM.dataset.xml", "<dataset><CUSTOMER CUSTOMER_ID=\"1\"/></dataset>");
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n  - name: AUDIT_LOG\n");
    // When
    CliRun run = fx.capture();
    // Then: no table is written, so the previous dataset stays as it was
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err())
        .contains("Alias CRM (dev) 1 of 1")
        .contains("Table 'AUDIT_LOG' has no primary key")
        .contains("as 'key' in CRM.queries.yml");
    assertThat(run.out()).doesNotContain("CUSTOMER:");
    assertThat(fx.read("CRM.dataset.xml"))
        .isEqualTo("<dataset><CUSTOMER CUSTOMER_ID=\"1\"/></dataset>");
  }

  @Test
  void aTableWithoutPrimaryKeyIsCapturedWithItsDeclaredKeyInKeyOrder() {
    // Spec: README.md > Capture queries (key) and DEC-027
    // Given: a keyless table, its rows inserted out of key order, duplicates included
    fx.sql(
        "CREATE TABLE AUDIT_LOG (SEQ INT, MESSAGE VARCHAR(30))",
        "INSERT INTO AUDIT_LOG VALUES (3, 'third')",
        "INSERT INTO AUDIT_LOG VALUES (1, 'first')",
        "INSERT INTO AUDIT_LOG VALUES (2, 'second')",
        "INSERT INTO AUDIT_LOG VALUES (1, 'first')");
    fx.write("CRM.queries.yml", "tables:\n  - name: AUDIT_LOG\n    key: SEQ\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(run.out()).contains("AUDIT_LOG: 4 row(s)");
    String dataset = fx.read("CRM.dataset.xml");
    assertThat(dataset.indexOf("\"second\""))
        .isGreaterThan(dataset.lastIndexOf("\"first\""))
        .isLessThan(dataset.indexOf("\"third\""));
  }

  @Test
  void rowsAreCapturedInPrimaryKeyOrderWithinTheWhereScope() {
    // Spec: README.md > Capture queries (where, rows ordered by key)
    // Given: inserted out of order
    fx.sql("INSERT INTO CUSTOMER VALUES (999, 'Before', 'ACTIVE')");
    fx.write(
        "CRM.queries.yml",
        "tables:\n  - name: CUSTOMER\n    where: |\n      STATUS = 'ACTIVE' -- every active one\n");
    // When
    CliRun run = fx.capture();
    // Then: the where may end with a line comment
    assertThat(run.exitCode()).as(run.err()).isZero();
    String dataset = fx.read("CRM.dataset.xml");
    assertThat(dataset.indexOf("Before")).isNotNegative().isLessThan(dataset.indexOf("Demo One"));
  }

  @Test
  void aQueriesFileWithSqlIsRejectedNamingTheTableAndTheReplacement() {
    // Spec: README.md > Capture queries ('sql' was removed) and DEC-027
    // Given
    fx.write("CRM.dataset.xml", "<dataset/>");
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n    sql: SELECT * FROM CUSTOMER\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err())
        .contains("Table 'CUSTOMER'")
        .contains("'sql' is no longer supported")
        .contains("where: x");
    assertThat(fx.read("CRM.dataset.xml")).isEqualTo("<dataset/>");
  }

  @Test
  void aHintGoesRightAfterSelectAndLeavesTheCapturedScopeUnchanged() {
    // Spec: README.md > Capture queries (hint) and DEC-028
    // Given: a hint on a table selected by where
    fx.write(
        "CRM.queries.yml",
        "tables:\n  - name: CUSTOMER\n    where: CUSTOMER_ID IN (1001, 1002)\n"
            + "    hint: INDEX(CUSTOMER CUSTOMER_PK)\n");
    // When
    CliRun run = fx.capture();
    // Then: a database without that hint reads it as a comment and returns the same rows
    assertThat(run.exitCode()).as(run.err()).isZero();
    String dataset = fx.read("CRM.dataset.xml");
    assertThat(dataset).contains("Demo One").contains("Demo Two").doesNotContain("Not Selected");
  }

  @Test
  void theFailedQueryOfAHintedTableShowsTheHintAfterSelect() {
    // Spec: README.md > Capture queries (hint) and DEC-028; Errors (the failed statement is shown)
    // Given
    fx.write(
        "CRM.queries.yml",
        "tables:\n  - name: ACCOUNT\n    where: NO_SUCH_COLUMN = 1\n    hint: FULL(ACCOUNT)\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err())
        .contains("SELECT /*+ FULL(ACCOUNT) */ * FROM \"ACCOUNT\" WHERE ( NO_SUCH_COLUMN = 1 )");
  }

  @Test
  void aHintThatHoldsACommentDelimiterIsRejectedAndTheDatasetKept() {
    // Spec: README.md > Capture queries (hint: without '/*+' and '*/') and DEC-028
    for (String hint : new String[] {"'FULL(ACCOUNT) */ x'", "'/*+ FULL(ACCOUNT)'", "[FULL]"}) {
      // Given
      fx.write("CRM.dataset.xml", "<dataset/>");
      fx.write("CRM.queries.yml", "tables:\n  - name: ACCOUNT\n    hint: " + hint + "\n");
      // When
      CliRun run = fx.capture();
      // Then
      assertThat(run.exitCode()).as(hint).isEqualTo(1);
      assertThat(run.err()).as(hint).contains("'hint'");
      assertThat(fx.read("CRM.dataset.xml")).isEqualTo("<dataset/>");
    }
  }

  @Test
  void aKeyColumnThatIsNotInTheTableIsRejected() {
    // Spec: README.md > Capture queries (key)
    // Given
    fx.sql("CREATE TABLE AUDIT_LOG (SEQ INT, MESSAGE VARCHAR(30))");
    fx.write("CRM.queries.yml", "tables:\n  - name: AUDIT_LOG\n    key: [SEQ, CODE]\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("CODE").contains("AUDIT_LOG");
  }

  @Test
  void aTableWithAPrimaryKeyCannotDeclareAKey() {
    // Spec: README.md > Capture queries (key only for a table without a primary key) and DEC-027
    // Given: a table with a primary key, and a key that is the primary key or another column
    for (String key : new String[] {"CUSTOMER_ID", "NAME"}) {
      fx.write("CRM.dataset.xml", "<dataset/>");
      fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n    key: " + key + "\n");
      // When
      CliRun run = fx.capture();
      // Then: it fails naming the table, and the dataset is kept
      assertThat(run.exitCode()).as(key).isEqualTo(1);
      assertThat(run.err())
          .as(key)
          .contains("Table 'CUSTOMER' has a primary key")
          .contains("remove 'key'");
      assertThat(fx.read("CRM.dataset.xml")).isEqualTo("<dataset/>");
    }
  }

  @Test
  void aKeyThatLeavesOutAnIdentityColumnIsRejected() {
    // Spec: README.md > Capture queries (key) and DEC-027
    // Given: a table without a primary key whose identity column is not in the key
    fx.sql(
        "CREATE TABLE ENTRY (ID INT GENERATED BY DEFAULT AS IDENTITY, GRP INT, NOTE VARCHAR(10))");
    fx.write("CRM.dataset.xml", "<dataset/>");
    fx.write("CRM.queries.yml", "tables:\n  - name: ENTRY\n    key: GRP\n");
    // When
    CliRun run = fx.capture();
    // Then: it fails naming the column, and the dataset is kept
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Column 'ID' of table 'ENTRY' is assigned by the database");
    assertThat(fx.read("CRM.dataset.xml")).isEqualTo("<dataset/>");
  }

  @Test
  void aKeyColumnOfBinaryFloatingPointIsRejected() {
    // Spec: README.md > Capture queries (key column types) and DEC-027
    // Given
    fx.sql("CREATE TABLE READING (VAL DOUBLE PRECISION, NOTE VARCHAR(10))");
    fx.write("CRM.queries.yml", "tables:\n  - name: READING\n    key: VAL\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("VAL").contains("READING").contains("cannot be a key");
  }

  @Test
  void aTableWithKeyOrDeleteMustAppearOnce() {
    // Spec: README.md > Capture queries (key, delete)
    // Given
    fx.write(
        "CRM.queries.yml", "tables:\n  - name: CUSTOMER\n    delete: true\n  - name: CUSTOMER\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("CUSTOMER").contains("more than once");
  }

  @Test
  void deleteMustBeTrueOrFalse() {
    // Spec: README.md > Capture queries (delete)
    // Given
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n    delete: yes please\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("'delete'").contains("CUSTOMER");
  }

  @Test
  void namesThatAreNotValidXmlNamesAreStoredEncoded() {
    // Spec: README.md > "SQL identifiers and quoting" (names that are not XML names are encoded)
    // Given: a table and columns with a space, a leading digit and a colon; tax_x and Año are
    // valid XML names
    fx.sql(
        "CREATE TABLE \"Order Line\" (\"Line Id\" INT PRIMARY KEY, \"1st\" VARCHAR(10),"
            + " \"a:b\" VARCHAR(10), \"tax_x\" VARCHAR(10), \"Año\" INT)",
        "INSERT INTO \"Order Line\" VALUES (1, 'one', 'ab', 'tax', 2026)");
    fx.write("CRM.queries.yml", "tables:\n  - name: Order Line\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(run.out()).contains("Order Line: 1 row(s)");
    assertThat(fx.read("CRM.dataset.xml"))
        .contains("<Order_x0020_Line ")
        .contains("Line_x0020_Id=\"1\"")
        .contains("_x0031_st=\"one\"")
        .contains("a_x003A_b=\"ab\"")
        .contains("tax_x=\"tax\"")
        .contains("Año=\"2026\"")
        .contains("<!ATTLIST Order_x0020_Line Line_x0020_Id CDATA #IMPLIED")
        .contains(
            "<dataset idb-encoded=\"Order_x0020_Line Order_x0020_Line/Line_x0020_Id"
                + " Order_x0020_Line/_x0031_st Order_x0020_Line/a_x003A_b\">")
        .doesNotContain("\"Order Line\"");
  }

  @Test
  void aNameWithEscapeLikeTextBeyondUnicodeIsAValidNameStoredAsWritten() {
    // Spec: README.md > "SQL identifiers and quoting" (valid XML names are stored as written)
    // Given: eight hex digits that are not a Unicode code point
    fx.sql(
        "CREATE TABLE NOTE (ID INT PRIMARY KEY, \"a_xFFFFFFFF_b\" VARCHAR(20))",
        "INSERT INTO NOTE VALUES (1, 'Demo One')");
    fx.write("CRM.queries.yml", "tables:\n  - name: NOTE\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml"))
        .contains("a_xFFFFFFFF_b=\"Demo One\"")
        .doesNotContain("idb-encoded");
  }

  @Test
  void aDatasetWhoseNamesAreAllXmlNamesListsNoEncodedNames() {
    // Spec: README.md > "SQL identifiers and quoting" (only encoded names are listed)
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml")).contains("<dataset>").doesNotContain("idb-encoded");
  }

  @Test
  void aNameThatLooksLikeAnEscapeIsStoredSoItReadsBackAsWritten() {
    // Spec: README.md > "SQL identifiers and quoting" (a name holding an escape is encoded)
    // Given: a column whose real name already contains the text of an escape
    fx.sql(
        "CREATE TABLE NOTE (ID INT PRIMARY KEY, \"a_x0020_b\" VARCHAR(20))",
        "INSERT INTO NOTE VALUES (1, 'Demo One')");
    fx.write("CRM.queries.yml", "tables:\n  - name: NOTE\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml"))
        .contains("a_x005F_x0020_b=\"Demo One\"")
        .contains("idb-encoded=\"NOTE/a_x005F_x0020_b\"")
        .doesNotContain(" a_x0020_b=");
  }

  @Test
  void captureFailsWhenTheQueriesFileIsMissing() throws IOException {
    // Spec: README.md > Case configuration (queries used by idb-capture)
    // Given
    Files.delete(fx.path("CRM.queries.yml"));
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Queries file not found");
  }

  @Test
  void captureFailsForAnAliasMissingFromTheEnvironment() {
    // Spec: README.md > Environment configuration
    // Given
    fx.writeCase("version: 1\ndatabases:\n  - alias: BILLING\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("'BILLING'");
  }

  @Test
  void captureNeverPrintsThePasswordOrTheJdbcUrl() {
    // Spec: README.md > Connections and secrets (secrets must not appear in logs)
    // When: wrong password
    CliRun run =
        CliRun.capture(
            java.util.Map.of("IDB_DEV_CRM_PASSWORD", "p4ssw0rd-xyz"), fx.home, fx.args());
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.out() + run.err()).doesNotContain("p4ssw0rd-xyz").doesNotContain(fx.url);
  }

  @Test
  void captureExplainsWhereToPutAMissingJdbcDriverWithoutPrintingTheUrl() {
    // Spec: README.md > Installation (JDBC drivers are provided by the user)
    // Given: a JDBC URL whose driver is not on the classpath
    String url = "jdbc:nodriver://secret-host:1521/service";
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  CRM:\n    engine: postgresql\n    jdbcUrl: \""
            + url
            + "\"\n    username: \"sa\"\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("No JDBC driver").contains("'drivers' folder");
    assertThat(run.out() + run.err()).doesNotContain("secret-host");
  }

  @Test
  void captureRejectsAJdbcUrlWithoutTheJdbcPrefixWithoutPrintingIt() {
    // Spec: README.md > Environment configuration (jdbcUrl)
    // Given
    fx.writeEnvironment(
        "version: 1\nenvironment: dev\ndatabases:\n  CRM:\n    engine: postgresql\n    jdbcUrl:"
            + " \"postgresql://secret-host/db\"\n    username: \"sa\"\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("must start with 'jdbc:'");
    assertThat(run.out() + run.err()).doesNotContain("secret-host");
  }

  @Test
  void captureFailsWhenNoPasswordIsAvailable() {
    // Spec: README.md > Local secrets
    // When: no env var and no secrets file
    CliRun run = CliRun.capture(java.util.Map.of(), fx.home, fx.args());
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Secrets file not found");
  }
}

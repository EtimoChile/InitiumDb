package cl.etimo.initiumdb;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Contract: README.md > "idb-capture". */
class CaptureTest {

  @TempDir Path tmp;
  Fixture fx;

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
    fx.write(
        "CRM.queries.yml",
        "tables:\n  - name: ACCOUNT\n    sql: SELECT * FROM ACCOUNT\n"
            + "  - name: CUSTOMER\n    sql: SELECT * FROM CUSTOMER ORDER BY CUSTOMER_ID\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isZero();
    String dataset = fx.read("CRM.dataset.xml");
    assertThat(dataset.indexOf("<ACCOUNT")).isPositive().isLessThan(dataset.indexOf("<CUSTOMER"));
  }

  @Test
  void aTableWithoutSqlIsCapturedWholeAndKeepsTheConfiguredName() {
    // Spec: README.md > Capture queries (sql optional, defaults to SELECT * FROM "<name>")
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
    fx.write("CRM.queries.yml", "tables:\n  - name: ACCOUNT\n    sql: SELECT * FROM ACCOUNT\n");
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
        "tables:\n  - name: CUSTOMER\n    sql: SELECT * FROM CUSTOMER\n"
            + "  - name: ACCOUNT\n    sql: SELECT * FROM NO_SUCH_TABLE\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(fx.read("CRM.dataset.xml"))
        .isEqualTo("<dataset><CUSTOMER CUSTOMER_ID=\"1\"/></dataset>");
    assertThat(run.err()).contains("Alias CRM (dev) 1 of 1");
    assertThat(run.err())
        .contains("Table 'ACCOUNT' query failed")
        .contains("SELECT * FROM NO_SUCH_TABLE");
  }

  @Test
  void captureRejectsATableWithoutPrimaryKeyNamingItAndKeepsTheDataset() {
    // Spec: README.md > idb-capture (every captured table needs a primary key) and DEC-023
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
        .contains("CRM.queries.yml");
    assertThat(run.out()).doesNotContain("CUSTOMER:");
    assertThat(fx.read("CRM.dataset.xml"))
        .isEqualTo("<dataset><CUSTOMER CUSTOMER_ID=\"1\"/></dataset>");
  }

  @Test
  void captureRejectsATableNameThatPrepareCouldNotFind() {
    // Spec: README.md > idb-capture (the table name is where idb-prepare applies the rows) and
    // DEC-023
    // Given: the query reads an existing table under a name that is not a table
    fx.write("CRM.queries.yml", "tables:\n  - name: CLIENT\n    sql: SELECT * FROM CUSTOMER\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Table 'CLIENT' not found");
    assertThat(Files.exists(fx.path("CRM.dataset.xml"))).isFalse();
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
    fx.write(
        "CRM.queries.yml",
        "tables:\n  - name: CUSTOMER\n"
            + "    sql: SELECT CUSTOMER_ID, NAME AS \"a_xFFFFFFFF_b\" FROM CUSTOMER"
            + " WHERE CUSTOMER_ID = 1001\n");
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
    fx.write(
        "CRM.queries.yml",
        "tables:\n  - name: CUSTOMER\n"
            + "    sql: SELECT CUSTOMER_ID, NAME AS \"a_x0020_b\" FROM CUSTOMER"
            + " WHERE CUSTOMER_ID = 1001\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml"))
        .contains("a_x005F_x0020_b=\"Demo One\"")
        .contains("idb-encoded=\"CUSTOMER/a_x005F_x0020_b\"")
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
        CliRun.capture(java.util.Map.of("IDB_CREDENTIAL_CRM", "p4ssw0rd-xyz"), fx.home, fx.args());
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
  void captureFailsWhenNoCredentialIsAvailable() {
    // Spec: README.md > Local secrets
    // When: no env var and no secrets file
    CliRun run = CliRun.capture(java.util.Map.of(), fx.home, fx.args());
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("Secrets file not found");
  }
}

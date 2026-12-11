package cl.etimo.initiumdb;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contract: README.md > "Captured dataset" (values of each type come back unchanged). The engine
 * containers cover every type per engine; this class keeps the time-zone rules in the default
 * build.
 */
class DatasetTypesTest {

  /** Clocks in America/Santiago jumped from 2024-09-08 00:00 to 01:00. */
  private static final String SANTIAGO = "America/Santiago";

  private static final String QUERIES = "tables:\n  - name: EVENT\n";

  @TempDir Path tmp;
  Fixture fx;

  @AfterEach
  void renameTheCaseBeforeCleanup() throws IOException {
    Fixture.renameBeforeCleanup(tmp.resolve("project"));
  }

  TimeZone previous;

  @BeforeEach
  void setUp() {
    previous = TimeZone.getDefault();
    fx = new Fixture(tmp);
    fx.sql("CREATE TABLE EVENT (ID INT PRIMARY KEY, AT TIMESTAMP(6))");
    fx.write("CRM.queries.yml", QUERIES);
  }

  @AfterEach
  void restoreZone() {
    TimeZone.setDefault(previous);
  }

  @Test
  void aTimestampThatDoesNotExistInTheLocalTimeZoneIsNotShifted() {
    // Spec: README.md > Captured dataset (a timestamp without time zone is kept as written)
    // Given: the machine runs in a zone where 00:30 that day does not exist
    TimeZone.setDefault(TimeZone.getTimeZone(SANTIAGO));
    fx.sql("INSERT INTO EVENT VALUES (1, TIMESTAMP '2024-09-08 00:30:00')");
    assertThat(fx.capture().exitCode()).isZero();
    fx.sql("DELETE FROM EVENT");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml")).contains("AT=\"2024-09-08 00:30:00.0\"");
    assertThat(fx.value("SELECT CAST(AT AS VARCHAR) FROM EVENT WHERE ID = 1"))
        .isEqualTo("2024-09-08 00:30:00");
  }

  @Test
  void timestampsAreWrittenInTheFormatOfEarlierDatasets() {
    // Spec: README.md > Captured dataset (datasets written by earlier versions stay valid)
    // Given
    fx.sql(
        "INSERT INTO EVENT VALUES (1, TIMESTAMP '2024-03-15 13:45:07.123456')",
        "INSERT INTO EVENT VALUES (2, TIMESTAMP '2024-03-15 13:45:07.5')");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml"))
        .contains("AT=\"2024-03-15 13:45:07.123456\"")
        .contains("AT=\"2024-03-15 13:45:07.5\"");
  }

  @Test
  void handWrittenTimestampsInOtherFormsStillLoad() {
    // Spec: README.md > Captured dataset (datasets written by hand still load)
    // Given: no fraction, an ISO 'T', and a date alone
    fx.write(
        "CRM.dataset.xml",
        "<dataset><EVENT ID=\"1\" AT=\"2024-03-15 13:45:07\"/><EVENT ID=\"2\""
            + " AT=\"2024-03-15T13:45\"/><EVENT ID=\"3\" AT=\"2024-03-15\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT CAST(AT AS VARCHAR) FROM EVENT WHERE ID = 1"))
        .isEqualTo("2024-03-15 13:45:07");
    assertThat(fx.value("SELECT CAST(AT AS VARCHAR) FROM EVENT WHERE ID = 2"))
        .isEqualTo("2024-03-15 13:45:00");
    assertThat(fx.value("SELECT CAST(AT AS VARCHAR) FROM EVENT WHERE ID = 3"))
        .isEqualTo("2024-03-15 00:00:00");
  }

  @Test
  void textWithCharactersXmlCannotHoldIsStoredEscapedAndRoundTrips() {
    // Spec: README.md > Captured dataset (text XML 1.0 cannot hold is stored escaped)
    // Given: ESC after non-BMP text, U+0001 and U+FFFF, and a row of the same column stored as is
    fx.sql(
        "INSERT INTO CUSTOMER VALUES (1001, 'Ana 😀' || CHAR(27) || 'x', 'OK')",
        "INSERT INTO CUSTOMER VALUES (1002, CHAR(1) || 'a_b' || CHAR(65535), 'OK')",
        "INSERT INTO CUSTOMER VALUES (1003, 'plain', 'OK')");
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n");
    assertThat(fx.capture().exitCode()).isZero();
    fx.sql("DELETE FROM CUSTOMER");
    // When
    CliRun run = fx.prepare();
    // Then: only the column that needed it is listed, and every value comes back unchanged
    assertThat(fx.read("CRM.dataset.xml"))
        .contains("<dataset idb-encoded-values=\"CUSTOMER/NAME\">")
        .contains("NAME=\"Ana 😀_x001B_x\"")
        .doesNotContain("&#55357;")
        .contains("NAME=\"_x0001_a_b_xFFFF_\"")
        .contains("NAME=\"plain\"");
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1001"))
        .isEqualTo("Ana 😀\u001Bx");
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1002"))
        .isEqualTo("\u0001a_b\uFFFF");
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1003")).isEqualTo("plain");
  }

  @Test
  void textThatLooksLikeAnEscapeIsStoredSoItReadsBackAsWritten() {
    // Spec: README.md > Captured dataset (text holding an escape is stored escaped too)
    // Given: text holding the escape of U+0001 and the escape of a letter, but no control character
    fx.sql("INSERT INTO CUSTOMER VALUES (1001, 'a_x0001_b_x0041_', 'OK')");
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n");
    assertThat(fx.capture().exitCode()).isZero();
    fx.sql("DELETE FROM CUSTOMER");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(fx.read("CRM.dataset.xml"))
        .contains("idb-encoded-values=\"CUSTOMER/NAME\"")
        .contains("NAME=\"a_x005F_x0001_b_x005F_x0041_\"");
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1001"))
        .isEqualTo("a_x0001_b_x0041_");
  }

  @Test
  void aDatasetWithoutEscapedTextListsNoEscapedColumns() {
    // Spec: README.md > Captured dataset (only columns holding escaped text are listed)
    // Given: text with tabs, line breaks, markup and a lower-case escape-like sequence
    fx.sql("INSERT INTO CUSTOMER VALUES (1001, 'a' || CHAR(9) || CHAR(10) || '<&> _x00e9_', 'OK')");
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n");
    // When
    CliRun run = fx.capture();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml")).doesNotContain("idb-encoded-values").contains("_x00e9_");
  }

  @Test
  void textWithCharactersOutsideTheBasicPlaneRoundTrips() {
    // Spec: README.md > Captured dataset (values of each type come back unchanged)
    // Given: emoji and musical symbols, plus text that looks like the references to their halves
    fx.sql("INSERT INTO CUSTOMER VALUES (1001, 'Ana 😀 𝄞 &#55357;&#56832;', 'OK')");
    fx.write("CRM.queries.yml", "tables:\n  - name: CUSTOMER\n");
    assertThat(fx.capture().exitCode()).isZero();
    fx.sql("DELETE FROM CUSTOMER");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1001"))
        .isEqualTo("Ana 😀 𝄞 &#55357;&#56832;");
  }

  @Test
  void largeTextFullOfMarkupCharactersRoundTrips() {
    // Spec: README.md > Captured dataset (values of each type come back unchanged)
    // Given: 200,000 characters that the dataset must escape (&amp; &lt; &gt; &quot; &apos;)
    fx.sql(
        "CREATE TABLE NOTE (ID INT PRIMARY KEY, BODY CLOB)",
        "INSERT INTO NOTE VALUES (1, REPEAT('<&>\"''', 40000))");
    fx.write("CRM.queries.yml", "tables:\n  - name: NOTE\n");
    assertThat(fx.capture().exitCode()).isZero();
    fx.sql("DELETE FROM NOTE");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT BODY FROM NOTE WHERE ID = 1")).isEqualTo("<&>\"'".repeat(40000));
  }

  @Test
  void aDatasetThatDeclaresAnEntityIsRejectedBeforeAnyRowIsApplied() {
    // Spec: README.md > Captured dataset (datasets may not declare entities)
    // Given: an entity that would expand into the stored name
    fx.sql("INSERT INTO CUSTOMER VALUES (1001, 'Before', 'OK')");
    fx.write(
        "CRM.dataset.xml",
        "<?xml version=\"1.0\"?><!DOCTYPE dataset [<!ENTITY big \"After\">]>"
            + "<dataset><CUSTOMER CUSTOMER_ID=\"1001\" NAME=\"&big;\" STATUS=\"OK\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("declares entity 'big'");
    assertThat(fx.value("SELECT NAME FROM CUSTOMER WHERE CUSTOMER_ID = 1001")).isEqualTo("Before");
  }

  @Test
  void floatingPointValuesThatADecimalCannotHoldRoundTrip() {
    // Spec: README.md > Captured dataset (values of each type come back unchanged)
    // Given: values that DBUnit's decimal conversion rejected or rounded
    fx.sql(
        "CREATE TABLE MEASURE (ID INT PRIMARY KEY, V DOUBLE PRECISION)",
        "INSERT INTO MEASURE VALUES (1, CAST('NaN' AS DOUBLE PRECISION)),"
            + " (2, CAST('-Infinity' AS DOUBLE PRECISION)), (3, 4.9E-324), (4, 0.1)");
    fx.write("CRM.queries.yml", "tables:\n  - name: MEASURE\n");
    String before = fx.value("SELECT LISTAGG(CAST(V AS VARCHAR), '|') FROM MEASURE");
    assertThat(fx.capture().exitCode()).isZero();
    fx.sql("DELETE FROM MEASURE");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.read("CRM.dataset.xml")).contains("V=\"NaN\"").contains("V=\"-Infinity\"");
    assertThat(fx.value("SELECT LISTAGG(CAST(V AS VARCHAR), '|') FROM MEASURE")).isEqualTo(before);
  }

  @Test
  void computedColumnsCapturedWithTheTableAreComputedAgain() {
    // Spec: README.md > Captured dataset (columns the database computes are not written)
    // Given: a capture of the whole table, then one row deleted and one changed
    fx.sql(
        "CREATE TABLE MEASURE (ID INT PRIMARY KEY, V INT, DOUBLED INT GENERATED ALWAYS AS (V * 2))",
        "INSERT INTO MEASURE (ID, V) VALUES (1, 21), (2, 4)");
    fx.write("CRM.queries.yml", "tables:\n  - name: MEASURE\n");
    assertThat(fx.capture().exitCode()).isZero();
    assertThat(fx.read("CRM.dataset.xml")).contains("DOUBLED=\"42\"");
    fx.sql("DELETE FROM MEASURE WHERE ID = 1", "UPDATE MEASURE SET V = 5 WHERE ID = 2");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).as(run.err()).isZero();
    assertThat(fx.value("SELECT LISTAGG(ID || ',' || V || ',' || DOUBLED, ' ') FROM MEASURE"))
        .isEqualTo("1,21,42 2,4,8");
  }

  @Test
  void aFloatingPointValueThatIsNotANumberFailsThePrepare() {
    // Spec: README.md > idb-prepare (exit successfully only if every alias completes)
    // Given
    fx.sql(
        "CREATE TABLE MEASURE (ID INT PRIMARY KEY, V DOUBLE PRECISION)",
        "INSERT INTO MEASURE VALUES (1, 2.5)");
    fx.write("CRM.dataset.xml", "<dataset><MEASURE ID=\"1\" V=\"NaNa\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(run.err()).contains("NaNa");
    assertThat(fx.value("SELECT CAST(V AS VARCHAR) FROM MEASURE WHERE ID = 1")).isEqualTo("2.5");
  }

  @Test
  void aTimestampThatIsNotADateFailsThePrepare() {
    // Spec: README.md > idb-prepare (exit successfully only if every alias completes)
    // Given
    fx.sql("INSERT INTO EVENT VALUES (1, TIMESTAMP '2024-01-01 00:00:00')");
    fx.write("CRM.dataset.xml", "<dataset><EVENT ID=\"1\" AT=\"yesterday\"/></dataset>");
    // When
    CliRun run = fx.prepare();
    // Then
    assertThat(run.exitCode()).isEqualTo(1);
    assertThat(fx.value("SELECT CAST(AT AS VARCHAR) FROM EVENT WHERE ID = 1"))
        .isEqualTo("2024-01-01 00:00:00");
  }
}

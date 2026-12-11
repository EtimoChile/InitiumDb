package cl.etimo.initiumdb.integration.oracle;

import static org.assertj.core.api.Assertions.assertThat;

import cl.etimo.initiumdb.integration.EngineScenario;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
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
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.oracle.OracleContainer;

/**
 * Contract: README.md > "Merge by key" (key order) and DEC-027, against an Oracle database whose
 * character set is single-byte. There, {@code CHAR} and {@code VARCHAR2} sort by the bytes of
 * WE8MSWIN1252, which differ from Unicode code point order (for example {@code €} is 0x80 but
 * U+20AC), so InitiumDb orders them by their AL32UTF8 conversion. The image's {@code FREEPDB1} is
 * switched to WE8MSWIN1252 and a second pluggable database keeps AL32UTF8, so a dataset can be
 * captured on one and applied to the other.
 */
@Tag("oracle_integration")
class OracleSingleByteKeyOrderTest {

  private static final OracleContainer ORACLE =
      new OracleContainer("gvenzl/oracle-free:23-slim-faststart")
          // two minutes to open the database, then about one to convert and create the PDBs
          .withStartupTimeout(Duration.ofMinutes(6));

  /** Keys whose byte order in WE8MSWIN1252 differs from their code point order. */
  private static final String[] KEYS = {"€", "ÿ", "Ÿ", "A", "ž"};

  /**
   * {@link #KEYS} in code point order: A, ÿ (U+00FF), Ÿ (U+0178), ž (U+017E), € (U+20AC); in
   * WE8MSWIN1252 bytes it is € (0x80), ž (0x9E), Ÿ (0x9F), ÿ (0xFF).
   */
  private static final String[] CODE_POINT_ORDER = {"A", "ÿ", "Ÿ", "ž", "€"};

  private static final String QUERIES =
      "schema: SB\ntables:\n"
          + "  - name: WORD\n    key: W\n    delete: true\n"
          + "  - name: CODE\n    key: C\n    delete: true\n";

  @TempDir Path root;

  @BeforeAll
  static void startDatabases() throws Exception {
    ORACLE.start();
    // INTERNAL_USE relabels the character set without converting data; FREEPDB1 holds no user
    // data yet, and every name in its dictionary is ASCII
    String script =
        """
        WHENEVER SQLERROR EXIT FAILURE
        ALTER PLUGGABLE DATABASE FREEPDB1 CLOSE IMMEDIATE;
        ALTER PLUGGABLE DATABASE FREEPDB1 OPEN RESTRICTED;
        ALTER SESSION SET CONTAINER = FREEPDB1;
        ALTER DATABASE CHARACTER SET INTERNAL_USE WE8MSWIN1252;
        ALTER SESSION SET CONTAINER = CDB$ROOT;
        ALTER PLUGGABLE DATABASE FREEPDB1 CLOSE IMMEDIATE;
        ALTER PLUGGABLE DATABASE FREEPDB1 OPEN;
        CREATE PLUGGABLE DATABASE UTFPDB ADMIN USER PDBADMIN IDENTIFIED BY "Admin#12345"
          FILE_NAME_CONVERT = ('pdbseed', 'UTFPDB');
        ALTER PLUGGABLE DATABASE UTFPDB OPEN;
        ALTER SESSION SET CONTAINER = UTFPDB;
        CREATE TABLESPACE USERS DATAFILE '/opt/oracle/oradata/FREE/UTFPDB/users01.dbf'
          SIZE 10M AUTOEXTEND ON;
        EXIT
        """;
    ORACLE.copyFileToContainer(Transferable.of(script), "/tmp/charset.sql");
    ExecResult sqlplus =
        ORACLE.execInContainer("sqlplus", "-S", "-L", "/ as sysdba", "@/tmp/charset.sql");
    assertThat(sqlplus.getExitCode()).as(sqlplus.getStdout() + sqlplus.getStderr()).isZero();
    for (String url : new String[] {singleByteUrl(), unicodeUrl()}) {
      execute(
          url,
          "CREATE USER SB IDENTIFIED BY \"Owner#12345\" DEFAULT TABLESPACE USERS"
              + " QUOTA UNLIMITED ON USERS",
          "CREATE TABLE SB.WORD (W VARCHAR2(20 CHAR), NOTE NUMBER(5))",
          "CREATE TABLE SB.CODE (C CHAR(3 CHAR), NOTE NUMBER(5))");
    }
  }

  @BeforeEach
  void emptyTables() throws SQLException {
    for (String url : new String[] {singleByteUrl(), unicodeUrl()}) {
      execute(url, "DELETE FROM SB.WORD", "DELETE FROM SB.CODE");
    }
  }

  @AfterAll
  static void stopDatabases() {
    ORACLE.stop();
  }

  private static String singleByteUrl() {
    return ORACLE.getJdbcUrl();
  }

  private static String unicodeUrl() {
    String url = ORACLE.getJdbcUrl();
    return url.substring(0, url.lastIndexOf('/') + 1) + "UTFPDB";
  }

  /** The disposable instance's {@code system} account, common to both pluggable databases. */
  private static Connection connection(String url) throws SQLException {
    return DriverManager.getConnection(url, "system", ORACLE.getPassword());
  }

  private static void execute(String url, String... statements) throws SQLException {
    try (Connection c = connection(url);
        Statement s = c.createStatement()) {
      for (String statement : statements) {
        s.execute(statement);
      }
    }
  }

  private static String scalar(String url, String query) throws SQLException {
    try (Connection c = connection(url);
        Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(query)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  /** Inserts every key with its index as note, and a {@code NULL} key, into both tables. */
  private static void insertKeys(String url) throws SQLException {
    try (Connection c = connection(url);
        PreparedStatement word = c.prepareStatement("INSERT INTO SB.WORD VALUES (?, ?)");
        PreparedStatement code = c.prepareStatement("INSERT INTO SB.CODE VALUES (?, ?)")) {
      for (int i = 0; i <= KEYS.length; i++) {
        String key = i < KEYS.length ? KEYS[i] : null;
        for (PreparedStatement insert : new PreparedStatement[] {word, code}) {
          insert.setString(1, key);
          insert.setInt(2, i);
          insert.executeUpdate();
        }
      }
    }
  }

  private EngineScenario scenario(String name, String url) throws Exception {
    return new EngineScenario(
        root.resolve(name), "oracle", url, "system", ORACLE.getPassword(), QUERIES);
  }

  @Test
  void keysCapturedFromASingleByteDatabaseAreInCodePointOrderAndMergeBothWays() throws Exception {
    // Spec: README.md > Merge by key (text ordered by Unicode code point, NULL last; other
    // character sets ordered by a conversion to UTF-8) and DEC-027
    // Given: the single-byte database holds the keys; the AL32UTF8 one an outdated row and an
    // extra one
    assertThat(
            scalar(
                singleByteUrl(),
                "SELECT VALUE FROM NLS_DATABASE_PARAMETERS WHERE PARAMETER = 'NLS_CHARACTERSET'"))
        .isEqualTo("WE8MSWIN1252");
    insertKeys(singleByteUrl());
    execute(
        unicodeUrl(),
        "INSERT INTO SB.WORD VALUES ('ÿ', 99)",
        "INSERT INTO SB.WORD VALUES ('Z', 0)",
        "INSERT INTO SB.CODE VALUES ('ÿ', 99)",
        "INSERT INTO SB.CODE VALUES ('Z', 0)");
    EngineScenario singleByte = scenario("single-byte", singleByteUrl());
    EngineScenario unicode = scenario("unicode", unicodeUrl());

    // When: captured on the single-byte database and applied to the AL32UTF8 one
    EngineScenario.Result captured = singleByte.capture();
    Files.copy(singleByte.dataset(), unicode.dataset(), StandardCopyOption.REPLACE_EXISTING);
    EngineScenario.Result applied = unicode.prepare();

    // Then: the dataset is in code point order, which the AL32UTF8 database reads it in
    assertThat(captured.exitCode()).as(captured.err()).isZero();
    String dataset = singleByte.readDataset();
    int previous = -1;
    for (String key : CODE_POINT_ORDER) {
      int at = dataset.indexOf("W=\"" + key + "\"");
      assertThat(at).as(key).isGreaterThan(previous);
      previous = at;
    }
    assertThat(dataset.indexOf("<WORD NOTE=\"" + KEYS.length + "\"")).isGreaterThan(previous);
    assertThat(applied.exitCode()).as(applied.err()).isZero();
    assertThat(applied.out())
        .contains("WORD: merged by key W: 0 unchanged, 1 updated, 5 inserted, 1 deleted")
        .contains("CODE: merged by key C: 0 unchanged, 1 updated, 5 inserted, 1 deleted");

    // When: a row changes on the AL32UTF8 database, which is captured and applied back
    execute(unicodeUrl(), "UPDATE SB.WORD SET NOTE = 50 WHERE W = '€'");
    EngineScenario.Result recaptured = unicode.capture();
    Files.copy(unicode.dataset(), singleByte.dataset(), StandardCopyOption.REPLACE_EXISTING);
    EngineScenario.Result back = singleByte.prepare();
    EngineScenario.Result again = singleByte.prepare();

    // Then: the single-byte database reads its scope in the same order, row by row
    assertThat(recaptured.exitCode()).as(recaptured.err()).isZero();
    assertThat(back.exitCode()).as(back.err()).isZero();
    assertThat(back.out())
        .contains("WORD: merged by key W: 5 unchanged, 1 updated, 0 inserted, 0 deleted")
        .contains("CODE: merged by key C: 6 unchanged, 0 updated, 0 inserted, 0 deleted");
    assertThat(scalar(singleByteUrl(), "SELECT NOTE FROM SB.WORD WHERE W = '€'")).isEqualTo("50");
    assertThat(again.exitCode()).as(again.err()).isZero();
    assertThat(again.out())
        .contains("WORD: merged by key W: 6 unchanged, 0 updated, 0 inserted, 0 deleted");
  }

  @Test
  void aSingleByteDatasetOutOfCodePointOrderIsRejectedNamingTheRow() throws Exception {
    // Spec: README.md > Merge by key (a row out of order fails the table naming the row)
    // Given: rows in the byte order of WE8MSWIN1252 (€ 0x80 before ÿ 0xFF), not code point order
    EngineScenario singleByte = scenario("hand-edited", singleByteUrl());
    Files.writeString(
        singleByte.dataset(),
        "<dataset>\n<WORD W=\"€\" NOTE=\"1\"/>\n<WORD W=\"ÿ\" NOTE=\"2\"/>\n</dataset>\n");

    // When
    EngineScenario.Result prepared = singleByte.prepare();

    // Then
    assertThat(prepared.exitCode()).isEqualTo(1);
    assertThat(prepared.err()).contains("WORD").contains("comes before the previous row");
    assertThat(scalar(singleByteUrl(), "SELECT COUNT(*) FROM SB.WORD")).isEqualTo("0");
  }
}

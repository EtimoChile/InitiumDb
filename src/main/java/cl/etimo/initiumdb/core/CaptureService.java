package cl.etimo.initiumdb.core;

import cl.etimo.initiumdb.core.CaseConfig.DatabaseStep;
import cl.etimo.initiumdb.core.EnvironmentConfig.DatabaseSettings;
import cl.etimo.initiumdb.core.QueriesConfig.TableQuery;
import cl.etimo.initiumdb.db.DatabaseEngine;
import cl.etimo.initiumdb.db.Engines;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.dbunit.DatabaseUnitException;
import org.dbunit.database.IDatabaseConnection;
import org.dbunit.database.ResultSetTableMetaData;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.IDataSet;
import org.dbunit.dataset.ITableMetaData;
import org.dbunit.dataset.NoSuchTableException;
import org.dbunit.dataset.xml.FlatXmlWriter;

/**
 * Implements {@code idb-capture}: runs the configured {@code SELECT}s in declared order and writes
 * a DBUnit Flat XML dataset per alias. Data is not masked or anonymized.
 */
public final class CaptureService {

  private static final int FETCH_SIZE = 1000;

  /** Comments before the code of a statement say nothing about why it failed. */
  private static final java.util.regex.Pattern LEADING_COMMENTS =
      java.util.regex.Pattern.compile(
          "\\A(\\s*(--[^\\r\\n]*|/\\*.*?\\*/))*\\s*", java.util.regex.Pattern.DOTALL);

  private CaptureService() {}

  /** Runs every alias in order and stops at the first failure. */
  public static void run(
      CaseConfig caseConfig,
      EnvironmentConfig environment,
      ConnectionResolver resolver,
      PrintStream out) {
    int index = 0;
    for (DatabaseStep step : caseConfig.databases()) {
      index++;
      String label =
          "Alias "
              + step.alias()
              + " ("
              + environment.environment()
              + ") "
              + index
              + " of "
              + caseConfig.databases().size();
      long start = System.nanoTime();
      try {
        int tables = captureStep(step, environment, resolver, out);
        out.println(
            label
                + ": captured "
                + tables
                + " table(s) into "
                + step.dataset()
                + " in "
                + PrepareService.seconds(System.nanoTime() - start));
      } catch (InitiumDbException e) {
        throw new InitiumDbException(label + ": " + e.getMessage());
      } catch (SQLException | DatabaseUnitException | IOException e) {
        throw new InitiumDbException(label + ": " + describe(e));
      }
    }
  }

  private static int captureStep(
      DatabaseStep step,
      EnvironmentConfig environment,
      ConnectionResolver resolver,
      PrintStream out)
      throws SQLException, DatabaseUnitException, IOException {
    if (!Files.isRegularFile(step.queries())) {
      throw new InitiumDbException("Queries file not found: " + step.queries());
    }
    QueriesConfig queries = QueriesConfig.load(step.queries());
    DatabaseSettings settings = environment.database(step.alias());
    DatabaseEngine engine = Engines.named(settings.engine());
    try (Connection connection = resolver.resolve(environment.environment(), step.alias())) {
      connection.setAutoCommit(false);
      connection.setReadOnly(true);
      engine.useSchema(connection, queries.schema());
      IDatabaseConnection dbunit = DbUnitSession.open(connection, engine, queries.schema());
      requirePrimaryKeys(dbunit, queries, step.queries());
      write(connection, dbunit, queries, step.dataset(), out);
      connection.rollback();
    }
    return queries.tables().size();
  }

  /**
   * {@code idb-prepare} matches rows by the primary key the database reports and cannot apply a
   * table without one, on either apply path (DEC-023). Each configured table is looked up the same
   * way {@code idb-prepare} looks it up, before any query runs, so a capture that could never be
   * prepared fails here, naming the table, and the previous dataset is kept.
   */
  private static void requirePrimaryKeys(
      IDatabaseConnection dbunit, QueriesConfig queries, Path queriesFile)
      throws SQLException, DataSetException {
    IDataSet database = dbunit.createDataSet();
    for (TableQuery table : queries.tables()) {
      ITableMetaData meta;
      try {
        meta = database.getTableMetaData(table.name());
      } catch (NoSuchTableException e) {
        throw new InitiumDbException(
            "Table '"
                + table.name()
                + "' not found in the schema: idb-prepare applies its rows to the table of that"
                + " name; correct the name in "
                + queriesFile.getFileName()
                + ".");
      }
      if (meta.getPrimaryKeys().length == 0) {
        throw new InitiumDbException(
            "Table '"
                + table.name()
                + "' has no primary key: idb-prepare matches rows by primary key and cannot apply"
                + " it; add a primary key or remove the table from "
                + queriesFile.getFileName()
                + ".");
      }
    }
  }

  /**
   * Flat XML uses table names as element names and column names as attribute names, so both must be
   * valid XML names. Failing before the table is written avoids a dataset that {@code idb-prepare}
   * cannot read.
   */
  private static void requireXmlNames(ITableMetaData meta) throws DataSetException {
    String table = meta.getTableName();
    if (!isXmlName(table)) {
      throw new InitiumDbException(
          "Table name '"
              + table
              + "' is not a valid XML name (Flat XML datasets cannot hold spaces or most"
              + " symbols); rename the object.");
    }
    for (Column column : meta.getColumns()) {
      if (!isXmlName(column.getColumnName())) {
        throw new InitiumDbException(
            "Column '"
                + column.getColumnName()
                + "' of table '"
                + table
                + "' is not a valid XML name (Flat XML datasets cannot hold spaces or most"
                + " symbols); rename the object.");
      }
    }
  }

  static boolean isXmlName(String name) {
    if (name == null || name.isEmpty()) {
      return false;
    }
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      boolean start = Character.isLetter(c) || c == '_' || c == ':';
      boolean part = start || Character.isDigit(c) || c == '-' || c == '.';
      if (i == 0 ? !start : !part) {
        return false;
      }
    }
    return true;
  }

  /**
   * Streams every query straight into a temporary file (rows are never held in memory, and nothing
   * extra is run to count them), then moves it over the target, so a failed capture never clobbers
   * a good dataset.
   */
  private static void write(
      Connection connection,
      IDatabaseConnection dbunit,
      QueriesConfig queries,
      Path target,
      PrintStream out)
      throws SQLException, DatabaseUnitException, IOException {
    Path absolute = target.toAbsolutePath();
    Files.createDirectories(absolute.getParent());
    Path temp = Files.createTempFile(absolute.getParent(), ".idb-capture-", ".tmp");
    Path withDtd = Files.createTempFile(absolute.getParent(), ".idb-capture-", ".tmp");
    try {
      Map<String, Set<String>> columns = new LinkedHashMap<>();
      try (Writer stream =
          new SurrogatePairWriter(
              new OutputStreamWriter(Files.newOutputStream(temp), StandardCharsets.UTF_8))) {
        FlatXmlWriter writer = new FlatXmlWriter(stream, StandardCharsets.UTF_8);
        writer.startDataSet();
        for (TableQuery table : queries.tables()) {
          long start = System.nanoTime();
          long rows = writeTable(connection, dbunit, table, writer, columns);
          out.println(
              "  "
                  + table.name()
                  + ": "
                  + rows
                  + " row(s) in "
                  + PrepareService.seconds(System.nanoTime() - start));
        }
        writer.endDataSet();
      }
      // Flat XML omits NULLs, so the columns are also declared in an internal DTD
      DatasetColumns.writeWithDtd(temp, withDtd, columns);
      Files.move(withDtd, absolute, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
      Files.deleteIfExists(withDtd);
    }
  }

  private static long writeTable(
      Connection connection,
      IDatabaseConnection dbunit,
      TableQuery table,
      FlatXmlWriter writer,
      Map<String, Set<String>> columns)
      throws SQLException, DatabaseUnitException {
    try {
      return streamTable(connection, dbunit, table, writer, columns);
    } catch (SQLException e) {
      throw failed("Table '" + table.name() + "' query", table.sql(), e);
    }
  }

  private static long streamTable(
      Connection connection,
      IDatabaseConnection dbunit,
      TableQuery table,
      FlatXmlWriter writer,
      Map<String, Set<String>> declared)
      throws SQLException, DatabaseUnitException {
    try (Statement statement = connection.createStatement()) {
      statement.setFetchSize(FETCH_SIZE);
      try (ResultSet rs = statement.executeQuery(table.sql())) {
        ITableMetaData meta = new ResultSetTableMetaData(table.name(), rs, dbunit, true);
        requireXmlNames(meta);
        Column[] columns = meta.getColumns();
        Set<String> names = declared.computeIfAbsent(table.name(), k -> new LinkedHashSet<>());
        for (Column column : columns) {
          names.add(column.getColumnName());
        }
        writer.startTable(meta);
        long rows = 0;
        while (rs.next()) {
          Object[] values = new Object[columns.length];
          for (int i = 0; i < columns.length; i++) {
            values[i] = columns[i].getDataType().getSqlValue(i + 1, rs);
            requireXmlText(values[i], table.name(), columns[i].getColumnName(), rows + 1);
          }
          writer.row(values);
          rows++;
        }
        writer.endTable();
        return rows;
      }
    }
  }

  /**
   * XML 1.0 cannot hold most control characters, not even as character references, so a dataset
   * holding one could not be read by {@code idb-prepare}. The value itself is not shown: it may be
   * personal data.
   */
  private static void requireXmlText(Object value, String table, String column, long row) {
    if (!(value instanceof String text)) {
      return;
    }
    for (int i = 0; i < text.length(); ) {
      int c = text.codePointAt(i);
      if (!isXmlChar(c)) {
        throw new InitiumDbException(
            "Table '"
                + table
                + "', column '"
                + column
                + "', row "
                + row
                + " holds character "
                + String.format(java.util.Locale.ROOT, "U+%04X", c)
                + ", which a Flat XML dataset cannot store; remove or replace it in the query"
                + " (for example with REPLACE).");
      }
      i += Character.charCount(c);
    }
  }

  /** The {@code Char} production of XML 1.0; a lone surrogate reaches here as itself. */
  private static boolean isXmlChar(int c) {
    return c == 0x9
        || c == 0xA
        || c == 0xD
        || (c >= 0x20 && c <= 0xD7FF)
        || (c >= 0xE000 && c <= 0xFFFD)
        || (c >= 0x10000 && c <= 0x10FFFF);
  }

  /** A SQL failure that names what was running and the statement itself (trusted project SQL). */
  static InitiumDbException failed(String what, String sql, SQLException e) {
    String code = LEADING_COMMENTS.matcher(sql).replaceFirst("");
    String oneLine = (code.isBlank() ? sql : code).strip().replaceAll("\\s+", " ");
    if (oneLine.length() > 500) {
      oneLine = oneLine.substring(0, 500) + "...";
    }
    return new InitiumDbException(what + " failed: " + describe(e) + " [SQL: " + oneLine + "]");
  }

  static String describe(Exception e) {
    if (e instanceof SQLException sql) {
      return "database error (SQLState " + sql.getSQLState() + "): " + sql.getMessage();
    }
    String text = e.getClass().getSimpleName() + ": " + e.getMessage();
    // DBUnit wraps the database error in a message that names only the table
    if (e.getCause() instanceof Exception cause
        && cause != e
        && (e.getMessage() == null
            || !e.getMessage().contains(String.valueOf(cause.getMessage())))) {
      return text + ": " + describe(cause);
    }
    return text;
  }
}

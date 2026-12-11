package cl.etimo.initiumdb.core;

import cl.etimo.initiumdb.core.CaseConfig.DatabaseStep;
import cl.etimo.initiumdb.core.EnvironmentConfig.DatabaseSettings;
import cl.etimo.initiumdb.core.QueriesConfig.TableQuery;
import cl.etimo.initiumdb.db.DatabaseEngine;
import cl.etimo.initiumdb.db.DatasetOperation;
import cl.etimo.initiumdb.db.Engines;
import cl.etimo.initiumdb.db.KeyOrder;
import cl.etimo.initiumdb.db.SqlIdentifiers;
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
import java.util.List;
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
 * Implements {@code idb-capture}: selects the rows of every configured table in declared order and
 * writes a DBUnit Flat XML dataset per alias. Data is not masked or anonymized.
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
        Stats stats = captureStep(step, environment, resolver, out);
        out.println(
            label
                + ": captured "
                + stats
                + " into "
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

  /** What an alias step handled, as both commands report it: tables and rows. */
  record Stats(int tables, long rows) {
    @Override
    public String toString() {
      return tables + " table(s), " + rows + " row(s)";
    }
  }

  private static Stats captureStep(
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
      engine.keyOrderSession(connection);
      IDatabaseConnection dbunit = DbUnitSession.open(connection, engine);
      List<Map.Entry<TableQuery, String>> sql =
          queries(connection, dbunit, engine, queries, step.queries());
      long rows = write(connection, dbunit, sql, step.dataset(), out);
      connection.rollback();
      return new Stats(queries.tables().size(), rows);
    }
  }

  /**
   * Builds the query of every table before any of them runs (DEC-027), looking each table up the
   * same way {@code idb-prepare} does, so a capture that could never be prepared fails here, naming
   * the table, and the previous dataset is kept. A table needs a key: its primary key or the
   * declared {@code key} (DEC-023). Every column is selected; the rows of the {@code where} scope
   * are ordered by key, with the order of the merge for a table applied by it, so that {@code
   * idb-prepare} can read the dataset as a stream. A declared {@code hint} follows {@code SELECT}
   * (DEC-028).
   */
  private static List<Map.Entry<TableQuery, String>> queries(
      Connection connection,
      IDatabaseConnection dbunit,
      DatabaseEngine engine,
      QueriesConfig queries,
      Path queriesFile)
      throws SQLException, DataSetException {
    IDataSet database = dbunit.createDataSet();
    String file = queriesFile.getFileName().toString();
    List<Map.Entry<TableQuery, String>> sql = new java.util.ArrayList<>();
    for (TableQuery table : queries.tables()) {
      ITableMetaData meta;
      try {
        meta = database.getTableMetaData(table.name());
      } catch (NoSuchTableException e) {
        throw new InitiumDbException(
            "Table '"
                + table.name()
                + "' not found: no table of the session's schema has that name, and it reaches"
                + " no table through an Oracle synonym or the PostgreSQL search_path;"
                + " idb-prepare applies its rows to the table of that name; correct the name in "
                + file
                + ".");
      }
      List<Column> keys = KeyOrder.keyColumns(engine, meta, table.key(), file, table.keyed());
      String tail;
      if (table.keyed()) {
        tail =
            DatasetOperation.fromWhereOrderBy(
                engine, connection, table.name(), table.where(), keys);
      } else {
        // only the merge needs its order; any type can be a primary key
        tail =
            DatasetOperation.fromWhere(table.name(), table.where())
                + " ORDER BY "
                + String.join(
                    ", ", keys.stream().map(k -> SqlIdentifiers.quote(k.getColumnName())).toList());
      }
      sql.add(Map.entry(table, DatasetOperation.select(table.hint()) + "* " + tail));
    }
    return sql;
  }

  /**
   * Streams every query straight into a temporary file (rows are never held in memory, and nothing
   * extra is run to count them), then moves it over the target, so a failed capture never clobbers
   * a good dataset.
   */
  private static long write(
      Connection connection,
      IDatabaseConnection dbunit,
      List<Map.Entry<TableQuery, String>> queries,
      Path target,
      PrintStream out)
      throws SQLException, DatabaseUnitException, IOException {
    long datasetStart = System.nanoTime();
    long total = 0;
    Path absolute = target.toAbsolutePath();
    Files.createDirectories(absolute.getParent());
    Path temp = Files.createTempFile(absolute.getParent(), ".idb-capture-", ".tmp");
    Path withDtd = Files.createTempFile(absolute.getParent(), ".idb-capture-", ".tmp");
    try {
      Map<String, Set<String>> columns = new LinkedHashMap<>();
      Set<String> encoded = new LinkedHashSet<>();
      Set<String> escaped = new LinkedHashSet<>();
      try (Writer stream =
          new OutputStreamWriter(Files.newOutputStream(temp), StandardCharsets.UTF_8)) {
        FlatXmlWriter writer = new FlatXmlWriter(stream, StandardCharsets.UTF_8);
        writer.startDataSet();
        for (Map.Entry<TableQuery, String> query : queries) {
          TableQuery table = query.getKey();
          long start = System.nanoTime();
          long rows =
              writeTable(
                  connection, dbunit, table, query.getValue(), writer, columns, encoded, escaped);
          total += rows;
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
      // Flat XML omits NULLs, so the columns are also declared in an internal DTD; the root
      // element lists the names stored encoded (DEC-025) and the columns whose values are (DEC-026)
      Map<String, String> root = new LinkedHashMap<>();
      root.put(DatasetNames.ATTRIBUTE, String.join(" ", encoded));
      root.put(DatasetValues.ATTRIBUTE, String.join(" ", escaped));
      DatasetColumns.writeWithDtd(temp, withDtd, columns, root);
      Files.move(withDtd, absolute, StandardCopyOption.REPLACE_EXISTING);
      out.println(
          "  dataset: "
              + total
              + " row(s) in "
              + PrepareService.seconds(System.nanoTime() - datasetStart));
      return total;
    } finally {
      Files.deleteIfExists(temp);
      Files.deleteIfExists(withDtd);
    }
  }

  private static long writeTable(
      Connection connection,
      IDatabaseConnection dbunit,
      TableQuery table,
      String sql,
      FlatXmlWriter writer,
      Map<String, Set<String>> columns,
      Set<String> encoded,
      Set<String> escaped)
      throws SQLException, DatabaseUnitException {
    try {
      return streamTable(connection, dbunit, table, sql, writer, columns, encoded, escaped);
    } catch (SQLException e) {
      throw failed("Table '" + table.name() + "' query", sql, e);
    }
  }

  private static long streamTable(
      Connection connection,
      IDatabaseConnection dbunit,
      TableQuery table,
      String sql,
      FlatXmlWriter writer,
      Map<String, Set<String>> declared,
      Set<String> encoded,
      Set<String> escaped)
      throws SQLException, DatabaseUnitException {
    try (Statement statement = connection.createStatement()) {
      statement.setFetchSize(FETCH_SIZE);
      try (ResultSet rs = statement.executeQuery(sql)) {
        ITableMetaData meta = new ResultSetTableMetaData(table.name(), rs, dbunit, true);
        Column[] columns = meta.getColumns();
        // Names become element and attribute names; those that are not XML names are encoded
        ITableMetaData stored = DatasetNames.encode(meta, encoded);
        Set<String> names =
            declared.computeIfAbsent(stored.getTableName(), k -> new LinkedHashSet<>());
        for (Column column : stored.getColumns()) {
          names.add(column.getColumnName());
        }
        String[] entries = new String[columns.length];
        for (int i = 0; i < columns.length; i++) {
          entries[i] = stored.getTableName() + "/" + stored.getColumns()[i].getColumnName();
        }
        writer.startTable(stored);
        long rows = 0;
        while (rs.next()) {
          Object[] values = new Object[columns.length];
          for (int i = 0; i < columns.length; i++) {
            // Text XML cannot hold is escaped, and its column listed (DEC-026)
            Object value = columns[i].getDataType().getSqlValue(i + 1, rs);
            values[i] = DatasetValues.encode(value, entries[i], escaped);
          }
          writer.row(values);
          rows++;
        }
        writer.endTable();
        return rows;
      }
    }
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

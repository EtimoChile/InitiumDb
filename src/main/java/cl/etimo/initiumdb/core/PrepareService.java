package cl.etimo.initiumdb.core;

import cl.etimo.initiumdb.core.CaseConfig.DatabaseStep;
import cl.etimo.initiumdb.core.QueriesConfig.TableQuery;
import cl.etimo.initiumdb.core.SqlScript.Guard;
import cl.etimo.initiumdb.core.SqlScript.Statement;
import cl.etimo.initiumdb.db.BatchedUpsertOperation;
import cl.etimo.initiumdb.db.DatabaseEngine;
import cl.etimo.initiumdb.db.DatasetOperation;
import cl.etimo.initiumdb.db.DatasetOperation.KeyedTable;
import cl.etimo.initiumdb.db.DbUnitRefreshOperation;
import cl.etimo.initiumdb.db.Engines;
import cl.etimo.initiumdb.db.TableOperation;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.dbunit.DatabaseUnitException;
import org.dbunit.database.IDatabaseConnection;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.IDataSet;
import org.dbunit.dataset.ITableMetaData;
import org.dbunit.dataset.stream.IDataSetConsumer;
import org.dbunit.dataset.stream.IDataSetProducer;
import org.dbunit.dataset.stream.StreamingDataSet;
import org.dbunit.dataset.xml.FlatXmlProducer;
import org.dbunit.operation.DatabaseOperation;
import org.xml.sax.InputSource;

/**
 * Implements {@code idb-prepare}: per step, the optional {@code <ALIAS>.pre.sql} hook, the dataset
 * applied in its declared table order (an upsert or DBUnit {@code REFRESH} per table, or the
 * ordered merge for tables with {@code key} or {@code delete}, DEC-027), then the optional {@code
 * <ALIAS>.post.sql} hook.
 *
 * <p>SQL hooks run in autocommit, exactly as written. The dataset is committed in batches: after
 * each JDBC batch of upserts, or after each table applied with DBUnit's {@code REFRESH} (DEC-022).
 * Nothing is rolled back across hooks, batches, tables or steps; a failed run is recovered by
 * running the whole command again (DEC-006).
 */
public final class PrepareService {

  /** Which operation applies the dataset. */
  public enum RefreshMode {
    /** The engine's faster operation when it has one, DBUnit's {@code REFRESH} otherwise. */
    OPTIMIZED,
    /** Always DBUnit's own {@code REFRESH}, row by row. */
    DBUNIT;

    /** {@code null} means the default, {@link #OPTIMIZED}. */
    public static RefreshMode parse(String value) {
      if (value == null || value.equals("optimized")) {
        return OPTIMIZED;
      }
      if (value.equals("dbunit")) {
        return DBUNIT;
      }
      throw new InitiumDbException(
          "Unknown --refresh value '" + value + "' (expected optimized or dbunit).");
    }
  }

  private PrepareService() {}

  /** Runs every alias in order with the default refresh mode. */
  public static void run(
      CaseConfig caseConfig,
      EnvironmentConfig environment,
      ConnectionResolver resolver,
      PrintStream out) {
    run(caseConfig, environment, resolver, out, RefreshMode.OPTIMIZED);
  }

  /** Runs every alias in order and stops at the first failure. */
  public static void run(
      CaseConfig caseConfig,
      EnvironmentConfig environment,
      ConnectionResolver resolver,
      PrintStream out,
      RefreshMode mode) {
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
      try {
        long start = System.nanoTime();
        CaptureService.Stats stats = prepareStep(step, environment, resolver, out, mode);
        out.println(
            label
                + ": prepared "
                + stats
                + " from "
                + step.dataset()
                + " in "
                + seconds(System.nanoTime() - start));
      } catch (InitiumDbException e) {
        throw new InitiumDbException(label + ": " + e.getMessage());
      } catch (SQLException | DatabaseUnitException | IOException | RuntimeException e) {
        // a driver or DBUnit may also fail with an unchecked exception while binding a value
        throw new InitiumDbException(label + ": " + CaptureService.describe(e));
      }
    }
  }

  private static CaptureService.Stats prepareStep(
      DatabaseStep step,
      EnvironmentConfig environment,
      ConnectionResolver resolver,
      PrintStream out,
      RefreshMode mode)
      throws SQLException, DatabaseUnitException, IOException {
    DatabaseEngine engine = Engines.named(environment.database(step.alias()).engine());
    requireFile(step.dataset(), "Dataset");
    List<Statement> pre = script(step.preSql());
    List<Statement> post = script(step.postSql());
    QueriesConfig queries =
        Files.isRegularFile(step.queries()) ? QueriesConfig.load(step.queries()) : null;
    String schema = queries == null ? null : queries.schema();
    List<KeyedTable> keyed = new ArrayList<>();
    if (queries != null) {
      for (TableQuery table : queries.tables()) {
        if (table.keyed()) {
          keyed.add(
              new KeyedTable(
                  table.name(), table.where(), table.key(), table.delete(), table.hint()));
        }
      }
    }
    DatasetColumns.Structure structure = DatasetColumns.scan(step.dataset());
    ProgressProducer progress = progressProducer(step.dataset(), structure, out);
    IDataSet dataSet = new StreamingDataSet(progress);
    // as the database names them: their references decide when extra rows go (DEC-027)
    Set<String> caseTables = new HashSet<>();
    for (String stored : structure.columns().getTableNames()) {
      caseTables.add(structure.names().table(stored));
    }
    try (Connection connection = resolver.resolve(environment.environment(), step.alias())) {
      connection.setAutoCommit(true);
      engine.useSchema(connection, schema);
      HookVariables variables = new HookVariables(engine);
      execute(connection, pre, variables, "pre hook", out);
      // the target of a table merged by key is read on a connection of its own, while the merge
      // writes and commits on this one (DEC-027); it resolves names as this one does after the
      // pre hook, which may have changed the schema, so both reach the same tables
      String sessionSchema = keyed.isEmpty() ? null : engine.sessionSchema(connection);
      DatasetOperation.ReaderSource reader =
          () -> {
            Connection readerConnection =
                resolver.resolve(environment.environment(), step.alias());
            try {
              engine.restoreSessionSchema(readerConnection, sessionSchema);
            } catch (SQLException e) {
              readerConnection.close();
              throw e;
            }
            return readerConnection;
          };
      long start = System.nanoTime();
      TableOperation refresh =
          mode == RefreshMode.DBUNIT ? new DbUnitRefreshOperation() : engine.refreshOperation();
      DatasetOperation operation =
          new DatasetOperation(
              engine,
              refresh,
              keyed,
              caseTables,
              reader,
              step.queries().getFileName().toString(),
              out::println);
      refresh(connection, engine, dataSet, operation);
      // tables with 'key' or 'delete' are always merged, whatever --refresh says (DEC-027)
      out.println(
          "  dataset: "
              + progress.total()
              + " row(s) in "
              + seconds(System.nanoTime() - start)
              + " ("
              + (refresh instanceof BatchedUpsertOperation ? "optimized" : "dbunit")
              + (keyed.isEmpty()
                  ? ""
                  : "; merged by key: "
                      + String.join(", ", keyed.stream().map(KeyedTable::name).toList()))
              + ")");
      execute(connection, post, variables, "post hook", out);
      return new CaptureService.Stats(structure.columns().getTableNames().length, progress.total());
    }
  }

  /**
   * DBUnit's {@code REFRESH} issues its statements row by row; under autocommit that would commit
   * once per row. The dataset is applied with autocommit off and the operation commits after each
   * batch or table (DEC-022), so no transaction spans the whole dataset (long transactions retain
   * Oracle undo and hold back PostgreSQL's vacuum horizon). A failure rolls back only the batch or
   * table in progress. The boundaries contain no user SQL, so no hook can interfere with them.
   */
  private static void refresh(
      Connection connection, DatabaseEngine engine, IDataSet dataSet, DatabaseOperation operation)
      throws SQLException, DatabaseUnitException {
    IDatabaseConnection dbunit = DbUnitSession.open(connection, engine);
    connection.setAutoCommit(false);
    try {
      operation.execute(dbunit, dataSet);
      connection.commit();
    } catch (SQLException | DatabaseUnitException | RuntimeException e) {
      rollbackQuietly(connection);
      throw e;
    } finally {
      connection.setAutoCommit(true);
    }
  }

  /**
   * The dataset is read as a stream, never fully in memory (DEC-013). A first streaming pass reads
   * the structure of the file (and fails here, before the pre hook, if the XML is malformed); the
   * second produces the rows against it. Progress is reported per table as its rows go by.
   */
  private static ProgressProducer progressProducer(
      Path file, DatasetColumns.Structure structure, PrintStream out) throws DataSetException {
    IDataSetProducer producer =
        new DecodingProducer(
            new FlatXmlProducer(new InputSource(file.toUri().toString()), structure.columns()),
            structure.names(),
            structure.values());
    return new ProgressProducer(producer, out);
  }

  /** Reports the row count of each table once its last row has been read. */
  private static final class ProgressProducer implements IDataSetProducer, IDataSetConsumer {

    private final IDataSetProducer delegate;
    private final PrintStream out;
    private IDataSetConsumer consumer;
    private String table;
    private long rows;
    private long total;
    private long tableStart;

    ProgressProducer(IDataSetProducer delegate, PrintStream out) {
      this.delegate = delegate;
      this.out = out;
    }

    @Override
    public void setConsumer(IDataSetConsumer consumer) throws DataSetException {
      this.consumer = consumer;
      delegate.setConsumer(this);
    }

    @Override
    public void produce() throws DataSetException {
      delegate.produce();
    }

    @Override
    public void startDataSet() throws DataSetException {
      consumer.startDataSet();
    }

    @Override
    public void endDataSet() throws DataSetException {
      report();
      consumer.endDataSet();
    }

    @Override
    public void startTable(ITableMetaData metaData) throws DataSetException {
      if (!metaData.getTableName().equals(table)) {
        report();
        table = metaData.getTableName();
        tableStart = System.nanoTime();
      }
      consumer.startTable(metaData);
    }

    @Override
    public void endTable() throws DataSetException {
      consumer.endTable();
    }

    @Override
    public void row(Object[] values) throws DataSetException {
      rows++;
      total++;
      consumer.row(values);
    }

    long total() {
      return total;
    }

    private void report() {
      if (table != null) {
        out.println(
            "  " + table + ": " + rows + " row(s) in " + seconds(System.nanoTime() - tableStart));
      }
      table = null;
      rows = 0;
    }
  }

  static String seconds(long nanos) {
    return String.format(java.util.Locale.ROOT, "%.2f s", nanos / 1e9);
  }

  private static void requireFile(Path file, String what) {
    if (!Files.isRegularFile(file)) {
      throw new InitiumDbException(what + " not found: " + file);
    }
  }

  /** A hook that does not exist is simply not run. */
  private static List<Statement> script(Path file) throws IOException {
    if (!Files.isRegularFile(file)) {
      return List.of();
    }
    return SqlScript.statements(Files.readString(file, StandardCharsets.UTF_8));
  }

  /**
   * Runs a hook. Errors show the statement as written, before variables are replaced, so values
   * never reach the output (DEC-020).
   */
  private static void execute(
      Connection connection,
      List<Statement> statements,
      HookVariables variables,
      String label,
      PrintStream out)
      throws SQLException {
    if (statements.isEmpty()) {
      return;
    }
    long start = System.nanoTime();
    long total = statements.stream().filter(s -> !s.assignment()).count();
    int run = 0;
    int skipped = 0;
    for (Statement hook : statements) {
      if (hook.assignment()) {
        List<String> names;
        try {
          names = variables.set(connection, hook.sql());
        } catch (SQLException e) {
          throw CaptureService.failed(label + " idb:set", hook.sql(), e);
        } catch (InitiumDbException e) {
          throw new InitiumDbException(label + " idb:set: " + e.getMessage());
        }
        out.println("  " + label + ": set " + String.join(", ", names));
        continue;
      }
      if (hook.guard() != null && !guardAllows(connection, hook.guard(), variables, label)) {
        skipped++;
        continue;
      }
      String where = label + " statement " + (run + skipped + 1);
      try {
        run(connection, variables, variables.expand(hook.sql()));
      } catch (SQLException e) {
        throw CaptureService.failed(where, hook.sql(), e);
      } catch (InitiumDbException e) {
        throw new InitiumDbException(where + ": " + e.getMessage());
      }
      run++;
    }
    out.println(
        "  "
            + label
            + ": "
            + run
            + " of "
            + total
            + " statement(s) run in "
            + seconds(System.nanoTime() - start));
  }

  private static void run(
      Connection connection, HookVariables variables, HookVariables.Expanded expanded)
      throws SQLException {
    try (java.sql.Statement statement = variables.statement(connection, expanded)) {
      HookVariables.execute(statement, expanded);
    }
  }

  /** Runs a guard query: {@code run-if} needs a row, {@code skip-if} needs none. */
  private static boolean guardAllows(
      Connection connection, Guard guard, HookVariables variables, String label)
      throws SQLException {
    HookVariables.Expanded expanded;
    try {
      expanded = variables.expand(guard.query());
    } catch (InitiumDbException e) {
      throw new InitiumDbException(label + " guard: " + e.getMessage());
    }
    try (java.sql.Statement statement = variables.statement(connection, expanded);
        ResultSet rows = HookVariables.executeQuery(statement, expanded)) {
      return rows.next() == guard.runIf();
    } catch (SQLException e) {
      throw CaptureService.failed(label + " guard", guard.query(), e);
    }
  }

  private static void rollbackQuietly(Connection connection) {
    try {
      connection.rollback();
    } catch (SQLException ignored) {
      // The original failure is the one worth reporting.
    }
  }
}

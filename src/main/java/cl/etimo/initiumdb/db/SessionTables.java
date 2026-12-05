package cl.etimo.initiumdb.db;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.dbunit.database.DatabaseConfig;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.Columns;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.DefaultTableMetaData;
import org.dbunit.dataset.ITableMetaData;
import org.dbunit.dataset.datatype.IDataTypeFactory;
import org.dbunit.util.SQLHelper;

/**
 * The tables of a case as the session reaches them by their unqualified names (DEC-029): a table of
 * the session's schema, or else the table the engine resolves the name to ({@link
 * DatabaseEngine#tableElsewhere}: an Oracle synonym, a later schema of the PostgreSQL {@code
 * search_path}). Columns and primary key are read where the table is stored, while the metadata
 * keeps the case's name, so that generated SQL stays unqualified and the database resolves it the
 * same way. Results are kept for the life of the object.
 */
public final class SessionTables {

  private static final String[] TABLE_TYPES = {"TABLE"};

  private final DatabaseEngine engine;
  private final Connection connection;
  private final DatabaseConfig config;
  private final Map<String, Optional<StoredTable>> stored = new HashMap<>();
  private final Map<String, ITableMetaData> metaData = new HashMap<>();
  private String sessionSchema;
  private Set<String> sessionTables;

  /**
   * @param config the DBUnit settings of the engine, whose data type factory types the columns
   */
  public SessionTables(DatabaseEngine engine, Connection connection, DatabaseConfig config) {
    this.engine = engine;
    this.connection = connection;
    this.config = config;
  }

  /** The table {@code name} reaches, or empty when it reaches none. */
  public Optional<StoredTable> resolve(String name) throws SQLException {
    Optional<StoredTable> table = stored.get(name);
    if (table == null) {
      table = lookUp(name);
      stored.put(name, table);
    }
    return table;
  }

  private Optional<StoredTable> lookUp(String name) throws SQLException {
    if (sessionTables == null) {
      listSessionSchema();
    }
    if (sessionTables.contains(name)) {
      return Optional.of(new StoredTable(sessionSchema, name));
    }
    return engine.tableElsewhere(connection, name);
  }

  /** One listing of the session's schema, as DBUnit made it, rather than one query per table. */
  private void listSessionSchema() throws SQLException {
    sessionSchema = connection.getSchema();
    sessionTables = new HashSet<>();
    if (sessionSchema == null) {
      return;
    }
    try (ResultSet tables =
        connection.getMetaData().getTables(null, sessionSchema, "%", TABLE_TYPES)) {
      while (tables.next()) {
        // the schema is a pattern, which may match other schemas
        if (sessionSchema.equals(tables.getString("TABLE_SCHEM"))) {
          sessionTables.add(tables.getString("TABLE_NAME"));
        }
      }
    }
  }

  /**
   * The columns and primary key of the table {@code name} reaches, under that name, or {@code null}
   * when it reaches no table.
   */
  public ITableMetaData metaData(String name) throws SQLException, DataSetException {
    ITableMetaData meta = metaData.get(name);
    if (meta == null) {
      Optional<StoredTable> table = resolve(name);
      if (table.isEmpty()) {
        return null;
      }
      Column[] columns = columns(table.get());
      meta = new DefaultTableMetaData(name, columns, primaryKey(table.get(), columns));
      metaData.put(name, meta);
    }
    return meta;
  }

  private Column[] columns(StoredTable table) throws SQLException, DataSetException {
    IDataTypeFactory types =
        (IDataTypeFactory) config.getProperty(DatabaseConfig.PROPERTY_DATATYPE_FACTORY);
    boolean warning =
        Boolean.TRUE.equals(config.getProperty(DatabaseConfig.FEATURE_DATATYPE_WARNING));
    List<Column> columns = new ArrayList<>();
    DatabaseMetaData meta = connection.getMetaData();
    try (ResultSet rs = meta.getColumns(null, table.schema(), table.name(), "%")) {
      while (rs.next()) {
        // schema and table are patterns, which may match other tables
        if (table.schema().equals(rs.getString("TABLE_SCHEM"))
            && table.name().equals(rs.getString("TABLE_NAME"))) {
          Column column = SQLHelper.createColumn(rs, types, warning);
          if (column != null) {
            columns.add(column);
          }
        }
      }
    }
    return columns.toArray(new Column[0]);
  }

  private Column[] primaryKey(StoredTable table, Column[] columns)
      throws SQLException, DataSetException {
    Map<Integer, String> names = new TreeMap<>();
    try (ResultSet rs =
        connection.getMetaData().getPrimaryKeys(null, table.schema(), table.name())) {
      while (rs.next()) {
        names.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
      }
    }
    return Columns.getColumns(names.values().toArray(new String[0]), columns);
  }
}

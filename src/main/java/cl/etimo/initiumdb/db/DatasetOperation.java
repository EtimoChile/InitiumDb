package cl.etimo.initiumdb.db;

import cl.etimo.initiumdb.core.InitiumDbException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.dbunit.DatabaseUnitException;
import org.dbunit.database.IDatabaseConnection;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.Columns;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.IDataSet;
import org.dbunit.dataset.ITable;
import org.dbunit.dataset.ITableIterator;
import org.dbunit.dataset.ITableMetaData;
import org.dbunit.dataset.NoSuchColumnException;
import org.dbunit.dataset.RowOutOfBoundsException;
import org.dbunit.operation.AbstractOperation;

/**
 * Applies a dataset table by table in its declared order (DEC-027). A table declared with {@code
 * key} or {@code delete} is applied by an ordered merge of the dataset and the target; any other
 * table by the refresh operation chosen with {@code --refresh}.
 *
 * <p>The merge reads two streams in key order and holds neither in memory: the dataset rows of the
 * table as the file gives them (written in key order by {@code idb-capture}, which is checked), and
 * the target rows of the table's scope, read on a connection of their own with the same {@code
 * FROM}, {@code WHERE} and {@code ORDER BY} as {@code idb-capture}, plus each row's locator and
 * every column except its LOBs. Within a group of equal keys, rows with the same primary key are
 * paired first; then rows identical in both sides are left alone; the remaining pairs are updated
 * by locator, extra dataset rows inserted and, with {@code delete}, extra target rows deleted by
 * locator. A pair that differs only in its LOBs is updated only where a LOB really differs, which
 * the database checks. Statements are sent while reading, in JDBC batches of {@link
 * BatchedUpsertOperation#BATCH_SIZE}, each committed (DEC-022).
 *
 * <p>Extra rows are deleted in the same pass when no other table of the case references the table,
 * or every such reference deletes in cascade. Otherwise their locators are kept, compactly, and the
 * deletes run after every table has been applied, in reverse table order, so that child rows go
 * before their parents.
 */
public final class DatasetOperation extends AbstractOperation {

  /** A table applied by the merge, as declared in the queries file. */
  public record KeyedTable(
      String name, String where, List<String> key, boolean delete, String hint) {}

  /** Opens the connection that reads the target, with the schema already set. */
  @FunctionalInterface
  public interface ReaderSource {
    Connection open() throws SQLException;
  }

  private static final int FETCH_SIZE = 1000;

  private static final Set<Integer> LOB_TYPES = Set.of(Types.CLOB, Types.NCLOB, Types.BLOB);

  private final DatabaseEngine engine;
  private final TableOperation refresh;
  private final Map<String, KeyedTable> keyed = new LinkedHashMap<>();
  private final Set<String> caseTables = new HashSet<>();
  private final ReaderSource readerSource;
  private final String file;
  private final Consumer<String> report;
  private Connection reader;
  private SessionTables tables;
  private Set<StoredTable> storedCaseTables;

  /**
   * @param refresh applies the tables without {@code key} or {@code delete}
   * @param keyed the tables applied by the merge, in queries file order
   * @param caseTables the tables of the dataset file, whose references decide when extra rows can
   *     be deleted in the same pass
   * @param readerSource opens the connection that reads the target of a merged table
   * @param file the queries file, named in messages
   * @param report receives one line per merged table and per table whose rows were deleted later
   */
  public DatasetOperation(
      DatabaseEngine engine,
      TableOperation refresh,
      List<KeyedTable> keyed,
      Set<String> caseTables,
      ReaderSource readerSource,
      String file,
      Consumer<String> report) {
    this.engine = engine;
    this.refresh = refresh;
    keyed.forEach(table -> this.keyed.put(table.name(), table));
    keyed.forEach(table -> this.caseTables.add(table.name()));
    this.caseTables.addAll(caseTables);
    this.readerSource = readerSource;
    this.file = file;
    this.report = report;
  }

  @Override
  public void execute(IDatabaseConnection connection, IDataSet dataSet)
      throws DatabaseUnitException, SQLException {
    try {
      apply(connection, dataSet);
    } finally {
      tables = null;
      storedCaseTables = null;
      if (reader != null) {
        try {
          reader.close();
        } finally {
          reader = null;
        }
      }
    }
  }

  private void apply(IDatabaseConnection connection, IDataSet dataSet)
      throws DatabaseUnitException, SQLException {
    IDataSet database = connection.createDataSet();
    tables =
        database instanceof SessionDataSet session
            ? session.tables()
            : new SessionTables(engine, connection.getConnection(), connection.getConfig());
    Set<String> merged = new HashSet<>();
    List<Deletion> deferred = new ArrayList<>();
    ITableIterator tables = dataSet.iterator();
    while (tables.next()) {
      ITable table = tables.getTable();
      KeyedTable scope = keyed.get(table.getTableMetaData().getTableName());
      if (scope == null) {
        refresh.apply(connection, database, table);
      } else if (!merged.add(scope.name())) {
        throw new InitiumDbException(
            "Table '"
                + scope.name()
                + "' appears more than once in the dataset; a table with 'key' or 'delete' in "
                + file
                + " must appear once.");
      } else {
        merge(connection, database, scope, table, deferred);
      }
    }
    // A capture writes no element for a table without rows: its whole scope is deleted
    for (KeyedTable scope : keyed.values()) {
      if (scope.delete() && !merged.contains(scope.name())) {
        merge(connection, database, scope, null, deferred);
      }
    }
    // in the declared table order, so a table absent from the dataset, merged last, still has its
    // rows deleted after those of the tables declared after it
    List<String> declared = new ArrayList<>(keyed.keySet());
    deferred.sort(Comparator.comparingInt(deletion -> declared.indexOf(deletion.table())));
    for (int i = deferred.size() - 1; i >= 0; i--) {
      delete(connection.getConnection(), deferred.get(i));
    }
  }

  /**
   * The rows of one table to delete, by locator, once every table has been applied; {@code guard}
   * is the condition that no other row references the row deleted through a foreign key of the
   * table to itself, or {@code null} when it has none.
   */
  private record Deletion(String table, LocatorList locators, String guard) {}

  /** A target row: its locator and the values of the columns read. */
  private record Target(String locator, Object[] values) {}

  /** The columns of one merged table and how each one takes part. */
  private record Shape(
      Column[] columns,
      int[] keys,
      KeyOrder[] orders,
      int[] compared,
      int[] plain,
      int[] set,
      int[] lobs,
      int[] primary) {}

  private void merge(
      IDatabaseConnection dbunit,
      IDataSet database,
      KeyedTable scope,
      ITable table,
      List<Deletion> deferred)
      throws DatabaseUnitException, SQLException {
    ITableMetaData dbMeta = database.getTableMetaData(scope.name());
    List<Column> keys = KeyOrder.keyColumns(engine, dbMeta, scope.key(), file, true);
    Shape shape = shape(scope.name(), table, dbMeta, keys);
    Connection writer = dbunit.getConnection();
    Writes writes;
    String guard = null;
    try {
      boolean later = false;
      if (scope.delete()) {
        // read now, after the pre hook, which may have enabled or disabled constraints (DEC-029)
        StoredTable stored = stored(scope.name());
        List<Reference> references = engine.enforcedReferences(writer, stored);
        later = referenced(stored, references);
        guard = later ? unreferenced(scope.name(), stored, references) : null;
      }
      writes = new Writes(writer, scope.name(), shape, scope.delete(), later);
      // the reader sees only what is committed
      DbUnitRefreshOperation.commitIfManual(writer);
      read(reader(), scope, keys, shape, new DatasetRows(table, shape, scope.name()), writes);
      writes.finish();
    } catch (SQLException e) {
      throw BatchedUpsertOperation.inTable(scope.name(), e);
    }
    String extra;
    if (!scope.delete()) {
      extra = writes.extra + " not in the dataset, kept";
    } else if (writes.later == null) {
      extra = writes.deleted + " deleted";
    } else {
      extra = writes.extra + " to delete";
      deferred.add(new Deletion(scope.name(), writes.later, guard));
    }
    report.accept(
        "  "
            + scope.name()
            + ": merged by key "
            + String.join(", ", keys.stream().map(Column::getColumnName).toList())
            + ": "
            + (writes.unchanged + writes.lobCandidates - writes.lobUpdated)
            + " unchanged, "
            + (writes.updated + writes.lobUpdated)
            + " updated, "
            + writes.inserted
            + " inserted, "
            + extra);
  }

  private Connection reader() throws SQLException {
    if (reader == null) {
      reader = readerSource.open();
      reader.setAutoCommit(false);
      engine.keyOrderSession(reader);
    }
    return reader;
  }

  /** The table {@code name} reaches; it was found when its metadata was read. */
  private StoredTable stored(String name) throws SQLException {
    return tables
        .resolve(name)
        .orElseThrow(() -> new InitiumDbException("Table '" + name + "' not found."));
  }

  /**
   * Whether another table of the case, or the table itself, references the table through a foreign
   * key the database enforces, without deleting in cascade. Its extra rows are then deleted once
   * every table has been applied: a child row merged later may still reference one of them. A table
   * referencing itself always waits, because a cascade would remove rows of the pass in progress.
   * Tables are compared as stored, so a table of the case in another schema, reached through a
   * synonym or the {@code search_path}, counts too (DEC-029).
   */
  private boolean referenced(StoredTable table, List<Reference> references) throws SQLException {
    for (Reference reference : references) {
      if (reference.child().equals(table)
          || !reference.cascade() && storedCaseTables().contains(reference.child())) {
        return true;
      }
    }
    return false;
  }

  private Set<StoredTable> storedCaseTables() throws SQLException {
    if (storedCaseTables == null) {
      storedCaseTables = new HashSet<>();
      for (String name : caseTables) {
        tables.resolve(name).ifPresent(storedCaseTables::add);
      }
    }
    return storedCaseTables;
  }

  /**
   * The condition, on the row deleted as {@code idb_row}, that no other row of the table references
   * it through an enforced foreign key of the table to itself; {@code null} when it has none. The
   * table is named as the case names it, which unqualified SQL resolves to {@code table}.
   */
  private static String unreferenced(String name, StoredTable table, List<Reference> references) {
    List<String> conditions = new ArrayList<>();
    for (Reference reference : references) {
      if (!reference.child().equals(table)) {
        continue;
      }
      List<String> refers = new ArrayList<>();
      List<String> same = new ArrayList<>();
      for (int i = 0; i < reference.columns().size(); i++) {
        String column = SqlIdentifiers.quote(reference.columns().get(i));
        String referenced = SqlIdentifiers.quote(reference.referenced().get(i));
        refers.add("idb_ref." + column + " = idb_row." + referenced);
        // the referenced columns are unique: equal only on the row itself
        same.add("idb_ref." + referenced + " = idb_row." + referenced);
      }
      conditions.add(
          "(" + String.join(" AND ", refers) + " AND NOT (" + String.join(" AND ", same) + "))");
    }
    if (conditions.isEmpty()) {
      return null;
    }
    return "NOT EXISTS (SELECT 1 FROM "
        + SqlIdentifiers.quote(name)
        + " idb_ref WHERE "
        + String.join(" OR ", conditions)
        + ")";
  }

  private Shape shape(String name, ITable table, ITableMetaData dbMeta, List<Column> keys)
      throws DataSetException {
    List<Column> columns = new ArrayList<>();
    if (table == null) {
      for (Column column : dbMeta.getColumns()) {
        if (!DbUnitRefreshOperation.isComputed(column)) {
          columns.add(column);
        }
      }
    } else {
      for (Column fileColumn : table.getTableMetaData().getColumns()) {
        Column column = Columns.getColumn(fileColumn.getColumnName(), dbMeta.getColumns());
        if (column == null) {
          throw new NoSuchColumnException(name, fileColumn.getColumnName());
        }
        // computed columns are never written (DEC-019)
        if (!DbUnitRefreshOperation.isComputed(column)) {
          columns.add(column);
        }
      }
    }
    int[] keyIndexes = new int[keys.size()];
    KeyOrder[] orders = new KeyOrder[keys.size()];
    for (int k = 0; k < keys.size(); k++) {
      keyIndexes[k] = indexOf(columns, keys.get(k).getColumnName());
      if (keyIndexes[k] < 0) {
        throw new InitiumDbException(
            "Key column '"
                + keys.get(k).getColumnName()
                + "' of table '"
                + name
                + "' is not in the dataset.");
      }
      orders[k] = engine.keyOrder(keys.get(k));
    }
    List<Integer> compared = new ArrayList<>();
    List<Integer> plain = new ArrayList<>();
    List<Integer> set = new ArrayList<>();
    List<Integer> lobs = new ArrayList<>();
    for (int i = 0; i < columns.size(); i++) {
      Column column = columns.get(i);
      boolean key = contains(keyIndexes, i);
      // a value the database assigns itself is inserted, never updated or compared
      boolean assigned = column.getAutoIncrement() == Column.AutoIncrement.YES;
      if (isLob(column)) {
        lobs.add(i);
      } else {
        plain.add(i);
        if (!key && !assigned) {
          compared.add(i);
        }
      }
      if (!key && !assigned) {
        set.add(i);
      }
    }
    return new Shape(
        columns.toArray(new Column[0]),
        keyIndexes,
        orders,
        ints(compared),
        ints(plain),
        ints(set),
        ints(lobs),
        primaryKey(columns, dbMeta));
  }

  /** The positions of the primary key, or none when the table or the dataset lacks it. */
  private static int[] primaryKey(List<Column> columns, ITableMetaData dbMeta)
      throws DataSetException {
    Column[] primary = dbMeta.getPrimaryKeys();
    int[] indexes = new int[primary.length];
    for (int k = 0; k < primary.length; k++) {
      indexes[k] = indexOf(columns, primary[k].getColumnName());
      if (indexes[k] < 0) {
        return new int[0];
      }
    }
    return indexes;
  }

  private Object typed(Column column, Object value) throws DataSetException {
    Object typed = column.getDataType().typeCast(value);
    if (engine.emptyTextIsNull() && typed instanceof String text && text.isEmpty()) {
      return null;
    }
    return typed;
  }

  /**
   * Reads the target in key order and merges it with the dataset rows, which come in the same
   * order. Only the rows of one key are held at a time.
   */
  private void read(
      Connection connection,
      KeyedTable scope,
      List<Column> keys,
      Shape shape,
      DatasetRows rows,
      Writes writes)
      throws SQLException, DataSetException {
    Column[] columns = shape.columns();
    StringBuilder select = new StringBuilder(select(scope.hint())).append(engine.locator());
    for (int i : shape.plain()) {
      select.append(", ").append(SqlIdentifiers.quote(columns[i].getColumnName()));
    }
    String sql =
        select + " " + fromWhereOrderBy(engine, connection, scope.name(), scope.where(), keys);
    try (Statement statement = connection.createStatement()) {
      statement.setFetchSize(FETCH_SIZE);
      try (ResultSet rs = statement.executeQuery(sql)) {
        TargetCursor target = new TargetCursor(rs, shape, scope.name());
        Object[] row = rows.next();
        Target current = target.next();
        while (row != null || current != null) {
          int order;
          if (row == null) {
            order = 1;
          } else if (current == null) {
            order = -1;
          } else {
            order = compareKeys(shape, row, current.values());
          }
          if (order < 0) {
            writes.insert(row);
            row = rows.next();
          } else if (order > 0) {
            writes.extra(current.locator());
            current = target.next();
          } else {
            List<Object[]> group = new ArrayList<>();
            Object[] first = row;
            while (row != null && compareKeys(shape, first, row) == 0) {
              group.add(row);
              row = rows.next();
            }
            List<Target> targets = new ArrayList<>();
            while (current != null && compareKeys(shape, first, current.values()) == 0) {
              targets.add(current);
              current = target.next();
            }
            match(shape, group, targets, writes);
          }
        }
      }
    } finally {
      // ends the reader's transaction and the snapshot it held
      connection.rollback();
    }
  }

  /**
   * {@code FROM <table> [WHERE (<where>)] ORDER BY <key>}: the part of the query that {@code
   * idb-capture} and {@code idb-prepare} share, so both read the same scope in the same order.
   */
  public static String fromWhereOrderBy(
      DatabaseEngine engine, Connection connection, String table, String where, List<Column> keys)
      throws SQLException {
    return fromWhere(table, where)
        + " ORDER BY "
        + KeyOrder.orderBy(engine, connection, table, keys);
  }

  /**
   * {@code SELECT}, followed by the optimizer hint of the queries file as a hint comment ({@code
   * /*+ <hint>}, then the closing delimiter) when one is declared: a hint is read only right after
   * the keyword (DEC-028).
   */
  public static String select(String hint) {
    return hint == null ? "SELECT " : "SELECT /*+ " + hint + " */ ";
  }

  /** {@code FROM <table> [WHERE (<where>)]}: the scope of a table in the queries file. */
  public static String fromWhere(String table, String where) {
    StringBuilder sql = new StringBuilder("FROM ").append(SqlIdentifiers.quote(table));
    if (where != null) {
      // on lines of its own, so that a trailing line comment ends before the closing parenthesis
      sql.append(" WHERE (\n").append(where.strip()).append("\n)");
    }
    return sql.toString();
  }

  /** Matches the dataset rows and target rows of one key (DEC-027). */
  private void match(Shape shape, List<Object[]> rows, List<Target> targets, Writes writes)
      throws SQLException, DataSetException {
    // first by primary key: a row that is still there must not be given another row's, which
    // would collide, nor be taken for another row, since an identity column is not compared
    List<Target> unmatched = new ArrayList<>();
    for (Target target : targets) {
      int found = samePrimaryKey(shape, rows, target.values());
      if (found < 0) {
        unmatched.add(target);
        continue;
      }
      Object[] row = rows.remove(found);
      if (identical(shape, row, target.values())) {
        keep(shape, row, target, writes);
      } else {
        writes.update(row, target.locator());
      }
    }
    List<Target> others = new ArrayList<>();
    for (Target target : unmatched) {
      int found = -1;
      for (int i = 0; i < rows.size() && found < 0; i++) {
        if (identical(shape, rows.get(i), target.values())) {
          found = i;
        }
      }
      if (found < 0) {
        others.add(target);
      } else {
        keep(shape, rows.remove(found), target, writes);
      }
    }
    int pairs = Math.min(rows.size(), others.size());
    for (int i = 0; i < pairs; i++) {
      writes.update(rows.get(i), others.get(i).locator());
    }
    for (Object[] row : rows.subList(pairs, rows.size())) {
      writes.insert(row);
    }
    for (Target target : others.subList(pairs, others.size())) {
      writes.extra(target.locator());
    }
  }

  /** A target row identical to its dataset row outside the LOBs, which may still differ. */
  private static void keep(Shape shape, Object[] row, Target target, Writes writes)
      throws SQLException, DataSetException {
    if (shape.lobs().length > 0) {
      writes.lobs(row, target.locator());
    } else {
      writes.unchanged++;
    }
  }

  /** The position of the dataset row with the target row's primary key, or -1. */
  private static int samePrimaryKey(Shape shape, List<Object[]> rows, Object[] target)
      throws DataSetException {
    if (shape.primary().length == 0) {
      return -1;
    }
    for (int i = 0; i < rows.size(); i++) {
      if (equal(shape, shape.primary(), rows.get(i), target)) {
        return i;
      }
    }
    return -1;
  }

  /** Whether a dataset row and a target row hold the same values outside the key and the LOBs. */
  private static boolean identical(Shape shape, Object[] row, Object[] target)
      throws DataSetException {
    return equal(shape, shape.compared(), row, target);
  }

  private static boolean equal(Shape shape, int[] positions, Object[] row, Object[] target)
      throws DataSetException {
    for (int i : positions) {
      Object a = row[i];
      Object b = target[i];
      if (a == null || b == null) {
        if (a != b) {
          return false;
        }
      } else if (shape.columns()[i].getDataType().compare(a, b) != 0) {
        return false;
      }
    }
    return true;
  }

  private static int compareKeys(Shape shape, Object[] a, Object[] b) {
    for (int k = 0; k < shape.keys().length; k++) {
      int i = shape.keys()[k];
      int order = shape.orders()[k].compareNullable(a[i], b[i]);
      if (order != 0) {
        return order;
      }
    }
    return 0;
  }

  /** Reads the dataset rows of the table one by one, checking they come in key order. */
  private final class DatasetRows {
    private final ITable table;
    private final Shape shape;
    private final String name;
    private int row;
    private Object[] previous;

    DatasetRows(ITable table, Shape shape, String name) {
      this.table = table;
      this.shape = shape;
      this.name = name;
    }

    Object[] next() throws DataSetException {
      if (table == null) {
        return null;
      }
      Column[] columns = shape.columns();
      Object[] values = new Object[columns.length];
      try {
        for (int i = 0; i < columns.length; i++) {
          Object value = table.getValue(row, columns[i].getColumnName());
          values[i] = value == null || value == ITable.NO_VALUE ? null : typed(columns[i], value);
        }
      } catch (RowOutOfBoundsException end) {
        return null;
      }
      row++;
      if (previous != null && compareKeys(shape, previous, values) > 0) {
        throw new InitiumDbException(
            "Table '"
                + name
                + "': row "
                + row
                + " of the dataset comes before the previous row in the order of the key;"
                + " idb-prepare reads the rows of a table merged by key in the order idb-capture"
                + " writes them, so capture the table again or put its rows in key order.");
      }
      previous = values;
      return values;
    }
  }

  /** Reads the target rows, checking they come in key order. */
  private final class TargetCursor {
    private final ResultSet rs;
    private final Shape shape;
    private final String table;
    private Object[] previous;

    TargetCursor(ResultSet rs, Shape shape, String table) {
      this.rs = rs;
      this.shape = shape;
      this.table = table;
    }

    Target next() throws SQLException, DataSetException {
      if (!rs.next()) {
        return null;
      }
      Column[] columns = shape.columns();
      Object[] values = new Object[columns.length];
      int index = 2;
      for (int i : shape.plain()) {
        Object value = columns[i].getDataType().getSqlValue(index++, rs);
        values[i] = value == null ? null : typed(columns[i], value);
      }
      if (previous != null && compareKeys(shape, previous, values) > 0) {
        throw new InitiumDbException(
            "Table '"
                + table
                + "': the database returned its rows out of the order of the key, so they cannot"
                + " be matched with the dataset; the key columns have a type or collation that"
                + " idb-prepare cannot order.");
      }
      previous = values;
      return new Target(rs.getString(1), values);
    }
  }

  /**
   * The statements of one merged table, sent while the target is read: every {@link
   * BatchedUpsertOperation#BATCH_SIZE} statements the pending deletes, updates, LOB updates and
   * inserts are sent, in that order, and committed (DEC-022).
   */
  private final class Writes {
    private final Connection connection;
    private final String table;
    private final Shape shape;
    private final boolean delete;
    private final int guardBinds;
    private PreparedStatement deletes;
    private PreparedStatement updates;
    private PreparedStatement lobUpdates;
    private PreparedStatement inserts;
    private int pendingDeletes;
    private int pendingUpdates;
    private int pendingLobs;
    private int pendingInserts;

    /** The locators of the extra rows deleted once every table is applied, or null. */
    final LocatorList later;

    long unchanged;
    long lobCandidates;
    long lobUpdated;
    long updated;
    long inserted;
    long extra;
    long deleted;

    Writes(Connection connection, String table, Shape shape, boolean delete, boolean later) {
      this.connection = connection;
      this.table = table;
      this.shape = shape;
      this.delete = delete;
      this.later = later ? new LocatorList() : null;
      this.guardBinds = shape.lobs().length > 0 ? count(engine.lobDiffers("c"), '?') : 0;
    }

    void insert(Object[] row) throws SQLException, DataSetException {
      if (inserts == null) {
        inserts = connection.prepareStatement(insertSql(table, shape));
      }
      Column[] columns = shape.columns();
      for (int i = 0; i < columns.length; i++) {
        bind(inserts, i + 1, columns[i], row[i]);
      }
      inserts.addBatch();
      pendingInserts++;
      added();
    }

    void update(Object[] row, String locator) throws SQLException, DataSetException {
      if (updates == null) {
        updates = connection.prepareStatement(updateSql(table, shape, false));
      }
      int index = 1;
      for (int i : shape.set()) {
        bind(updates, index++, shape.columns()[i], row[i]);
      }
      engine.bindLocator(updates, index, locator);
      updates.addBatch();
      pendingUpdates++;
      added();
    }

    /** A row identical outside its LOBs: they are rewritten only where they differ. */
    void lobs(Object[] row, String locator) throws SQLException, DataSetException {
      lobCandidates++;
      if (lobUpdates == null) {
        lobUpdates = connection.prepareStatement(updateSql(table, shape, true));
      }
      Column[] columns = shape.columns();
      int index = 1;
      for (int i : shape.lobs()) {
        bind(lobUpdates, index++, columns[i], row[i]);
      }
      index = engine.bindLocator(lobUpdates, index, locator);
      for (int i : shape.lobs()) {
        for (int n = 0; n < guardBinds; n++) {
          bind(lobUpdates, index++, columns[i], row[i]);
        }
      }
      lobUpdates.addBatch();
      pendingLobs++;
      added();
    }

    /** A target row the dataset does not hold. */
    void extra(String locator) throws SQLException {
      extra++;
      if (!delete) {
        return;
      }
      if (later != null) {
        later.add(locator);
        return;
      }
      if (deletes == null) {
        deletes = connection.prepareStatement(deleteSql(table));
      }
      engine.bindLocator(deletes, 1, locator);
      deletes.addBatch();
      pendingDeletes++;
      added();
    }

    private void added() throws SQLException {
      if (pendingDeletes + pendingUpdates + pendingLobs + pendingInserts
          >= BatchedUpsertOperation.BATCH_SIZE) {
        send();
      }
    }

    private void send() throws SQLException {
      if (pendingDeletes > 0) {
        deleted += changed(deletes);
      }
      if (pendingUpdates > 0) {
        updated += changed(updates);
      }
      if (pendingLobs > 0) {
        lobUpdated += changed(lobUpdates);
      }
      if (pendingInserts > 0) {
        inserted += changed(inserts);
      }
      pendingDeletes = 0;
      pendingUpdates = 0;
      pendingLobs = 0;
      pendingInserts = 0;
      DbUnitRefreshOperation.commitIfManual(connection);
    }

    void finish() throws SQLException {
      try {
        send();
      } finally {
        for (PreparedStatement statement :
            new PreparedStatement[] {deletes, updates, lobUpdates, inserts}) {
          if (statement != null) {
            statement.close();
          }
        }
      }
    }
  }

  /** Sends a statement's batch and returns the rows the database reports changed. */
  private static long changed(PreparedStatement statement) throws SQLException {
    long changed = 0;
    for (int count : statement.executeBatch()) {
      // a driver that does not report the count reports success
      changed += count == Statement.SUCCESS_NO_INFO ? 1 : Math.max(count, 0);
    }
    return changed;
  }

  private String updateSql(String table, Shape shape, boolean lobsOnly) {
    Column[] columns = shape.columns();
    int[] set = lobsOnly ? shape.lobs() : shape.set();
    StringBuilder sql = new StringBuilder("UPDATE ").append(SqlIdentifiers.quote(table));
    for (int n = 0; n < set.length; n++) {
      sql.append(n == 0 ? " SET " : ", ")
          .append(SqlIdentifiers.quote(columns[set[n]].getColumnName()))
          .append(" = ?");
    }
    sql.append(" WHERE ").append(engine.locatorMatches());
    if (lobsOnly) {
      for (int n = 0; n < set.length; n++) {
        sql.append(n == 0 ? " AND (" : " OR ")
            .append(engine.lobDiffers(SqlIdentifiers.quote(columns[set[n]].getColumnName())));
      }
      sql.append(")");
    }
    return sql.toString();
  }

  private String insertSql(String table, Shape shape) {
    List<String> names = new ArrayList<>();
    for (Column column : shape.columns()) {
      names.add(SqlIdentifiers.quote(column.getColumnName()));
    }
    return "INSERT INTO "
        + SqlIdentifiers.quote(table)
        + " ("
        + String.join(", ", names)
        + ")"
        + engine.insertOverride()
        + " VALUES ("
        + String.join(", ", names.stream().map(name -> "?").toList())
        + ")";
  }

  private String deleteSql(String table) {
    return "DELETE FROM " + SqlIdentifiers.quote(table) + " WHERE " + engine.locatorMatches();
  }

  /**
   * The deferred deletes of one table, in batches, each committed (DEC-022). When the table
   * references itself, a row is deleted only once no other row references it: each round goes from
   * the last row to the first and keeps for the next round the rows still referenced, so a child
   * row is always deleted before its parent. When a round deletes nothing, the rows left are
   * deleted without the condition, and the database reports a row still referenced.
   */
  private void delete(Connection connection, Deletion deletion) throws SQLException {
    long expected = deletion.locators().size();
    if (expected == 0) {
      return;
    }
    String table = deletion.table();
    long deleted = 0;
    try {
      LocatorList remaining = deletion.locators();
      while (deletion.guard() != null && remaining.size() > 0) {
        LocatorList referenced = new LocatorList();
        String sql =
            "DELETE FROM "
                + SqlIdentifiers.quote(table)
                + " idb_row WHERE "
                + engine.locatorMatches()
                + " AND "
                + deletion.guard();
        long round = deleteBatches(connection, sql, remaining, referenced);
        deleted += round;
        if (round == 0) {
          break;
        }
        remaining = referenced;
      }
      if (remaining.size() > 0) {
        deleted += deleteBatches(connection, deleteSql(table), remaining, null);
      }
    } catch (SQLException e) {
      throw BatchedUpsertOperation.inTable(table, e);
    }
    // a row changed since it was read has another locator (PostgreSQL) and is not deleted
    report.accept(
        "  "
            + table
            + ": "
            + (deleted == expected ? deleted : deleted + " of " + expected)
            + " deleted");
  }

  /**
   * Deletes the rows of {@code locators} with {@code sql} and returns how many it deleted. With a
   * {@code referenced} list, the locators are visited from the last to the first and each one that
   * deletes nothing is added to it.
   */
  private long deleteBatches(
      Connection connection, String sql, LocatorList locators, LocatorList referenced)
      throws SQLException {
    long[] deleted = {0};
    List<String> pending = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      LocatorList.Visitor visitor =
          locator -> {
            engine.bindLocator(statement, 1, locator);
            statement.addBatch();
            pending.add(locator);
            if (pending.size() == BatchedUpsertOperation.BATCH_SIZE) {
              deleted[0] += deleteBatch(statement, pending, referenced);
              DbUnitRefreshOperation.commitIfManual(connection);
            }
          };
      if (referenced == null) {
        locators.forEach(visitor);
      } else {
        locators.forEachReversed(visitor);
      }
      if (!pending.isEmpty()) {
        deleted[0] += deleteBatch(statement, pending, referenced);
        DbUnitRefreshOperation.commitIfManual(connection);
      }
    }
    return deleted[0];
  }

  private static long deleteBatch(
      PreparedStatement statement, List<String> pending, LocatorList referenced)
      throws SQLException {
    int[] counts = statement.executeBatch();
    long deleted = 0;
    for (int i = 0; i < counts.length; i++) {
      // a driver that does not report the count reports success
      if (counts[i] == Statement.SUCCESS_NO_INFO || counts[i] > 0) {
        deleted += counts[i] == Statement.SUCCESS_NO_INFO ? 1 : counts[i];
      } else if (referenced != null && i < pending.size()) {
        referenced.add(pending.get(i));
      }
    }
    pending.clear();
    return deleted;
  }

  private static void bind(PreparedStatement statement, int index, Column column, Object value)
      throws SQLException, DataSetException {
    if (value == null) {
      statement.setNull(index, column.getDataType().getSqlType());
    } else {
      column.getDataType().setSqlValue(value, index, statement);
    }
  }

  private static int count(String text, char c) {
    return (int) text.chars().filter(ch -> ch == c).count();
  }

  private static boolean isLob(Column column) {
    return LOB_TYPES.contains(column.getDataType().getSqlType());
  }

  private static int indexOf(List<Column> columns, String name) {
    for (int i = 0; i < columns.size(); i++) {
      if (columns.get(i).getColumnName().equalsIgnoreCase(name)) {
        return i;
      }
    }
    return -1;
  }

  private static boolean contains(int[] values, int value) {
    for (int v : values) {
      if (v == value) {
        return true;
      }
    }
    return false;
  }

  private static int[] ints(List<Integer> values) {
    return values.stream().mapToInt(Integer::intValue).toArray();
  }
}

package cl.etimo.initiumdb.db;

import java.sql.SQLException;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.IDataSet;
import org.dbunit.dataset.ITable;
import org.dbunit.dataset.ITableIterator;
import org.dbunit.dataset.ITableMetaData;
import org.dbunit.dataset.NoSuchTableException;

/**
 * The database as InitiumDb and DBUnit's operations look tables up in it: by name, through {@link
 * SessionTables} (DEC-029). It replaces DBUnit's listing of one schema (or, without one, of every
 * schema), which misses tables reached through synonyms or the {@code search_path} and mixes tables
 * of the same name. Tables are only ever looked up, never listed or read through it.
 */
public final class SessionDataSet implements IDataSet {

  private final SessionTables tables;

  public SessionDataSet(SessionTables tables) {
    this.tables = tables;
  }

  /** The tables of the session, as looked up so far. */
  public SessionTables tables() {
    return tables;
  }

  @Override
  public ITableMetaData getTableMetaData(String tableName) throws DataSetException {
    ITableMetaData meta;
    try {
      meta = tables.metaData(tableName);
    } catch (SQLException e) {
      throw new DataSetException(e);
    }
    if (meta == null) {
      throw new NoSuchTableException(tableName);
    }
    return meta;
  }

  @Override
  public String[] getTableNames() {
    throw unsupported();
  }

  @Override
  public ITable getTable(String tableName) {
    throw unsupported();
  }

  @Override
  @Deprecated
  public ITable[] getTables() {
    throw unsupported();
  }

  @Override
  public ITableIterator iterator() {
    throw unsupported();
  }

  @Override
  public ITableIterator reverseIterator() {
    throw unsupported();
  }

  @Override
  public boolean isCaseSensitiveTableNames() {
    return true;
  }

  private static UnsupportedOperationException unsupported() {
    return new UnsupportedOperationException("The tables of the session are only looked up.");
  }
}

package cl.etimo.initiumdb.db;

import java.sql.SQLException;
import org.dbunit.DatabaseUnitException;
import org.dbunit.database.IDatabaseConnection;
import org.dbunit.dataset.IDataSet;
import org.dbunit.dataset.ITable;
import org.dbunit.dataset.ITableIterator;
import org.dbunit.operation.AbstractOperation;

/**
 * An operation that applies a dataset table by table, in its declared order, so that each table can
 * be applied by the operation it needs (DEC-027).
 */
public abstract class TableOperation extends AbstractOperation {

  @Override
  public void execute(IDatabaseConnection connection, IDataSet dataSet)
      throws DatabaseUnitException, SQLException {
    IDataSet database = connection.createDataSet();
    ITableIterator tables = dataSet.iterator();
    while (tables.next()) {
      apply(connection, database, tables.getTable());
    }
  }

  /**
   * Applies one dataset table. {@code database} is the dataset of the connected schema, where the
   * table's metadata is looked up.
   */
  public abstract void apply(IDatabaseConnection connection, IDataSet database, ITable table)
      throws DatabaseUnitException, SQLException;
}

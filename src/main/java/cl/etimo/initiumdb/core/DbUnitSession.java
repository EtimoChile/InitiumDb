package cl.etimo.initiumdb.core;

import cl.etimo.initiumdb.db.DatabaseEngine;
import cl.etimo.initiumdb.db.SessionDataSet;
import cl.etimo.initiumdb.db.SessionTables;
import java.sql.Connection;
import java.sql.SQLException;
import org.dbunit.DatabaseUnitException;
import org.dbunit.database.DatabaseConnection;
import org.dbunit.database.IDatabaseConnection;
import org.dbunit.dataset.IDataSet;

/** Opens a DBUnit connection configured for an engine. */
final class DbUnitSession {

  private DbUnitSession() {}

  /**
   * The session's schema is already set on {@code connection} ({@link DatabaseEngine#useSchema}).
   * DBUnit is given none, so the SQL it generates is unqualified and reaches each table as
   * InitiumDb's own SQL does; tables are looked up by {@link SessionTables} (DEC-029). The returned
   * connection is not closed by callers: the JDBC connection stays theirs.
   */
  static IDatabaseConnection open(Connection connection, DatabaseEngine engine)
      throws DatabaseUnitException {
    IDatabaseConnection dbunit = new SessionConnection(connection, engine);
    engine.configure(dbunit.getConfig());
    return dbunit;
  }

  private static final class SessionConnection extends DatabaseConnection {

    private final DatabaseEngine engine;
    private IDataSet dataSet;

    SessionConnection(Connection connection, DatabaseEngine engine) throws DatabaseUnitException {
      super(connection);
      this.engine = engine;
    }

    @Override
    public IDataSet createDataSet() throws SQLException {
      if (dataSet == null) {
        dataSet = new SessionDataSet(new SessionTables(engine, getConnection(), getConfig()));
      }
      return dataSet;
    }
  }
}

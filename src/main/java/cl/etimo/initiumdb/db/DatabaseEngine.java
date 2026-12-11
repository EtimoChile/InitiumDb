package cl.etimo.initiumdb.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import org.dbunit.database.DatabaseConfig;
import org.dbunit.dataset.Column;

/**
 * Engine contract: the minimal engine-specific behavior InitiumDb needs on top of DBUnit. A thin
 * profile (DEC-004), not an adapter hierarchy.
 */
public interface DatabaseEngine {

  /** Engine name as written in environment files ({@code oracle}, {@code postgresql}). */
  String name();

  /** Applies the DBUnit settings this engine needs (data type factory and engine features). */
  void configure(DatabaseConfig config);

  /**
   * Makes {@code schema} the default schema of the session so unqualified table names resolve to
   * it. The schema is used exactly as written (same case as the data dictionary) and quoted. A
   * {@code null} or blank schema leaves the session unchanged.
   */
  void useSchema(Connection connection, String schema) throws SQLException;

  /**
   * How the session resolves unqualified names now, after the pre hook may have changed it: the
   * {@code CURRENT_SCHEMA} on Oracle, the {@code search_path} on PostgreSQL. {@link
   * #restoreSessionSchema} applies it to another connection, so the target of a table merged by key
   * is read from the table the merge writes (DEC-027).
   */
  String sessionSchema(Connection connection) throws SQLException;

  /** Makes {@code connection} resolve unqualified names as {@link #sessionSchema} read them. */
  void restoreSessionSchema(Connection connection, String sessionSchema) throws SQLException;

  /**
   * The table that unqualified SQL reaches through {@code name} when the session's schema holds no
   * table of that name, or empty when it reaches none (DEC-029): Oracle follows a synonym,
   * PostgreSQL the later schemas of the {@code search_path}. Defaults to empty.
   */
  default Optional<StoredTable> tableElsewhere(Connection connection, String name)
      throws SQLException {
    return Optional.empty();
  }

  /**
   * The foreign keys referencing {@code table} that the database enforces, on this connection and
   * in its current state, when rows of the table are deleted (DEC-029). A disabled constraint, or
   * one whose triggers do not fire in this session, is left out.
   */
  List<Reference> enforcedReferences(Connection connection, StoredTable table) throws SQLException;

  /**
   * The operation that applies a dataset by updating matching rows and inserting missing ones.
   * Defaults to DBUnit's {@code REFRESH} ({@link DbUnitRefreshOperation}); an engine may replace it
   * with a faster one that gives the same result.
   */
  default TableOperation refreshOperation() {
    return new DbUnitRefreshOperation();
  }

  /**
   * The order of a key column of a table applied by the ordered merge (DEC-027), or {@code null}
   * when its type cannot be a key. Defaults to {@link KeyOrder#standard}, which orders no text; an
   * engine supplies a binary order for its text types.
   */
  default KeyOrder keyOrder(Column column) {
    return KeyOrder.standard(column);
  }

  /**
   * Prepares a session that reads rows in key order (Oracle sets a binary {@code NLS_SORT}).
   * Defaults to nothing.
   */
  default void keyOrderSession(Connection connection) throws SQLException {}

  /**
   * The {@code ORDER BY} expression of key column {@code column} of {@code table} on this database,
   * with {@code %s} for the quoted column. It must sort as {@link #keyOrder} compares; the plain
   * column is preferred where the database already sorts it that way, so that an index on the key
   * can serve the order. Defaults to the expression of {@link #keyOrder}.
   */
  default String keyOrderExpression(Connection connection, String table, Column column)
      throws SQLException {
    return keyOrder(column).expression();
  }

  /** Select-list expression that reads a row's locator as text (Oracle {@code ROWID}). */
  String locator();

  /**
   * Condition that matches the row whose locator, as {@link #locator} read it, is bound by {@link
   * #bindLocator}.
   */
  String locatorMatches();

  /**
   * Binds a locator to the placeholders of {@link #locatorMatches} starting at {@code index} and
   * returns the index after them. By default the condition has one placeholder for the whole text.
   */
  default int bindLocator(PreparedStatement statement, int index, String locator)
      throws SQLException {
    statement.setString(index, locator);
    return index + 1;
  }

  /**
   * Condition true when LOB column {@code column} differs from a bound value, NULL included. Its
   * placeholders all take that same value.
   */
  String lobDiffers(String column);

  /**
   * Text placed between the column list and {@code VALUES} of an {@code INSERT} so that identity
   * columns accept the dataset's value. Defaults to none.
   */
  default String insertOverride() {
    return "";
  }

  /** Whether the database stores an empty string as NULL (Oracle). Defaults to false. */
  default boolean emptyTextIsNull() {
    return false;
  }

  /**
   * Reads column {@code column} of the current row for a hook variable (DEC-020). Dates, times and
   * timestamps without time zone are read as {@link java.time.LocalDate}, {@link
   * java.time.LocalTime} and {@link java.time.LocalDateTime}, free of the JVM's time zone (DEC-015)
   * and with their full fraction; anything else as the driver's own object.
   */
  default Object hookValue(ResultSet rows, int column) throws SQLException {
    return switch (rows.getMetaData().getColumnType(column)) {
      case Types.DATE -> rows.getObject(column, LocalDate.class);
      // java.sql.Time keeps only milliseconds
      case Types.TIME -> rows.getObject(column, LocalTime.class);
      case Types.TIMESTAMP -> rows.getObject(column, LocalDateTime.class);
      default -> rows.getObject(column);
    };
  }

  /**
   * Writes a non-null hook variable as an SQL literal of this engine (DEC-020), or empty when its
   * type has no supported literal. {@code jdbcType} and {@code typeName} come from the variable's
   * column metadata. Defaults to {@link SqlLiterals#standard}.
   */
  default Optional<String> literal(Object value, int jdbcType, String typeName) {
    return SqlLiterals.standard(value, jdbcType);
  }

  /**
   * The index after an engine-specific quoted section starting at {@code start} of a hook statement
   * (such as PostgreSQL's {@code E'...'}), or {@code -1} when none starts there; hook variable
   * references inside it are left as written (DEC-020). Standard {@code '...'} and {@code "..."}
   * are handled by the caller. Defaults to none.
   */
  default int quotedSectionEnd(String sql, int start) {
    return -1;
  }

  /**
   * Binds a hook variable (DEC-020), {@code null} included, so the database receives it with the
   * type of the column it was read from. {@code jdbcType} and {@code typeName} come from that
   * column's metadata. Defaults to {@code setNull} with the JDBC type, or {@code setObject}.
   */
  default void bindHookValue(
      PreparedStatement statement, int index, Object value, int jdbcType, String typeName)
      throws SQLException {
    if (value == null) {
      statement.setNull(index, jdbcType);
    } else {
      statement.setObject(index, value);
    }
  }
}

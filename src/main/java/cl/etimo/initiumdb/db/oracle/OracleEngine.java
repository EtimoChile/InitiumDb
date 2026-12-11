package cl.etimo.initiumdb.db.oracle;

import cl.etimo.initiumdb.db.DatabaseEngine;
import cl.etimo.initiumdb.db.FloatingPointDataType;
import cl.etimo.initiumdb.db.KeyOrder;
import cl.etimo.initiumdb.db.LocalTimestampDataType;
import cl.etimo.initiumdb.db.Reference;
import cl.etimo.initiumdb.db.References;
import cl.etimo.initiumdb.db.SqlIdentifiers;
import cl.etimo.initiumdb.db.SqlLiterals;
import cl.etimo.initiumdb.db.StoredTable;
import cl.etimo.initiumdb.db.TableOperation;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.dbunit.database.DatabaseConfig;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.datatype.DataType;
import org.dbunit.dataset.datatype.DataTypeException;
import org.dbunit.ext.oracle.Oracle10DataTypeFactory;

/** Oracle profile. */
public final class OracleEngine implements DatabaseEngine {

  @Override
  public String name() {
    return "oracle";
  }

  @Override
  public void configure(DatabaseConfig config) {
    config.setProperty(DatabaseConfig.PROPERTY_DATATYPE_FACTORY, new DataTypes());
    config.setProperty(DatabaseConfig.PROPERTY_ESCAPE_PATTERN, "\"?\"");
    config.setProperty(DatabaseConfig.FEATURE_CASE_SENSITIVE_TABLE_NAMES, true);
    config.setProperty(DatabaseConfig.FEATURE_SKIP_ORACLE_RECYCLEBIN_TABLES, true);
  }

  @Override
  public TableOperation refreshOperation() {
    return new OracleMergeOperation();
  }

  /**
   * Text keys are ordered by the bytes of their UTF-8 encoding, whatever the database character
   * set, the session's NLS settings and the column's collation; that is the order of Unicode code
   * points (DEC-027). {@code CHAR} values are blank-padded to the column length.
   */
  @Override
  public KeyOrder keyOrder(Column column) {
    return switch (column.getDataType().getSqlType()) {
      case Types.VARCHAR, Types.NVARCHAR ->
          new KeyOrder("UTL_I18N.STRING_TO_RAW(%s, 'AL32UTF8')", KeyOrder.CODE_POINTS);
      case Types.CHAR, Types.NCHAR ->
          new KeyOrder("UTL_I18N.STRING_TO_RAW(%s, 'AL32UTF8')", KeyOrder.BLANK_PADDED);
      default -> DatabaseEngine.super.keyOrder(column);
    };
  }

  /** {@code ORDER BY} follows {@code NLS_SORT}, which the session language may make linguistic. */
  @Override
  public void keyOrderSession(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute("ALTER SESSION SET NLS_SORT = BINARY");
    }
  }

  /**
   * With a binary {@code NLS_SORT}, {@code CHAR} and {@code VARCHAR2} sort by the bytes of the
   * database character set; in AL32UTF8 that is the UTF-8 order of {@link #keyOrder}, so the plain
   * column is used and an index on it can serve the order. Other character sets, and the national
   * types ({@code NCHAR}, {@code NVARCHAR2}: AL16UTF16 or CESU-8), are converted. So is a column
   * declared with a linguistic or case-insensitive collation ({@code BINARY_CI}, {@code GENERIC_M},
   * ...), which {@code NLS_SORT} does not override.
   */
  @Override
  public String keyOrderExpression(Connection connection, String table, Column column)
      throws SQLException {
    String type = column.getSqlTypeName() == null ? "" : column.getSqlTypeName();
    String expression = keyOrder(column).expression();
    if (Set.of("CHAR", "VARCHAR2").contains(type.toUpperCase(Locale.ROOT))
        && "AL32UTF8".equals(characterSet(connection))
        && bySessionSort(connection, table, column)) {
      return "%s";
    }
    return expression;
  }

  /**
   * Whether the column sorts as the session's {@code NLS_SORT} says, and not as a collation of its
   * own. {@code COLLATION} (Oracle 12.2) names the collation of the column; databases without it
   * have no column collations, and a table without rows has nothing to order.
   */
  private static boolean bySessionSort(Connection connection, String table, Column column)
      throws SQLException {
    String sql =
        "SELECT COLLATION("
            + SqlIdentifiers.quote(column.getColumnName())
            + ") FROM "
            + SqlIdentifiers.quote(table)
            + " WHERE ROWNUM = 1";
    try (Statement statement = connection.createStatement();
        ResultSet rs = statement.executeQuery(sql)) {
      return !rs.next() || Set.of("BINARY", "USING_NLS_COMP").contains(rs.getString(1));
    } catch (SQLException e) {
      if (e.getErrorCode() == INVALID_IDENTIFIER) {
        return true;
      }
      throw e;
    }
  }

  private static String characterSet(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT VALUE FROM NLS_DATABASE_PARAMETERS WHERE PARAMETER = 'NLS_CHARACTERSET'")) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  @Override
  public String locator() {
    return "ROWIDTOCHAR(ROWID)";
  }

  @Override
  public String locatorMatches() {
    return "ROWID = CHARTOROWID(?)";
  }

  /** {@code DBMS_LOB.COMPARE} is NULL when either side is, so NULL is handled apart. */
  @Override
  public String lobDiffers(String column) {
    return "("
        + column
        + " IS NULL AND ? IS NOT NULL OR "
        + column
        + " IS NOT NULL AND ? IS NULL OR DBMS_LOB.COMPARE("
        + column
        + ", ?) <> 0)";
  }

  @Override
  public boolean emptyTextIsNull() {
    return true;
  }

  /**
   * DBUnit's Oracle types, with {@code DATE} and {@code TIMESTAMP} free of the JVM's time zone,
   * {@code FLOAT} (a decimal type of up to 38 digits) kept exact, and {@code BINARY_DOUBLE} and
   * {@code BINARY_FLOAT} bound as themselves rather than as {@code NUMBER}.
   */
  private static final class DataTypes extends Oracle10DataTypeFactory {
    @Override
    public DataType createDataType(int sqlType, String sqlTypeName) throws DataTypeException {
      String name = sqlTypeName == null ? "" : sqlTypeName.toUpperCase(Locale.ROOT);
      return switch (name) {
        case "FLOAT" -> DataType.NUMERIC;
        case "BINARY_DOUBLE" ->
            FloatingPointDataType.boundAs(false, FloatingPointDataType.ORACLE_BINARY_DOUBLE);
        case "BINARY_FLOAT" ->
            FloatingPointDataType.boundAs(true, FloatingPointDataType.ORACLE_BINARY_FLOAT);
        default ->
            LocalTimestampDataType.withoutTimeZone(
                super.createDataType(sqlType, sqlTypeName), sqlTypeName);
      };
    }
  }

  /** {@code DATE} holds a time of day, so it is read as a {@link LocalDateTime} (DEC-020). */
  @Override
  public Object hookValue(ResultSet rows, int column) throws SQLException {
    if (isDate(rows.getMetaData().getColumnTypeName(column))) {
      return rows.getObject(column, LocalDateTime.class);
    }
    return DatabaseEngine.super.hookValue(rows, column);
  }

  /**
   * An alternative-quoted literal {@code q'X...X'} or {@code nq'X...X'} (not the end of a longer
   * name), closed by {@code X}, or its pair for {@code [ { < (}, followed by a quote.
   */
  @Override
  public int quotedSectionEnd(String sql, int start) {
    if (start > 0 && isNamePart(sql.charAt(start - 1))) {
      return -1;
    }
    int q = start;
    if (Character.toLowerCase(sql.charAt(q)) == 'n') {
      q++;
    }
    if (q + 2 >= sql.length()
        || Character.toLowerCase(sql.charAt(q)) != 'q'
        || sql.charAt(q + 1) != '\'') {
      return -1;
    }
    char open = sql.charAt(q + 2);
    char close =
        switch (open) {
          case '[' -> ']';
          case '{' -> '}';
          case '<' -> '>';
          case '(' -> ')';
          default -> open;
        };
    int end = sql.indexOf(close + "'", q + 3);
    return end < 0 ? sql.length() : end + 2;
  }

  private static boolean isNamePart(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '#';
  }

  /**
   * {@code BINARY_DOUBLE} and {@code BINARY_FLOAT} are bound as themselves, {@code NULL} included:
   * bound untyped, the driver would send a {@code NUMBER}, which overflows past 1E126 and has no
   * {@code NaN} (as {@link FloatingPointDataType#boundAs} does for datasets).
   */
  @Override
  public void bindHookValue(
      PreparedStatement statement, int index, Object value, int jdbcType, String typeName)
      throws SQLException {
    String name = typeName == null ? "" : typeName.toUpperCase(Locale.ROOT);
    Integer bindType =
        switch (name) {
          case "BINARY_DOUBLE" -> FloatingPointDataType.ORACLE_BINARY_DOUBLE;
          case "BINARY_FLOAT" -> FloatingPointDataType.ORACLE_BINARY_FLOAT;
          default -> null;
        };
    if (bindType == null) {
      DatabaseEngine.super.bindHookValue(statement, index, value, jdbcType, typeName);
    } else if (value == null) {
      statement.setNull(index, bindType);
    } else {
      statement.setObject(index, value, bindType);
    }
  }

  /**
   * The standard literals, except {@code DATE}, written with {@code TO_DATE} and an explicit format
   * because the ANSI {@code DATE '...'} literal drops the time of day, {@code FLOAT}, an exact
   * number whatever JDBC type the driver reports, and {@code BOOLEAN}, which is not supported.
   */
  @Override
  public Optional<String> literal(Object value, int jdbcType, String typeName) {
    if (isDate(typeName)) {
      return value instanceof LocalDateTime date
          ? Optional.of("TO_DATE('" + SqlLiterals.dateTime(date) + "', 'YYYY-MM-DD HH24:MI:SS')")
          : Optional.empty();
    }
    if (jdbcType == Types.BOOLEAN || jdbcType == Types.BIT) {
      return Optional.empty();
    }
    // FLOAT is a decimal NUMBER of up to 38 digits, read as a BigDecimal whatever type is reported
    if (typeName != null
        && typeName.equalsIgnoreCase("FLOAT")
        && value instanceof java.math.BigDecimal decimal) {
      return Optional.of(decimal.toPlainString());
    }
    return SqlLiterals.standard(value, jdbcType);
  }

  private static boolean isDate(String typeName) {
    return typeName != null && typeName.equalsIgnoreCase("DATE");
  }

  /** ORA-00904: where a database without {@code COLLATION} reports the function. */
  private static final int INVALID_IDENTIFIER = 904;

  /** Synonyms may point to synonyms; a loop of them ends here. */
  private static final int SYNONYM_DEPTH = 32;

  /**
   * The table behind a synonym (DEC-029): a private synonym of the session's schema, or else, when
   * that schema holds no object of the name, a public synonym; a synonym pointing to another
   * synonym is followed, and one over a database link reaches no table here.
   */
  @Override
  public Optional<StoredTable> tableElsewhere(Connection connection, String name)
      throws SQLException {
    String schema = connection.getSchema();
    Optional<String[]> target = synonym(connection, schema, name);
    if (target.isEmpty() && !hasObject(connection, schema, name)) {
      target = synonym(connection, "PUBLIC", name);
    }
    for (int depth = 0; depth < SYNONYM_DEPTH && target.isPresent(); depth++) {
      String[] next = target.get();
      if (next[2] != null) {
        return Optional.empty();
      }
      if (isTable(connection, next[0], next[1])) {
        return Optional.of(new StoredTable(next[0], next[1]));
      }
      target = synonym(connection, next[0], next[1]);
    }
    return Optional.empty();
  }

  /** The owner, name and database link a synonym points to. */
  private static Optional<String[]> synonym(Connection connection, String owner, String name)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT TABLE_OWNER, TABLE_NAME, DB_LINK FROM ALL_SYNONYMS"
                + " WHERE OWNER = ? AND SYNONYM_NAME = ?")) {
      statement.setString(1, owner);
      statement.setString(2, name);
      try (ResultSet rs = statement.executeQuery()) {
        return rs.next()
            ? Optional.of(new String[] {rs.getString(1), rs.getString(2), rs.getString(3)})
            : Optional.empty();
      }
    }
  }

  /** Whether the schema holds an object that an unqualified name reaches before public synonyms. */
  private static boolean hasObject(Connection connection, String owner, String name)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT 1 FROM ALL_OBJECTS WHERE OWNER = ? AND OBJECT_NAME = ? AND OBJECT_TYPE IN"
                + " ('TABLE', 'VIEW', 'SYNONYM', 'SEQUENCE', 'PROCEDURE', 'FUNCTION', 'PACKAGE',"
                + " 'TYPE', 'MATERIALIZED VIEW')")) {
      statement.setString(1, owner);
      statement.setString(2, name);
      try (ResultSet rs = statement.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isTable(Connection connection, String owner, String name)
      throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT 1 FROM ALL_TABLES WHERE OWNER = ? AND TABLE_NAME = ? AND DROPPED = 'NO'")) {
      statement.setString(1, owner);
      statement.setString(2, name);
      try (ResultSet rs = statement.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * Foreign keys whose constraint is {@code ENABLED} ({@code VALIDATE} or {@code NOVALIDATE}: both
   * check every delete), from any schema whose constraints the user can see.
   */
  @Override
  public List<Reference> enforcedReferences(Connection connection, StoredTable table)
      throws SQLException {
    String sql =
        "SELECT c.OWNER, c.TABLE_NAME, c.CONSTRAINT_NAME, c.DELETE_RULE, cc.COLUMN_NAME,"
            + " pc.COLUMN_NAME"
            + " FROM ALL_CONSTRAINTS p"
            + " JOIN ALL_CONSTRAINTS c ON c.R_OWNER = p.OWNER"
            + " AND c.R_CONSTRAINT_NAME = p.CONSTRAINT_NAME"
            + " JOIN ALL_CONS_COLUMNS cc ON cc.OWNER = c.OWNER"
            + " AND cc.CONSTRAINT_NAME = c.CONSTRAINT_NAME"
            + " JOIN ALL_CONS_COLUMNS pc ON pc.OWNER = p.OWNER"
            + " AND pc.CONSTRAINT_NAME = p.CONSTRAINT_NAME AND pc.POSITION = cc.POSITION"
            + " WHERE p.OWNER = ? AND p.TABLE_NAME = ? AND p.CONSTRAINT_TYPE IN ('P', 'U')"
            + " AND c.CONSTRAINT_TYPE = 'R' AND c.STATUS = 'ENABLED'"
            + " ORDER BY c.OWNER, c.CONSTRAINT_NAME, cc.POSITION";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, table.schema());
      statement.setString(2, table.name());
      try (ResultSet rs = statement.executeQuery()) {
        return References.read(rs, "CASCADE");
      }
    }
  }

  @Override
  public void useSchema(Connection connection, String schema) throws SQLException {
    if (schema == null || schema.isBlank()) {
      return;
    }
    String identifier = SqlIdentifiers.quote(schema);
    try (Statement statement = connection.createStatement()) {
      statement.execute("ALTER SESSION SET CURRENT_SCHEMA = " + identifier);
    }
  }

  @Override
  public String sessionSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rs =
            statement.executeQuery("SELECT SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA') FROM dual")) {
      rs.next();
      return rs.getString(1);
    }
  }

  @Override
  public void restoreSessionSchema(Connection connection, String sessionSchema)
      throws SQLException {
    useSchema(connection, sessionSchema);
  }
}

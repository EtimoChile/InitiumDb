package cl.etimo.initiumdb.db.postgresql;

import cl.etimo.initiumdb.core.InitiumDbException;
import cl.etimo.initiumdb.db.DatabaseEngine;
import cl.etimo.initiumdb.db.FloatingPointDataType;
import cl.etimo.initiumdb.db.KeyOrder;
import cl.etimo.initiumdb.db.LocalTimestampDataType;
import cl.etimo.initiumdb.db.SqlIdentifiers;
import cl.etimo.initiumdb.db.SqlLiterals;
import cl.etimo.initiumdb.db.TableOperation;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.dbunit.database.DatabaseConfig;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.datatype.DataType;
import org.dbunit.dataset.datatype.DataTypeException;
import org.dbunit.ext.postgresql.PostgresqlDataTypeFactory;

/** PostgreSQL profile. */
public final class PostgresqlEngine implements DatabaseEngine {

  @Override
  public String name() {
    return "postgresql";
  }

  @Override
  public void configure(DatabaseConfig config) {
    config.setProperty(DatabaseConfig.PROPERTY_DATATYPE_FACTORY, new DataTypes());
    config.setProperty(DatabaseConfig.PROPERTY_ESCAPE_PATTERN, "\"?\"");
    config.setProperty(DatabaseConfig.FEATURE_CASE_SENSITIVE_TABLE_NAMES, true);
  }

  @Override
  public TableOperation refreshOperation() {
    return new PostgresqlUpsertOperation();
  }

  /**
   * Text keys are ordered by the bytes of their UTF-8 encoding, whatever the database encoding and
   * the column's collation; that is the order of Unicode code points (DEC-027). {@code char(n)}
   * ignores trailing spaces, as PostgreSQL compares it; {@code uuid} sorts as its text. Time zone
   * types are reported as plain timestamps and times by the driver, so they are told apart by name.
   */
  @Override
  public KeyOrder keyOrder(Column column) {
    String typeName = column.getSqlTypeName() == null ? "" : column.getSqlTypeName();
    if (isTimestampTz(typeName) || "timetz".equalsIgnoreCase(typeName) || isBitString(typeName)) {
      return null;
    }
    if ("uuid".equalsIgnoreCase(typeName)) {
      return new KeyOrder("%s", (a, b) -> lower(a).compareTo(lower(b)));
    }
    return switch (column.getDataType().getSqlType()) {
      case Types.VARCHAR ->
          Set.of("varchar", "text").contains(typeName.toLowerCase(Locale.ROOT))
              ? new KeyOrder("convert_to(%s, 'UTF8')", KeyOrder.CODE_POINTS)
              : null;
      case Types.CHAR ->
          "bpchar".equalsIgnoreCase(typeName)
              ? new KeyOrder("convert_to(%s, 'UTF8')", KeyOrder.TRAILING_SPACES_IGNORED)
              : null;
      default -> DatabaseEngine.super.keyOrder(column);
    };
  }

  /**
   * Text sorts by its collation. Where that collation already sorts by code point (libc {@code C}
   * or {@code POSIX}, or the builtin provider), the plain column is used, so an index on it can
   * serve the order; on a UTF8 database any other collation is replaced by {@code "C"}, which sorts
   * by UTF-8 bytes; on other encodings the text is converted to UTF-8.
   */
  @Override
  public String keyOrderExpression(Connection connection, String table, Column column)
      throws SQLException {
    String expression = keyOrder(column).expression();
    if (!expression.startsWith("convert_to(")) {
      return expression;
    }
    String sql =
        "SELECT current_setting('server_encoding'),"
            + " CASE WHEN a.attcollation = 100 THEN to_jsonb(d) ->> 'datlocprovider'"
            + " ELSE to_jsonb(co) ->> 'collprovider' END,"
            + " CASE WHEN a.attcollation = 100 THEN d.datcollate"
            + " ELSE to_jsonb(co) ->> 'collcollate' END"
            + " FROM pg_attribute a JOIN pg_collation co ON co.oid = a.attcollation"
            + " JOIN pg_database d ON d.datname = current_database()"
            + " WHERE a.attrelid = to_regclass(?) AND a.attname = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, SqlIdentifiers.quote(table));
      statement.setString(2, column.getColumnName());
      try (ResultSet rs = statement.executeQuery()) {
        if (!rs.next() || !"UTF8".equals(rs.getString(1))) {
          return expression;
        }
        String provider = rs.getString(2);
        String collate = rs.getString(3);
        boolean codePoint =
            "b".equals(provider)
                || (provider == null || "c".equals(provider))
                    && ("C".equals(collate) || "POSIX".equals(collate));
        return codePoint ? "%s" : "%s COLLATE \"C\"";
      }
    }
  }

  private static String lower(Object uuid) {
    return uuid.toString().toLowerCase(Locale.ROOT);
  }

  /**
   * The physical table and the {@code ctid}: the partitions of a partitioned table and the children
   * of an inherited one are read through it, and each numbers its rows on its own.
   */
  @Override
  public String locator() {
    return "tableoid::text || '/' || ctid::text";
  }

  /** The {@code ctid} first, so that the database fetches the row by it (a TID scan). */
  @Override
  public String locatorMatches() {
    return "ctid = CAST(? AS tid) AND tableoid = CAST(? AS oid)";
  }

  @Override
  public int bindLocator(PreparedStatement statement, int index, String locator)
      throws SQLException {
    int slash = locator.indexOf('/');
    statement.setString(index, locator.substring(slash + 1));
    statement.setString(index + 1, locator.substring(0, slash));
    return index + 2;
  }

  @Override
  public String lobDiffers(String column) {
    return column + " IS DISTINCT FROM ?";
  }

  /** An identity column {@code GENERATED ALWAYS} accepts the dataset's value only with it. */
  @Override
  public String insertOverride() {
    return " OVERRIDING SYSTEM VALUE";
  }

  /**
   * {@code timestamptz} and {@code timetz} are read with their offset; they have no literal
   * (DEC-020).
   */
  @Override
  public Object hookValue(ResultSet rows, int column) throws SQLException {
    String typeName = rows.getMetaData().getColumnTypeName(column);
    if (isTimestampTz(typeName)) {
      return rows.getObject(column, OffsetDateTime.class);
    }
    if ("timetz".equalsIgnoreCase(typeName)) {
      return rows.getObject(column, OffsetTime.class);
    }
    if (isBitString(typeName)) {
      // pgjdbc reads bit(1) as a boolean; its text keeps the bit string
      return rows.getString(column);
    }
    return DatabaseEngine.super.hookValue(rows, column);
  }

  /**
   * The standard literals, except that pgjdbc reports {@code bit(n)} and {@code boolean} both as
   * {@code BIT} (only {@code boolean} gets {@code TRUE}/{@code FALSE}) and {@code timestamptz} as
   * {@code TIMESTAMP} (no literal: time zones are not supported), and that text holding a backslash
   * is written {@code E'...'} with backslashes doubled, so it reads the same whatever {@code
   * standard_conforming_strings} is.
   */
  @Override
  public Optional<String> literal(Object value, int jdbcType, String typeName) {
    String name = typeName == null ? "" : typeName.toLowerCase(Locale.ROOT);
    if ((jdbcType == Types.BIT && !name.equals("bool")) || isTimestampTz(name)) {
      return Optional.empty();
    }
    Optional<String> standard = SqlLiterals.standard(value, jdbcType);
    if (standard.isPresent() && value instanceof String text && text.indexOf('\\') >= 0) {
      return Optional.of("E" + SqlLiterals.text(text.replace("\\", "\\\\")));
    }
    return standard;
  }

  /**
   * PostgreSQL's own quoted sections: an escape string {@code E'...'}, where a backslash escapes the
   * next character, a quote included; a dollar-quoted string {@code $$...$$} or {@code
   * $tag$...$tag$} ({@code $${} always starts an identifier reference); and a block comment, which
   * nests.
   */
  @Override
  public int quotedSectionEnd(String sql, int start) {
    boolean afterName = start > 0 && isNamePart(sql.charAt(start - 1));
    char c = sql.charAt(start);
    if (sql.startsWith("/*", start)) {
      return nestedCommentEnd(sql, start);
    }
    if (c == '$' && !afterName) {
      return dollarQuotedEnd(sql, start);
    }
    if ((c != 'E' && c != 'e')
        || start + 1 >= sql.length()
        || sql.charAt(start + 1) != '\''
        || afterName) {
      return -1;
    }
    return escapeStringEnd(sql, start + 2);
  }

  private static int nestedCommentEnd(String sql, int start) {
    int depth = 0;
    int i = start;
    while (i < sql.length()) {
      if (sql.startsWith("/*", i)) {
        depth++;
        i += 2;
      } else if (sql.startsWith("*/", i)) {
        i += 2;
        if (--depth == 0) {
          return i;
        }
      } else {
        i++;
      }
    }
    return sql.length();
  }

  private static int dollarQuotedEnd(String sql, int start) {
    int i = start + 1;
    if (i < sql.length() && (Character.isLetter(sql.charAt(i)) || sql.charAt(i) == '_')) {
      while (i < sql.length() && isNamePart(sql.charAt(i)) && sql.charAt(i) != '$') {
        i++;
      }
    }
    if (i >= sql.length()
        || sql.charAt(i) != '$'
        || (i == start + 1 && sql.startsWith("$${", start))) {
      return -1;
    }
    String delimiter = sql.substring(start, i + 1);
    int end = sql.indexOf(delimiter, i + 1);
    return end < 0 ? sql.length() : end + delimiter.length();
  }

  private static int escapeStringEnd(String sql, int from) {
    int i = from;
    while (i < sql.length()) {
      char d = sql.charAt(i);
      if (d == '\\') {
        i += 2;
      } else if (d == '\'' && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
        i += 2;
      } else if (d == '\'') {
        return i + 1;
      } else {
        i++;
      }
    }
    return sql.length();
  }

  private static boolean isNamePart(char c) {
    return Character.isLetterOrDigit(c) || c == '_' || c == '$';
  }

  /**
   * pgjdbc reads an enum as a {@code String} and would bind it as {@code varchar}, and binds a bit
   * string (and a {@code NULL} of {@code BIT}) as {@code boolean}, which those columns reject; they
   * are sent untyped ({@code OTHER}) so the server takes the column's type, as {@link
   * TextCastDataType} does for datasets.
   */
  @Override
  public void bindHookValue(
      PreparedStatement statement, int index, Object value, int jdbcType, String typeName)
      throws SQLException {
    if (isEnum(jdbcType, typeName) || isBitString(typeName)) {
      statement.setObject(index, value, Types.OTHER);
    } else {
      DatabaseEngine.super.bindHookValue(statement, index, value, jdbcType, typeName);
    }
  }

  /** The names pgjdbc reports for character columns; any other {@code VARCHAR} is an enum. */
  private static final Set<String> TEXT_TYPES = Set.of("varchar", "text", "bpchar", "char", "name");

  static boolean isEnum(int sqlType, String sqlTypeName) {
    return sqlType == Types.VARCHAR
        && sqlTypeName != null
        && !TEXT_TYPES.contains(sqlTypeName.toLowerCase(Locale.ROOT));
  }

  private static boolean isBitString(String typeName) {
    return "bit".equalsIgnoreCase(typeName) || "varbit".equalsIgnoreCase(typeName);
  }

  private static boolean isTimestampTz(String typeName) {
    return typeName != null && typeName.equalsIgnoreCase("timestamptz");
  }

  @Override
  public void useSchema(Connection connection, String schema) throws SQLException {
    if (schema == null || schema.isBlank()) {
      return;
    }
    // PostgreSQL accepts a search_path naming a schema that does not exist, and the failure only
    // shows later as "relation does not exist"; check it here to fail with the cause.
    if (!schemaExists(connection, schema)) {
      throw new InitiumDbException(
          "Schema '"
              + schema
              + "' does not exist in the database (schema names are case-sensitive).");
    }
    String identifier = SqlIdentifiers.quote(schema);
    try (Statement statement = connection.createStatement()) {
      statement.execute("SET search_path TO " + identifier);
    }
  }

  /**
   * DBUnit's PostgreSQL types, with {@code timestamp} kept free of the JVM's time zone, floating
   * point and {@code numeric} accepting {@code NaN} and the infinities, and the types DBUnit does
   * not know (arrays, enums, {@code json}, {@code interval}, ...) kept as PostgreSQL's own text.
   */
  private static final class DataTypes extends PostgresqlDataTypeFactory {

    @Override
    public DataType createDataType(int sqlType, String sqlTypeName) throws DataTypeException {
      DataType created = super.createDataType(sqlType, sqlTypeName);
      if (created == DataType.NUMERIC || created == DataType.DECIMAL) {
        return NumericDataType.INSTANCE;
      }
      if (created == DataType.UNKNOWN || sqlType == Types.ARRAY || isEnum(sqlType, sqlTypeName)) {
        return TextCastDataType.INSTANCE;
      }
      return FloatingPointDataType.replacing(
          LocalTimestampDataType.withoutTimeZone(created, sqlTypeName));
    }
  }

  private static boolean schemaExists(Connection connection, String schema) throws SQLException {
    try (ResultSet schemas = connection.getMetaData().getSchemas()) {
      while (schemas.next()) {
        if (schema.equals(schemas.getString("TABLE_SCHEM"))) {
          return true;
        }
      }
    }
    return false;
  }
}

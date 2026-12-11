package cl.etimo.initiumdb.db;

import cl.etimo.initiumdb.core.InitiumDbException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.Columns;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.ITableMetaData;

/**
 * How the rows of a key column are ordered (DEC-027): the {@code ORDER BY} expression the database
 * sorts by and the comparator that reproduces that order in Java, so the dataset and the target can
 * be merged as two sorted streams. NULL sorts last on both sides, as an ascending index keeps it.
 *
 * @param expression the {@code ORDER BY} expression, with {@code %s} standing for the quoted column
 * @param comparator compares two non-null values of the column, as its DBUnit data type returns
 *     them
 */
public record KeyOrder(String expression, Comparator<Object> comparator) {

  /**
   * Numbers by value: {@code 1} and {@code 1.00} are equal. PostgreSQL {@code numeric} also holds
   * {@code -Infinity}, {@code Infinity} and {@code NaN}, which it sorts before, after and after
   * every number (infinity included), as read here.
   */
  public static final Comparator<Object> NUMERIC =
      (a, b) -> {
        String x = a.toString();
        String y = b.toString();
        int rank = Integer.compare(numericRank(x), numericRank(y));
        if (rank != 0 || numericRank(x) != 0) {
          return rank;
        }
        return new BigDecimal(x).compareTo(new BigDecimal(y));
      };

  private static int numericRank(String value) {
    return switch (value) {
      case "-Infinity" -> -1;
      case "Infinity" -> 1;
      case "NaN" -> 2;
      default -> 0;
    };
  }

  /** Unsigned bytes, a shorter prefix first ({@code RAW}, {@code bytea}). */
  public static final Comparator<Object> BYTES =
      (a, b) -> Arrays.compareUnsigned((byte[]) a, (byte[]) b);

  /** Text by Unicode code point, which is the byte order of its UTF-8 encoding. */
  public static final Comparator<Object> CODE_POINTS =
      (a, b) -> compareCodePoints(a.toString(), b.toString(), false);

  /**
   * Text compared blank-padded: the shorter value is extended with spaces (Oracle {@code CHAR}).
   */
  public static final Comparator<Object> BLANK_PADDED =
      (a, b) -> compareCodePoints(a.toString(), b.toString(), true);

  /**
   * Text without its trailing spaces (PostgreSQL {@code char(n)} ignores them); only U+0020, since
   * a trailing tab or line break is significant.
   */
  public static final Comparator<Object> TRAILING_SPACES_IGNORED =
      (a, b) ->
          compareCodePoints(
              withoutTrailingSpaces(a.toString()), withoutTrailingSpaces(b.toString()), false);

  private static String withoutTrailingSpaces(String text) {
    int end = text.length();
    while (end > 0 && text.charAt(end - 1) == ' ') {
      end--;
    }
    return text.substring(0, end);
  }

  /** Dates, times, booleans: their natural order, compared as the same class. */
  @SuppressWarnings({"unchecked", "rawtypes"})
  public static final Comparator<Object> NATURAL =
      (a, b) -> {
        if (a instanceof Date x && b instanceof Date y && a.getClass() != b.getClass()) {
          return new java.sql.Timestamp(x.getTime()).compareTo(new java.sql.Timestamp(y.getTime()));
        }
        return ((Comparable) a).compareTo(b);
      };

  /**
   * The order of the column types every engine sorts the same way, by the plain column: numbers,
   * dates and times without time zone, booleans and binary strings. {@code null} for any other type
   * (text, binary floating point, LOBs, intervals, time zones, objects).
   */
  public static KeyOrder standard(Column column) {
    return switch (column.getDataType().getSqlType()) {
      case Types.NUMERIC,
          Types.DECIMAL,
          Types.INTEGER,
          Types.SMALLINT,
          Types.BIGINT,
          Types.TINYINT ->
          new KeyOrder("%s", NUMERIC);
      case Types.DATE, Types.TIME, Types.TIMESTAMP, Types.BOOLEAN, Types.BIT ->
          new KeyOrder("%s", NATURAL);
      case Types.BINARY, Types.VARBINARY -> new KeyOrder("%s", BYTES);
      default -> null;
    };
  }

  /**
   * The key columns of a table, as columns of the database: the primary key or, for a table without
   * one, the declared ones. Fails naming the table when it has both, a declared column does not
   * exist, a column the database assigns is not among them, there is no key at all, or a key column
   * has a type the engine cannot order (DEC-027).
   */
  public static List<Column> keyColumns(
      DatabaseEngine engine,
      ITableMetaData table,
      List<String> declared,
      String file,
      boolean merged)
      throws DataSetException {
    String name = table.getTableName();
    List<Column> keys = new ArrayList<>();
    if (declared.isEmpty()) {
      keys.addAll(Arrays.asList(table.getPrimaryKeys()));
      if (keys.isEmpty()) {
        throw new InitiumDbException(
            "Table '"
                + name
                + "' has no primary key: declare the columns that identify its rows as 'key' in "
                + file
                + ", or add a primary key.");
      }
    } else {
      if (table.getPrimaryKeys().length > 0) {
        throw new InitiumDbException(
            "Table '"
                + name
                + "' has a primary key, which identifies its rows: remove 'key' from it in "
                + file
                + " ('key' is for tables without a primary key).");
      }
      for (String column : declared) {
        Column found = Columns.getColumn(column, table.getColumns());
        if (found == null) {
          throw new InitiumDbException(
              "Key column '"
                  + column
                  + "' of table '"
                  + name
                  + "' in "
                  + file
                  + " is not a column of the table.");
        }
        keys.add(found);
      }
      // the merge never compares or updates a column the database assigns, so a key that leaves
      // one out would report rows as equal that differ in it
      for (Column column : table.getColumns()) {
        if (column.getAutoIncrement() == Column.AutoIncrement.YES && !keys.contains(column)) {
          throw new InitiumDbException(
              "Column '"
                  + column.getColumnName()
                  + "' of table '"
                  + name
                  + "' is assigned by the database, so it must be part of 'key' in "
                  + file
                  + ".");
        }
      }
    }
    for (Column key : keys) {
      // the merge never writes a computed column (DEC-019), so it cannot match rows by one
      if (merged && DbUnitRefreshOperation.isComputed(key)) {
        throw new InitiumDbException(
            "Key column '"
                + key.getColumnName()
                + "' of table '"
                + name
                + "' is a computed column, which cannot be a key; choose the columns it is computed"
                + " from, or others, as 'key' in "
                + file
                + ".");
      }
      // only the merge needs the key in order; any type can be a primary key
      if (merged && engine.keyOrder(key) == null) {
        throw new InitiumDbException(
            "Key column '"
                + key.getColumnName()
                + "' of table '"
                + name
                + "' has type "
                + key.getSqlTypeName()
                + ", which cannot be a key (binary floating point, LOB, interval, time zone and"
                + " object types cannot); choose other columns as 'key' in "
                + file
                + ".");
      }
    }
    return List.copyOf(keys);
  }

  /** The {@code ORDER BY} list of the key of {@code table} on this database, NULL last. */
  public static String orderBy(
      DatabaseEngine engine, Connection connection, String table, List<Column> keys)
      throws SQLException {
    List<String> terms = new ArrayList<>();
    for (Column key : keys) {
      String column = SqlIdentifiers.quote(key.getColumnName());
      String expression = engine.keyOrderExpression(connection, table, key);
      terms.add(String.format(expression, column) + " NULLS LAST");
    }
    return String.join(", ", terms);
  }

  /** Compares two values of the column, NULL last. */
  int compareNullable(Object a, Object b) {
    if (a == null || b == null) {
      return a == null ? (b == null ? 0 : 1) : -1;
    }
    return comparator.compare(a, b);
  }

  private static int compareCodePoints(String a, String b, boolean padded) {
    int i = 0;
    int j = 0;
    while (i < a.length() || j < b.length()) {
      if (!padded && (i >= a.length() || j >= b.length())) {
        return i >= a.length() ? (j >= b.length() ? 0 : -1) : 1;
      }
      int x = i < a.length() ? a.codePointAt(i) : ' ';
      int y = j < b.length() ? b.codePointAt(j) : ' ';
      if (x != y) {
        return Integer.compare(x, y);
      }
      i += i < a.length() ? Character.charCount(x) : 1;
      j += j < b.length() ? Character.charCount(y) : 1;
    }
    return 0;
  }
}

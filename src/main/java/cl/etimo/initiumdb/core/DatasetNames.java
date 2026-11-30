package cl.etimo.initiumdb.core;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.DefaultTableMetaData;
import org.dbunit.dataset.ITableMetaData;

/**
 * Table and column names as they are stored in a Flat XML dataset, where they become element and
 * attribute names (DEC-025).
 *
 * <p>A name that is a valid XML name is stored as written. Any other name is stored encoded: each
 * character that cannot appear in an XML name at its position is written as {@code _xHHHH_} (its
 * code point in upper-case hex; {@code _xHHHHHHHH_} outside the Basic Multilingual Plane), the ISO
 * 9075 SQL/XML convention, and a literal {@code _x} as {@code _x005F_x}, so {@code Full Name}
 * becomes {@code Full_x0020_Name}. A valid name that already holds such an escape is encoded too,
 * so a stored name is never ambiguous.
 *
 * <p>The encoded names are listed in the {@value #ATTRIBUTE} attribute of the root element, as
 * {@code table} for a table and {@code table/column} for a column, both in their stored form (which
 * never holds a space or a {@code /}). Only listed names are decoded, so a dataset written by hand
 * or before encoding existed is read as written.
 */
final class DatasetNames {

  /** The attribute of the root {@code <dataset>} element that lists the encoded names. */
  static final String ATTRIBUTE = "idb-encoded";

  private static final DatasetNames NONE = new DatasetNames(Set.of());

  private final Set<String> encoded;

  private DatasetNames(Set<String> encoded) {
    this.encoded = encoded;
  }

  /** The names listed in an {@value #ATTRIBUTE} value; {@code null} lists none. */
  static DatasetNames listed(String attribute) {
    if (attribute == null || attribute.isBlank()) {
      return NONE;
    }
    return new DatasetNames(Set.of(attribute.strip().split("\\s+")));
  }

  /** The {@value #ATTRIBUTE} value for the given entries ({@link #record}); empty if none. */
  static String attribute(Collection<String> entries) {
    return String.join(" ", entries);
  }

  /**
   * The metadata as it is written to the dataset: table and column names in their stored form,
   * types and the rest kept. Every name that was encoded is added to {@code entries}.
   */
  static ITableMetaData encode(ITableMetaData meta, Collection<String> entries)
      throws DataSetException {
    String table = meta.getTableName();
    String storedTable = store(table);
    if (needsEncoding(table)) {
      entries.add(storedTable);
    }
    Column[] source = meta.getColumns();
    Column[] columns = new Column[source.length];
    for (int i = 0; i < source.length; i++) {
      String name = source[i].getColumnName();
      String stored = store(name);
      if (needsEncoding(name)) {
        entries.add(storedTable + "/" + stored);
      }
      columns[i] = renamed(source[i], stored);
    }
    return new DefaultTableMetaData(storedTable, columns);
  }

  /** The metadata with the listed names decoded to the names the database knows. */
  ITableMetaData decode(ITableMetaData meta) throws DataSetException {
    if (encoded.isEmpty()) {
      return meta;
    }
    String storedTable = meta.getTableName();
    Column[] source = meta.getColumns();
    Column[] columns = new Column[source.length];
    for (int i = 0; i < source.length; i++) {
      String stored = source[i].getColumnName();
      String name = encoded.contains(storedTable + "/" + stored) ? unescape(stored) : stored;
      columns[i] = renamed(source[i], name);
    }
    String table = encoded.contains(storedTable) ? unescape(storedTable) : storedTable;
    return new DefaultTableMetaData(table, columns);
  }

  private static Column renamed(Column c, String name) {
    return new Column(
        name,
        c.getDataType(),
        c.getSqlTypeName(),
        c.getNullable(),
        c.getDefaultValue(),
        c.getRemarks(),
        c.getAutoIncrement(),
        c.getGeneratedColumn());
  }

  /** A name that is not an XML name, or that holds text an escape would be read from. */
  private static boolean needsEncoding(String name) {
    for (int i = 0; i < name.length(); ) {
      int c = name.codePointAt(i);
      if (!isNameChar(c, i == 0) || escapeDigits(name, i) > 0) {
        return true;
      }
      i += Character.charCount(c);
    }
    return name.isEmpty();
  }

  /** The stored form of a name. */
  private static String store(String name) {
    if (!needsEncoding(name)) {
      return name;
    }
    StringBuilder out = new StringBuilder(name.length() + 8);
    for (int i = 0; i < name.length(); ) {
      int c = name.codePointAt(i);
      boolean literalEscape = c == '_' && name.startsWith("_x", i);
      if (literalEscape || !isNameChar(c, i == 0)) {
        String format = c > 0xFFFF ? "_x%08X_" : "_x%04X_";
        out.append(String.format(Locale.ROOT, format, c));
      } else {
        out.appendCodePoint(c);
      }
      i += Character.charCount(c);
    }
    return out.toString();
  }

  /** Replaces each escape with its character; other text is kept as written. */
  private static String unescape(String stored) {
    StringBuilder out = new StringBuilder(stored.length());
    int i = 0;
    while (i < stored.length()) {
      int digits = escapeDigits(stored, i);
      if (digits > 0) {
        out.appendCodePoint(Integer.parseInt(stored, i + 2, i + 2 + digits, 16));
        i += digits + 3;
      } else {
        out.append(stored.charAt(i));
        i++;
      }
    }
    return out.toString();
  }

  /**
   * XML 1.0 name characters, kept to letters, digits, {@code _}, {@code -} and {@code .} in the
   * Basic Multilingual Plane; {@code :} is not, because it separates namespace prefixes.
   */
  private static boolean isNameChar(int c, boolean first) {
    if (c > 0xFFFF) {
      return false;
    }
    boolean start = Character.isLetter(c) || c == '_';
    return first ? start : start || Character.isDigit(c) || c == '-' || c == '.';
  }

  /** The number of hex digits (4 or 8) of an escape starting at {@code i}, or 0 if none. */
  private static int escapeDigits(String name, int i) {
    if (!name.startsWith("_x", i)) {
      return 0;
    }
    for (int digits : new int[] {4, 8}) {
      int end = i + 2 + digits;
      if (end < name.length() && name.charAt(end) == '_' && isUpperHex(name, i + 2, end)) {
        // Eight digits may exceed an int; beyond U+10FFFF the text is not an escape
        long c = Long.parseLong(name, i + 2, end, 16);
        if (c <= Character.MAX_CODE_POINT) {
          return digits;
        }
      }
    }
    return 0;
  }

  private static boolean isUpperHex(String s, int from, int to) {
    for (int i = from; i < to; i++) {
      char c = s.charAt(i);
      if (!(c >= '0' && c <= '9') && !(c >= 'A' && c <= 'F')) {
        return false;
      }
    }
    return true;
  }
}

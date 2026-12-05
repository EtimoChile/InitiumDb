package cl.etimo.initiumdb.core;

import java.util.Collection;
import java.util.Set;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.DefaultTableMetaData;
import org.dbunit.dataset.ITableMetaData;

/**
 * Table and column names as they are stored in a Flat XML dataset, where they become element and
 * attribute names (DEC-025), escaped with {@link XmlEscapes}.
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

  /** The name the database knows for a table whose dataset element is {@code stored}. */
  String table(String stored) {
    return encoded.contains(stored) ? XmlEscapes.unescape(stored) : stored;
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
      String name =
          encoded.contains(storedTable + "/" + stored) ? XmlEscapes.unescape(stored) : stored;
      columns[i] = renamed(source[i], name);
    }
    return new DefaultTableMetaData(table(storedTable), columns);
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
    return name.isEmpty() || XmlEscapes.needsEscaping(name, DatasetNames::isNameChar);
  }

  /** The stored form of a name. */
  private static String store(String name) {
    return needsEncoding(name) ? XmlEscapes.escape(name, DatasetNames::isNameChar) : name;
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
}

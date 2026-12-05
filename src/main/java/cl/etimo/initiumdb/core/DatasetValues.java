package cl.etimo.initiumdb.core;

import java.util.Collection;
import java.util.Set;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.DataSetException;
import org.dbunit.dataset.ITableMetaData;

/**
 * Text values as they are stored in a Flat XML dataset (DEC-026).
 *
 * <p>XML 1.0 cannot hold most control characters (below U+0020 other than tab, line feed and
 * carriage return), U+FFFE, U+FFFF or a lone surrogate, not even as character references. A value
 * holding one is stored escaped with {@link XmlEscapes}, so {@code CHR(1)} becomes {@code _x0001_};
 * so is a value that already holds the text of an escape, so it reads back as written. Every other
 * value is stored as is.
 *
 * <p>The columns holding escaped values are listed in the {@value #ATTRIBUTE} attribute of the root
 * element, as {@code table/column} in the stored form of the names ({@link DatasetNames}). Only
 * values of listed columns are unescaped; a value of a listed column that was stored as is holds no
 * escape, so it is not changed.
 */
final class DatasetValues {

  /** The attribute of the root {@code <dataset>} element that lists the escaped columns. */
  static final String ATTRIBUTE = "idb-encoded-values";

  private static final DatasetValues NONE = new DatasetValues(Set.of());

  private final Set<String> encoded;

  private DatasetValues(Set<String> encoded) {
    this.encoded = encoded;
  }

  /** The columns listed in an {@value #ATTRIBUTE} value; {@code null} lists none. */
  static DatasetValues listed(String attribute) {
    if (attribute == null || attribute.isBlank()) {
      return NONE;
    }
    return new DatasetValues(Set.of(attribute.strip().split("\\s+")));
  }

  /**
   * The value as it is written to the dataset. When it is text that must be escaped, {@code entry}
   * (the column, {@code table/column} with stored names) is added to {@code entries}.
   */
  static Object encode(Object value, String entry, Collection<String> entries) {
    if (!(value instanceof String text)
        || !XmlEscapes.needsEscaping(text, DatasetValues::isXmlChar)) {
      return value;
    }
    entries.add(entry);
    return XmlEscapes.escape(text, DatasetValues::isXmlChar);
  }

  /**
   * Which columns of a table, in its stored metadata, hold values to unescape; {@code null} if
   * none.
   */
  boolean[] columns(ITableMetaData stored) throws DataSetException {
    if (encoded.isEmpty()) {
      return null;
    }
    Column[] columns = stored.getColumns();
    boolean[] listed = new boolean[columns.length];
    boolean any = false;
    for (int i = 0; i < columns.length; i++) {
      listed[i] = encoded.contains(stored.getTableName() + "/" + columns[i].getColumnName());
      any |= listed[i];
    }
    return any ? listed : null;
  }

  /** A stored value of a listed column, unescaped. */
  static Object decode(Object value) {
    return value instanceof String text ? XmlEscapes.unescape(text) : value;
  }

  /** The {@code Char} production of XML 1.0; a lone surrogate is not one. */
  private static boolean isXmlChar(int c, boolean first) {
    return c == 0x9
        || c == 0xA
        || c == 0xD
        || (c >= 0x20 && c <= 0xD7FF)
        || (c >= 0xE000 && c <= 0xFFFD)
        || (c >= 0x10000 && c <= 0x10FFFF);
  }
}

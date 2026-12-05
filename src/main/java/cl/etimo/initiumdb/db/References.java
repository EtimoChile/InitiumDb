package cl.etimo.initiumdb.db;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Reads the foreign keys an engine's catalog query returns, one row per column pair. */
public final class References {

  private References() {}

  /**
   * Reads rows of referencing schema, referencing table, constraint name, delete rule, referencing
   * column and referenced column, ordered by constraint and then by position in the key, into one
   * {@link Reference} per constraint; a delete rule equal to {@code cascade} deletes in cascade.
   */
  public static List<Reference> read(ResultSet rs, String cascade) throws SQLException {
    List<Reference> references = new ArrayList<>();
    String current = null;
    StoredTable child = null;
    boolean cascades = false;
    List<String> columns = new ArrayList<>();
    List<String> referenced = new ArrayList<>();
    while (rs.next()) {
      String key = rs.getString(1) + "\u0000" + rs.getString(2) + "\u0000" + rs.getString(3);
      if (!key.equals(current)) {
        if (current != null) {
          references.add(
              new Reference(child, cascades, List.copyOf(columns), List.copyOf(referenced)));
        }
        current = key;
        child = new StoredTable(rs.getString(1), rs.getString(2));
        cascades = cascade.equals(rs.getString(4));
        columns.clear();
        referenced.clear();
      }
      columns.add(rs.getString(5));
      referenced.add(rs.getString(6));
    }
    if (current != null) {
      references.add(new Reference(child, cascades, List.copyOf(columns), List.copyOf(referenced)));
    }
    return references;
  }
}

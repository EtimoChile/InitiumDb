package cl.etimo.initiumdb.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Capture queries ({@code queries.yml}): an optional default schema and ordered tables (DEC-027).
 */
public record QueriesConfig(String schema, List<TableQuery> tables) {

  /**
   * One table: the rows of its {@code where} scope ({@code null} for the whole table), its declared
   * {@code key} (empty for the primary key), whether rows of the scope the dataset does not carry
   * are deleted, and the optimizer {@code hint} placed after {@code SELECT} in the queries that
   * read the scope ({@code null} for none, DEC-028).
   */
  public record TableQuery(
      String name, String where, List<String> key, boolean delete, String hint) {

    /** Whether {@code idb-prepare} applies the table by the ordered merge (DEC-027). */
    public boolean keyed() {
      return !key.isEmpty() || delete;
    }
  }

  public static QueriesConfig load(Path file) {
    ObjectNode root = YamlFiles.readObject(file, "Queries file");
    String schema = YamlFiles.optionalText(root, "schema", file);
    JsonNode tables = root.get("tables");
    if (tables == null || !tables.isArray() || tables.isEmpty()) {
      throw new InitiumDbException("'tables' in " + file + " must be a non-empty list.");
    }
    List<TableQuery> queries = new ArrayList<>();
    for (JsonNode table : tables) {
      if (!(table instanceof ObjectNode)) {
        throw new InitiumDbException("Every entry of 'tables' in " + file + " must be a mapping.");
      }
      String name = YamlFiles.requiredText(table, "name", file);
      if (table.has("sql")) {
        throw new InitiumDbException(
            "Table '"
                + name
                + "' in "
                + file
                + ": 'sql' is no longer supported; write only the condition as 'where' (for"
                + " example 'SELECT * FROM T WHERE x' becomes 'where: x'). InitiumDb selects"
                + " every column and orders the rows by key.");
      }
      queries.add(
          new TableQuery(
              name,
              YamlFiles.optionalText(table, "where", file),
              key(table, name, file),
              delete(table, name, file),
              hint(table, name, file)));
    }
    requireKeyedTablesOnce(queries, file);
    return new QueriesConfig(schema, List.copyOf(queries));
  }

  /** {@code key}: a column name or a list of them. */
  private static List<String> key(JsonNode table, String name, Path file) {
    JsonNode key = table.get("key");
    if (key == null || key.isNull()) {
      return List.of();
    }
    List<String> columns = new ArrayList<>();
    if (key.isTextual()) {
      columns.add(key.asText());
    } else if (key.isArray()) {
      key.forEach(column -> columns.add(column.isTextual() ? column.asText() : ""));
    }
    if (columns.isEmpty() || columns.stream().anyMatch(String::isBlank)) {
      throw new InitiumDbException(
          "'key' of table '"
              + name
              + "' in "
              + file
              + " must be a column name or a non-empty list of column names.");
    }
    if (new HashSet<>(columns).size() != columns.size()) {
      throw new InitiumDbException(
          "'key' of table '" + name + "' in " + file + " repeats a column.");
    }
    return List.copyOf(columns);
  }

  private static boolean delete(JsonNode table, String name, Path file) {
    JsonNode delete = table.get("delete");
    if (delete == null || delete.isNull()) {
      return false;
    }
    if (!delete.isBoolean()) {
      throw new InitiumDbException(
          "'delete' of table '" + name + "' in " + file + " must be true or false.");
    }
    return delete.asBoolean();
  }

  /**
   * {@code hint}: the text of an optimizer hint, without {@code /*+} and its closing delimiter; it
   * may not hold a comment delimiter, which would end the hint early or, on PostgreSQL, nest one.
   */
  private static String hint(JsonNode table, String name, Path file) {
    String hint = YamlFiles.optionalText(table, "hint", file);
    if (hint == null) {
      return null;
    }
    if (hint.contains("*/") || hint.contains("/*")) {
      throw new InitiumDbException(
          "'hint' of table '"
              + name
              + "' in "
              + file
              + " must be the non-empty text of an optimizer hint, without '/*+' and '*/' (for"
              + " example 'hint: INDEX(ORDERS ORDERS_CUSTOMER_IX)').");
    }
    return hint.strip();
  }

  /**
   * A table applied by the merge is read and matched as a whole, so it cannot be split over several
   * entries.
   */
  private static void requireKeyedTablesOnce(List<TableQuery> queries, Path file) {
    Set<String> seen = new HashSet<>();
    Set<String> repeated = new HashSet<>();
    for (TableQuery table : queries) {
      if (!seen.add(table.name())) {
        repeated.add(table.name());
      }
    }
    for (TableQuery table : queries) {
      if (table.keyed() && repeated.contains(table.name())) {
        throw new InitiumDbException(
            "Table '"
                + table.name()
                + "' appears more than once in "
                + file
                + "; a table with 'key' or 'delete' must appear once.");
      }
    }
  }
}

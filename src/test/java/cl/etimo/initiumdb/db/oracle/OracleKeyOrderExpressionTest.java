package cl.etimo.initiumdb.db.oracle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.dbunit.dataset.Column;
import org.dbunit.dataset.datatype.DataType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Contract: DEC-027 (the database's own order is used for a text key only where it equals the
 * canonical order). The dictionary is a JDBC double; the real queries run in the Oracle container
 * tests.
 */
class OracleKeyOrderExpressionTest {

  private static final Column KEY = new Column("W", DataType.VARCHAR, "VARCHAR2", Column.NULLABLE);
  private static final String CONVERTED = "UTL_I18N.STRING_TO_RAW(%s, 'AL32UTF8')";

  private final OracleEngine engine = new OracleEngine();
  private final Connection connection = mock(Connection.class);
  private final Statement statement = mock(Statement.class);

  OracleKeyOrderExpressionTest() throws SQLException {
    when(connection.createStatement()).thenReturn(statement);
    ResultSet characterSet = rows("AL32UTF8");
    when(statement.executeQuery(contains("NLS_CHARACTERSET"))).thenReturn(characterSet);
  }

  private static ResultSet rows(String... values) throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    if (values.length == 0) {
      when(rs.next()).thenReturn(false);
    } else {
      when(rs.next()).thenReturn(true, false);
      when(rs.getString(1)).thenReturn(values[0]);
    }
    return rs;
  }

  @ParameterizedTest
  @ValueSource(strings = {"USING_NLS_COMP", "BINARY"})
  void aColumnThatFollowsTheSessionSortIsOrderedAsStored(String collation) throws Exception {
    // Given
    ResultSet found = rows(collation);
    when(statement.executeQuery(contains("COLLATION("))).thenReturn(found);

    // When
    String expression = engine.keyOrderExpression(connection, "WORD", KEY);

    // Then
    assertThat(expression).isEqualTo("%s");
  }

  @ParameterizedTest
  @ValueSource(strings = {"BINARY_CI", "BINARY_AI", "GENERIC_M", "USING_NLS_SORT_CS"})
  void aColumnWithACollationOfItsOwnIsConverted(String collation) throws Exception {
    // Given
    ResultSet found = rows(collation);
    when(statement.executeQuery(contains("COLLATION("))).thenReturn(found);

    // When
    String expression = engine.keyOrderExpression(connection, "WORD", KEY);

    // Then
    assertThat(expression).isEqualTo(CONVERTED);
  }

  @Test
  void aTableWithoutRowsHasNothingToOrder() throws Exception {
    // Given
    ResultSet none = rows();
    when(statement.executeQuery(contains("COLLATION("))).thenReturn(none);

    // When / Then
    assertThat(engine.keyOrderExpression(connection, "WORD", KEY)).isEqualTo("%s");
  }

  @Test
  void aDatabaseWithoutColumnCollationsOrdersAsStored() throws Exception {
    // Given: Oracle before 12.2 does not know COLLATION (ORA-00904)
    when(statement.executeQuery(contains("COLLATION(")))
        .thenThrow(new SQLException("invalid identifier", "42000", 904));

    // When / Then
    assertThat(engine.keyOrderExpression(connection, "WORD", KEY)).isEqualTo("%s");
  }

  @Test
  void anyOtherFailureOfTheLookupIsNotHidden() throws Exception {
    // Given: ORA-00942, table or view does not exist
    when(statement.executeQuery(contains("COLLATION(")))
        .thenThrow(new SQLException("no such table", "42000", 942));

    // When / Then
    assertThatThrownBy(() -> engine.keyOrderExpression(connection, "WORD", KEY))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("no such table");
  }
}

package cl.etimo.initiumdb.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Contract: DEC-027 (deferred deletes keep their locators compactly and read them in either
 * direction: forward for a plain delete, backward for a table that references itself).
 */
class LocatorListTest {

  @Test
  void locatorsAreReadInBothDirectionsAcrossChunks() throws SQLException {
    // Spec: DEC-027 (the locators of deferred deletes, compact, read forward and backward)
    // Given: more locators of varying length than one 64 KiB chunk holds
    LocatorList list = new LocatorList();
    List<String> added = new ArrayList<>();
    for (int i = 0; i < 12_000; i++) {
      String locator = "16384/(" + i + "," + (i % 7 == 0 ? "" : "x".repeat(i % 13)) + ")";
      list.add(locator);
      added.add(locator);
    }

    // When
    List<String> forward = new ArrayList<>();
    list.forEach(forward::add);
    List<String> backward = new ArrayList<>();
    list.forEachReversed(backward::add);

    // Then
    assertThat(list.size()).isEqualTo(12_000);
    assertThat(forward).isEqualTo(added);
    Collections.reverse(added);
    assertThat(backward).isEqualTo(added);
  }

  @Test
  void anEmptyListVisitsNothing() throws SQLException {
    // Spec: DEC-027 (a table without extra rows defers no delete)
    // Given
    LocatorList list = new LocatorList();

    // When
    List<String> visited = new ArrayList<>();
    list.forEach(visited::add);
    list.forEachReversed(visited::add);

    // Then
    assertThat(list.size()).isZero();
    assertThat(visited).isEmpty();
  }
}

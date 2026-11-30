package cl.etimo.initiumdb.db;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * The locators of the rows whose delete is deferred (DEC-027), held compactly: each one as its
 * ASCII bytes between two length bytes, in chunks, rather than as a {@code String} (an Oracle
 * {@code ROWID} takes 20 bytes instead of about 64). The length on both sides lets the list be read
 * in either direction.
 */
final class LocatorList {

  private static final int CHUNK = 64 * 1024;

  private final List<byte[]> chunks = new ArrayList<>();
  private final List<Integer> ends = new ArrayList<>();
  private byte[] current;
  private int used;
  private long size;

  /** Appends a locator, as {@link DatabaseEngine#locator} read it. */
  void add(String locator) {
    byte[] bytes = locator.getBytes(StandardCharsets.US_ASCII);
    if (bytes.length > 255) {
      throw new IllegalArgumentException("Locator longer than 255 bytes: " + locator);
    }
    if (current == null || used + 2 + bytes.length > current.length) {
      if (current != null) {
        ends.set(ends.size() - 1, used);
      }
      current = new byte[CHUNK];
      chunks.add(current);
      ends.add(0);
      used = 0;
    }
    current[used++] = (byte) bytes.length;
    System.arraycopy(bytes, 0, current, used, bytes.length);
    used += bytes.length;
    current[used++] = (byte) bytes.length;
    size++;
  }

  long size() {
    return size;
  }

  /** Receives the locators of the list one by one. */
  interface Visitor {
    void accept(String locator) throws SQLException;
  }

  /** Visits the locators in the order they were added. */
  void forEach(Visitor visitor) throws SQLException {
    for (int c = 0; c < chunks.size(); c++) {
      byte[] chunk = chunks.get(c);
      int end = end(c);
      int at = 0;
      while (at < end) {
        int length = chunk[at] & 0xFF;
        visitor.accept(new String(chunk, at + 1, length, StandardCharsets.US_ASCII));
        at += length + 2;
      }
    }
  }

  /** Visits the locators from the last one added to the first. */
  void forEachReversed(Visitor visitor) throws SQLException {
    for (int c = chunks.size() - 1; c >= 0; c--) {
      byte[] chunk = chunks.get(c);
      int at = end(c);
      while (at > 0) {
        int length = chunk[at - 1] & 0xFF;
        at -= length + 2;
        visitor.accept(new String(chunk, at + 1, length, StandardCharsets.US_ASCII));
      }
    }
  }

  private int end(int chunk) {
    return chunk == chunks.size() - 1 ? used : ends.get(chunk);
  }
}

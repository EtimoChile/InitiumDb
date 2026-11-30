package cl.etimo.initiumdb.db;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The locators of the rows whose delete is deferred (DEC-027), held compactly: each one as its
 * ASCII bytes behind a length byte, in chunks, rather than as a {@code String} (an Oracle {@code
 * ROWID} takes 19 bytes instead of about 64).
 */
final class LocatorList {

  private static final int CHUNK = 64 * 1024;

  private final List<byte[]> chunks = new ArrayList<>();
  private byte[] current;
  private int used;
  private long size;

  /** Appends a locator, as {@link DatabaseEngine#locator} read it. */
  void add(String locator) {
    byte[] bytes = locator.getBytes(StandardCharsets.US_ASCII);
    if (bytes.length > 255) {
      throw new IllegalArgumentException("Locator longer than 255 bytes: " + locator);
    }
    if (current == null || used + 1 + bytes.length > current.length) {
      current = new byte[CHUNK];
      chunks.add(current);
      used = 0;
    }
    current[used++] = (byte) bytes.length;
    System.arraycopy(bytes, 0, current, used, bytes.length);
    used += bytes.length;
    size++;
  }

  long size() {
    return size;
  }

  /** Receives the locators in the order they were added. */
  interface Visitor {
    void accept(String locator) throws java.sql.SQLException;
  }

  void forEach(Visitor visitor) throws java.sql.SQLException {
    for (byte[] chunk : chunks) {
      int end = chunk == current ? used : chunk.length;
      int at = 0;
      // a chunk ends where the next locator did not fit, or at a zero length byte
      while (at < end && chunk[at] != 0) {
        int length = chunk[at] & 0xFF;
        visitor.accept(new String(chunk, at + 1, length, StandardCharsets.US_ASCII));
        at += 1 + length;
      }
    }
  }
}

package cl.etimo.initiumdb.core;

import java.util.Locale;

/**
 * The ISO 9075 SQL/XML escape used for names (DEC-025) and text values (DEC-026) that a Flat XML
 * dataset cannot hold as written: each character that is not allowed is written as {@code _xHHHH_}
 * (its code point in upper-case hex; {@code _xHHHHHHHH_} outside the Basic Multilingual Plane) and,
 * so that escaped text is never ambiguous, a literal {@code _x} as {@code _x005F_x}.
 *
 * <p>Text that holds no disallowed character and no escape is written as is; {@link #unescape}
 * leaves it unchanged, so a reader only needs to know which names or columns may hold escapes.
 */
final class XmlEscapes {

  /** Which characters may be written as they are, by position. */
  @FunctionalInterface
  interface Allowed {
    boolean test(int codePoint, boolean first);
  }

  private XmlEscapes() {}

  /** Whether the text holds a disallowed character or text that would be read as an escape. */
  static boolean needsEscaping(String text, Allowed allowed) {
    for (int i = 0; i < text.length(); ) {
      int c = text.codePointAt(i);
      if (!allowed.test(c, i == 0) || escapeDigits(text, i) > 0) {
        return true;
      }
      i += Character.charCount(c);
    }
    return false;
  }

  /** The escaped form of text that {@link #needsEscaping} it. */
  static String escape(String text, Allowed allowed) {
    StringBuilder out = new StringBuilder(text.length() + 8);
    for (int i = 0; i < text.length(); ) {
      int c = text.codePointAt(i);
      boolean literalEscape = c == '_' && text.startsWith("_x", i);
      if (literalEscape || !allowed.test(c, i == 0)) {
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
  static String unescape(String escaped) {
    StringBuilder out = null;
    int i = 0;
    while (i < escaped.length()) {
      int digits = escapeDigits(escaped, i);
      if (digits > 0) {
        if (out == null) {
          out = new StringBuilder(escaped.length()).append(escaped, 0, i);
        }
        out.appendCodePoint(Integer.parseInt(escaped, i + 2, i + 2 + digits, 16));
        i += digits + 3;
      } else {
        if (out != null) {
          out.append(escaped.charAt(i));
        }
        i++;
      }
    }
    return out == null ? escaped : out.toString();
  }

  /** The number of hex digits (4 or 8) of an escape starting at {@code i}, or 0 if none. */
  private static int escapeDigits(String text, int i) {
    if (!text.startsWith("_x", i)) {
      return 0;
    }
    for (int digits : new int[] {4, 8}) {
      int end = i + 2 + digits;
      if (end < text.length() && text.charAt(end) == '_' && isUpperHex(text, i + 2, end)) {
        // Eight digits may exceed an int; beyond U+10FFFF the text is not an escape
        long c = Long.parseLong(text, i + 2, end, 16);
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

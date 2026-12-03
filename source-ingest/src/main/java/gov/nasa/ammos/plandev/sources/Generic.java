package gov.nasa.ammos.plandev.sources;

import java.io.IOException;
import java.io.Reader;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** What the generic CSV and JSON adapters share: times, durations, typed values and a CSV reader. See docs/sources/GENERIC_FORMATS.md. */
final class Generic {
  private Generic() {}

  private static final Pattern DOY = Pattern.compile("\\d{4}-\\d{3}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,6})?Z?");
  private static final Pattern DOY_SLASH = Pattern.compile("\\d{4}-\\d{3}/\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,6})?");
  private static final Pattern CLOCK = Pattern.compile("(?:(\\d+)[T:])??(\\d+):(\\d{2}):(\\d{2}(?:\\.\\d+)?)");

  /**
   * A UTC time as epoch microseconds: ISO-8601 ({@code 2031-01-01T10:00:00Z}, an offset, or none meaning UTC; a space
   * may replace the T) or day of year ({@code 2031-001T10:00:00[.ffffff]}, also with {@code /} for the T).
   */
  static long time(String text) {
    var s = text.trim();
    if (s.endsWith("UTC")) s = s.substring(0, s.length() - 3).trim(); // RAVEN allows a time system suffix
    if (DOY.matcher(s).matches()) return TolAdapter.parseTime(s.endsWith("Z") ? s.substring(0, s.length() - 1) : s);
    if (DOY_SLASH.matcher(s).matches()) return TolAdapter.parseTime(s.replace('/', 'T'));
    final var iso = s.length() > 10 && s.charAt(10) == ' ' ? s.substring(0, 10) + 'T' + s.substring(11) : s;
    Instant t;
    try {
      t = OffsetDateTime.parse(iso).toInstant();
    } catch (DateTimeParseException e) {
      try {
        t = LocalDateTime.parse(iso).toInstant(ZoneOffset.UTC);
      } catch (DateTimeParseException e2) {
        throw new IllegalArgumentException("not a time (ISO-8601 or YYYY-DDDTHH:MM:SS): \"" + text + "\"");
      }
    }
    return Math.addExact(Math.multiplyExact(t.getEpochSecond(), 1_000_000L), t.getNano() / 1000);
  }

  /**
   * A non-negative duration in microseconds: ISO-8601 ({@code PT15M}), {@code [DDDT|D:]HH:MM:SS[.fff]}, or a plain
   * number of seconds.
   */
  static long duration(String text) {
    final var s = text.trim();
    long micros;
    final var clock = CLOCK.matcher(s);
    if (clock.matches()) {
      final long days = clock.group(1) == null ? 0 : Long.parseLong(clock.group(1));
      final double seconds = ((days * 24 + Long.parseLong(clock.group(2))) * 60 + Long.parseLong(clock.group(3))) * 60
          + Double.parseDouble(clock.group(4));
      micros = Math.round(seconds * 1e6);
    } else if (s.startsWith("P") || s.startsWith("-P")) {
      try {
        final var d = Duration.parse(s);
        micros = Math.addExact(Math.multiplyExact(d.getSeconds(), 1_000_000L), d.getNano() / 1000);
      } catch (DateTimeParseException e) {
        throw new IllegalArgumentException("not a duration: \"" + text + "\"");
      }
    } else {
      final double seconds;
      try {
        seconds = Double.parseDouble(s);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("not a duration (ISO-8601, HH:MM:SS or seconds): \"" + text + "\"");
      }
      if (!Double.isFinite(seconds)) throw new IllegalArgumentException("not a duration: \"" + text + "\"");
      micros = Math.round(seconds * 1e6);
    }
    if (micros < 0) throw new IllegalArgumentException("negative duration \"" + text + "\"");
    return micros;
  }

  private static final Pattern INTEGER = Pattern.compile("-?(0|[1-9]\\d{0,14})");
  private static final Pattern DECIMAL = Pattern.compile("-?(0|[1-9]\\d*)\\.\\d+([eE][-+]?\\d+)?|-?(0|[1-9]\\d*)[eE][-+]?\\d+");

  /**
   * A spreadsheet cell as a JSON value, conservatively: plain integers and decimals become numbers, {@code true} and
   * {@code false} (any case) booleans, everything else stays text, so {@code 007}, {@code +5}, {@code 1,000} and
   * {@code NaN} are kept as written.
   */
  static Object cell(String s) {
    if (INTEGER.matcher(s).matches()) return Long.parseLong(s);
    if (DECIMAL.matcher(s).matches()) {
      final double v = Double.parseDouble(s);
      if (Double.isFinite(v)) return v;
    }
    if (s.equalsIgnoreCase("true")) return true;
    if (s.equalsIgnoreCase("false")) return false;
    return s;
  }

  static boolean isBoolean(String s) {
    return s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false");
  }

  /**
   * RFC 4180 CSV (or TSV with {@code delimiter} tab), streamed one record at a time: quoted fields may hold the
   * delimiter, quotes ({@code ""}) and line breaks; CRLF and LF both end a record; a leading UTF-8 BOM is dropped.
   * Blank lines are skipped. {@link #line} is the 1-based line on which the last record started.
   */
  static final class CsvReader implements AutoCloseable {
    private final Reader in;
    private final char delimiter;
    private int next = -2;
    private int lineNo = 1;
    int line;

    CsvReader(Reader in, char delimiter) {
      this.in = in;
      this.delimiter = delimiter;
    }

    @Override
    public void close() throws IOException { in.close(); }

    private int read() throws IOException {
      final int c = next == -2 ? in.read() : next;
      next = -2;
      return c;
    }

    /** The next record's fields, or null at the end. */
    List<String> next() throws IOException {
      while (true) {
        int c = read();
        if (c == '\uFEFF' && lineNo == 1) c = read();
        if (c == -1) return null;
        if (c == '\n') { lineNo++; continue; }
        if (c == '\r') { lineNo++; final int d = read(); if (d != '\n') next = d; continue; }
        next = c;
        line = lineNo;
        return record();
      }
    }

    private List<String> record() throws IOException {
      final List<String> fields = new ArrayList<>();
      final var field = new StringBuilder();
      boolean quoted = false, wasQuoted = false;
      while (true) {
        final int c = read();
        if (quoted) {
          if (c == -1) throw new IllegalArgumentException("line " + line + ": a quoted field is never closed");
          if (c == '"') {
            final int d = read();
            if (d == '"') field.append('"');
            else { quoted = false; next = d; }
          } else {
            if (c == '\n') lineNo++;
            field.append((char) c);
          }
        } else if (c == '"' && field.isEmpty() && !wasQuoted) {
          quoted = wasQuoted = true;
        } else if (c == delimiter) {
          fields.add(wasQuoted ? field.toString() : field.toString().trim());
          field.setLength(0);
          wasQuoted = false;
        } else if (c == '\n' || c == '\r' || c == -1) {
          if (c == '\r') { final int d = read(); if (d != '\n') next = d; }
          if (c != -1) lineNo++;
          fields.add(wasQuoted ? field.toString() : field.toString().trim());
          return fields;
        } else {
          field.append((char) c);
        }
      }
    }
  }
}

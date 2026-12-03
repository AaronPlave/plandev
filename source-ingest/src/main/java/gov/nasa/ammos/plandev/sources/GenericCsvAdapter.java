package gov.nasa.ammos.plandev.sources;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A spreadsheet export (CSV, or TSV when the header has tabs and no commas) of activities (a start column) or
 * resources (a time column; wide, one resource per column, or long, time,name,value), including RAVEN's generic
 * CSV headers. See docs/sources/GENERIC_FORMATS.md.
 */
public final class GenericCsvAdapter implements SourceAdapter {
  private static final String CONFIG_SCHEMA = """
      {"type":"object","properties":{
        "mode":{"enum":["activities","resources"]},
        "columns":{"type":"object","additionalProperties":{"type":"string"}},
        "interpolation":{"enum":["constant","linear"]},
        "resources":{"type":"object","additionalProperties":{"type":"object","properties":{
          "name":{"type":"string"},"units":{"type":"string"},"type":{"enum":["real","integer","boolean","string"]},
          "interpolation":{"enum":["constant","linear"]},"category":{"type":"string"}}}}}}""";

  private static final Descriptor DESCRIPTOR = new Descriptor(
      "generic_csv", "CSV / TSV table (activities or resources)", "1",
      List.of(".csv", ".tsv", ".txt", ".csv.gz"), List.of("text/csv", "text/tab-separated-values"),
      List.of("resources", "activities"), CONFIG_SCHEMA);

  @Override public Descriptor descriptor() { return DESCRIPTOR; }

  /**
   * The first line looks like a header: two or more distinct, non-blank names. The names need not be recognized: an
   * explicit choice of this adapter with a column mapping in its config must pass the probe too, and an unrecognized
   * header fails the import with a message saying which columns are needed rather than "no adapter recognizes this".
   */
  @Override
  public boolean probe(byte[] head) {
    final var text = new String(head, StandardCharsets.UTF_8);
    if (text.isBlank() || "[{<".indexOf(text.stripLeading().charAt(0)) >= 0) return false;
    try {
      final var header = new Generic.CsvReader(new java.io.StringReader(text), delimiter(text)).next();
      return header != null && header.size() >= 2 && header.stream().distinct().count() == header.size()
          && header.stream().allMatch(h -> !h.isBlank() && h.length() <= 200);
    } catch (RuntimeException | java.io.IOException e) {
      return false;
    }
  }

  private static char delimiter(String head) {
    final int eol = head.indexOf('\n');
    final var first = eol < 0 ? head : head.substring(0, eol);
    return first.contains("\t") && !first.contains(",") ? '\t' : ',';
  }

  @Override
  public void read(InputStream in, Sink sink, String config) throws Exception {
    final var settings = GenericTable.Config.parse(config);
    // ponytail: the file is copied to a temporary file so resources can be typed in one pass and read in another,
    // with memory bounded by the number of columns. Read the source path twice instead if the copy ever matters.
    final Path copy = Files.createTempFile("generic-csv", ".csv");
    try {
      Files.copy(in, copy, StandardCopyOption.REPLACE_EXISTING);
      final char delimiter;
      try (final var r = Files.newBufferedReader(copy, StandardCharsets.UTF_8)) {
        final var head = new char[4096];
        final int n = r.read(head);
        delimiter = delimiter(n < 0 ? "" : new String(head, 0, n));
      }
      final List<String> header;
      try (final var csv = reader(copy, delimiter)) {
        header = csv.next();
      }
      if (header == null) throw new IllegalArgumentException("the file is empty: no header row");
      GenericTable.read(header, rows -> {
        try (final var csv = reader(copy, delimiter)) {
          csv.next();
          for (List<String> fields; (fields = csv.next()) != null; ) {
            final var where = "line " + csv.line;
            if (fields.size() != header.size()) {
              throw new IllegalArgumentException(where + ": " + fields.size() + " fields, but the header has " + header.size());
            }
            final Map<String, String> cells = new LinkedHashMap<>();
            for (int i = 0; i < header.size(); i++) cells.put(header.get(i), fields.get(i));
            rows.accept(where, cells);
          }
        }
      }, sink, settings);
    } catch (CharacterCodingException e) {
      throw new IllegalArgumentException("the file is not UTF-8 text");
    } finally {
      Files.deleteIfExists(copy);
    }
  }

  private static Generic.CsvReader reader(Path file, char delimiter) throws java.io.IOException {
    final var decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
    return new Generic.CsvReader(new java.io.BufferedReader(new InputStreamReader(Files.newInputStream(file), decoder)), delimiter);
  }
}

package gov.nasa.ammos.plandev.sources;

import gov.nasa.ammos.plandev.sources.SourceAdapter.ActivityRecord;
import gov.nasa.ammos.plandev.sources.SourceAdapter.ResourceDecl;
import gov.nasa.ammos.plandev.sources.SourceAdapter.Sink;

import javax.json.JsonObject;
import javax.json.JsonString;
import javax.json.JsonValue;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A table of named cells (a CSV file, or a RAVEN-style JSON array of flat records) read as activities or resources.
 * The format, header names and config are in docs/sources/GENERIC_FORMATS.md.
 */
final class GenericTable {
  /** The rows, readable more than once (resources are typed in a first pass, then read). */
  interface Rows {
    void forEach(Row row) throws Exception;
  }

  interface Row {
    /** {@code cells} by column, blank cells as "". {@code where} says where the row is, e.g. "line 4". */
    void accept(String where, Map<String, String> cells) throws Exception;
  }

  enum Role { TIME, START, END, DURATION, TYPE, NAME, ID, CATEGORY, VALUE, PARAMETERS, ATTRIBUTES, DISPLAY }

  /** Header names, compared lowercase with runs of spaces, underscores and hyphens as one space. */
  private static final Map<String, Role> ALIASES = new HashMap<>();

  static {
    alias(Role.TIME, "time", "timestamp", "data timestamp", "datetime", "date time", "utc", "time utc", "scet");
    alias(Role.START, "start", "start time", "begin", "tstart", "tstart assigned");
    alias(Role.END, "end", "end time", "stop", "tend", "tend assigned");
    alias(Role.DURATION, "duration", "duration (s)", "duration (sec)", "duration (min)");
    alias(Role.TYPE, "type", "activity type");
    alias(Role.NAME, "name", "activity name", "resource");
    alias(Role.ID, "id", "activity id", "key");
    alias(Role.CATEGORY, "category", "group", "subsystem");
    alias(Role.VALUE, "value", "data value");
    alias(Role.PARAMETERS, "parameters", "activity parameters");
    alias(Role.ATTRIBUTES, "metadata", "attributes");
    // RAVEN display columns: kept as attributes, not parameters.
    alias(Role.DISPLAY, "color", "icon", "legend", "draw type", "tprestart assigned", "tpostend assigned");
  }

  private static void alias(Role role, String... names) {
    for (final var n : names) ALIASES.put(n, role);
  }

  static String normalize(String header) {
    return header.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s_-]+", " ");
  }

  /**
   * The revision's adapter_config.
   *
   * @param mode "activities" or "resources", or null to decide from the header
   * @param columns role name (time, start, end, duration, type, name, id, category, value) to the header that has it
   * @param interpolation of numeric resources without their own: "constant" (the default) or "linear"
   * @param resources per resource (its column, or its name in a long table): name, units, type, interpolation, category
   */
  record Config(String mode, Map<String, String> columns, String interpolation, Map<String, JsonObject> resources) {
    static final Config NONE = new Config(null, Map.of(), "constant", Map.of());

    static Config parse(String json) {
      if (json == null || json.isBlank()) return NONE;
      final JsonObject o;
      try (final var r = javax.json.Json.createReader(new StringReader(json))) {
        o = r.readObject();
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("adapter config is not a JSON object: " + e.getMessage());
      }
      final var mode = o.getString("mode", null);
      if (mode != null && !mode.equals("activities") && !mode.equals("resources")) {
        throw new IllegalArgumentException("adapter config mode must be \"activities\" or \"resources\", not \"" + mode + "\"");
      }
      final Map<String, String> columns = new HashMap<>();
      if (o.get("columns") instanceof JsonObject c) {
        for (final var e : c.entrySet()) {
          role(e.getKey()); // rejects unknown roles
          if (e.getValue() instanceof JsonString s && !s.getString().isBlank()) columns.put(e.getKey(), s.getString());
        }
      }
      final var interpolation = GenericTable.interpolation(o.getString("interpolation", "constant"));
      final Map<String, JsonObject> resources = new HashMap<>();
      if (o.get("resources") instanceof JsonObject rs) {
        for (final var e : rs.entrySet()) {
          if (e.getValue() instanceof JsonObject r) resources.put(e.getKey(), r);
        }
      }
      return new Config(mode, columns, interpolation, resources);
    }
  }

  private static Role role(String name) {
    for (final var r : Role.values()) if (r.name().equalsIgnoreCase(name)) return r;
    throw new IllegalArgumentException("adapter config columns: unknown role \"" + name + "\"");
  }

  static String interpolation(String s) {
    return switch (s == null ? "" : s.toLowerCase(Locale.ROOT)) {
      case "linear" -> "linear";
      case "", "constant", "hold", "step" -> "constant";
      default -> throw new IllegalArgumentException("interpolation must be \"constant\" or \"linear\", not \"" + s + "\"");
    };
  }

  /** Which column has each role: the config's choice, else the first header recognized for it. */
  static Map<Role, String> roles(List<String> header, Config config) {
    final Map<Role, String> roles = new LinkedHashMap<>();
    for (final var e : config.columns.entrySet()) {
      if (!header.contains(e.getValue())) {
        throw new IllegalArgumentException("adapter config names column \"" + e.getValue() + "\" for " + e.getKey()
            + ", but the header has " + header);
      }
      roles.put(role(e.getKey()), e.getValue());
    }
    for (final var h : header) {
      final var role = ALIASES.get(normalize(h));
      if (role != null && role != Role.DISPLAY && !roles.containsKey(role) && !roles.containsValue(h)) roles.put(role, h);
    }
    return roles;
  }

  /** Activities when the table has a start column (or the config says so), resources when it has a time column. */
  static boolean activities(List<String> header, Config config) {
    if (config.mode != null) return config.mode.equals("activities");
    final var roles = roles(header, config);
    if (roles.containsKey(Role.START)) return true;
    if (roles.containsKey(Role.TIME)) return false;
    throw new IllegalArgumentException("the header has no start column (activities) or time column (resources): " + header
        + ". Name the columns as docs/sources/GENERIC_FORMATS.md says, or map them in the adapter config");
  }

  static void read(List<String> header, Rows rows, Sink sink, Config config) throws Exception {
    if (header.isEmpty()) throw new IllegalArgumentException("the file is empty: no header row");
    final var seen = new HashMap<String, Integer>();
    for (final var h : header) {
      if (h.isEmpty()) throw new IllegalArgumentException("the header has an empty column name: " + header);
      if (seen.put(h, 1) != null) throw new IllegalArgumentException("the header names column \"" + h + "\" twice");
    }
    if (activities(header, config)) readActivities(header, rows, sink, config);
    else readResources(header, rows, sink, config);
  }

  // ---- activities ----

  private static final int MAX_ERRORS = 10;

  /** Problems found row by row, reported together (up to {@link #MAX_ERRORS}) rather than one per import. */
  static final class Errors {
    final List<String> messages = new ArrayList<>();
    int count;

    void add(String message) {
      if (++count <= MAX_ERRORS) messages.add(message);
    }

    void throwIfAny() {
      if (count == 0) return;
      throw new IllegalArgumentException(String.join("; ", messages)
          + (count > MAX_ERRORS ? "; and " + (count - MAX_ERRORS) + " more" : ""));
    }
  }

  private static void readActivities(List<String> header, Rows rows, Sink sink, Config config) throws Exception {
    final var roles = roles(header, config);
    final var start = roles.get(Role.START);
    if (start == null) throw new IllegalArgumentException("activities need a start column; the header has " + header);
    if (!roles.containsKey(Role.TYPE) && !roles.containsKey(Role.NAME)) {
      throw new IllegalArgumentException("activities need a type or name column; the header has " + header);
    }
    final var durationColumn = roles.get(Role.DURATION);
    final boolean minutes = durationColumn != null && normalize(durationColumn).contains("(min)");
    final boolean endKnowable = roles.containsKey(Role.END) || durationColumn != null;
    sink.manifestComplete();
    final var errors = new Errors();
    final Map<String, String> ids = new HashMap<>();
    rows.forEach((where, cells) -> {
      try {
        final var activity = activity(where, cells, header, roles, minutes, endKnowable);
        final var first = ids.putIfAbsent(activity.key(), where);
        if (first != null) throw new IllegalArgumentException("duplicate id \"" + activity.key() + "\" (first on " + first + ")");
        sink.activity(activity);
      } catch (IllegalArgumentException e) {
        errors.add(where + ": " + e.getMessage());
      }
    });
    errors.throwIfAny();
  }

  private static ActivityRecord activity(String where, Map<String, String> cells, List<String> header, Map<Role, String> roles,
                                         boolean minutes, boolean endKnowable) {
    final var startText = cell(cells, roles.get(Role.START));
    if (startText.isEmpty()) throw new IllegalArgumentException("start is blank");
    final long start = Generic.time(startText);
    final Map<String, Object> metadata = new LinkedHashMap<>();
    final var endText = cell(cells, roles.get(Role.END));
    final var durationText = cell(cells, roles.get(Role.DURATION));
    long end;
    if (!endText.isEmpty()) {
      end = Generic.time(endText);
      if (end < start) throw new IllegalArgumentException("end " + endText + " is before start " + startText);
    } else if (!durationText.isEmpty()) {
      final long d = Generic.duration(durationText);
      end = start + (minutes && durationText.matches("\\d+(\\.\\d+)?") ? d * 60 : d);
    } else {
      end = start;
      // A blank end in a table that has ends: not known, rather than instantaneous.
      if (endKnowable) metadata.put("endUnknown", true);
    }
    final var type = cell(cells, roles.get(Role.TYPE));
    final var name = cell(cells, roles.get(Role.NAME));
    if (type.isEmpty() && name.isEmpty()) throw new IllegalArgumentException("type and name are both blank");
    final var id = cell(cells, roles.get(Role.ID));

    final Map<String, Object> parameters = new LinkedHashMap<>();
    final Map<String, Object> attributes = new LinkedHashMap<>();
    for (final var h : header) {
      final var value = cell(cells, h);
      if (value.isEmpty() || roles.containsValue(h) && !h.equals(roles.get(Role.PARAMETERS)) && !h.equals(roles.get(Role.ATTRIBUTES))) continue;
      if (h.equals(roles.get(Role.PARAMETERS))) parameters.putAll(jsonObject(h, value));
      else if (h.equals(roles.get(Role.ATTRIBUTES))) attributes.putAll(jsonObject(h, value));
      else if (ALIASES.get(normalize(h)) == Role.DISPLAY) attributes.put(h, value);
      else parameters.put(h, Generic.cell(value));
    }
    return new ActivityRecord(id.isEmpty() ? where : id, type.isEmpty() ? name : type, name.isEmpty() ? type : name,
        cell(cells, roles.get(Role.CATEGORY)), start, end, Json.write(attributes), Json.write(parameters), Json.write(metadata));
  }

  /** A cell as text: absent and JSON null cells are blank. */
  private static String cell(Map<String, String> cells, String column) {
    final var v = column == null ? null : cells.get(column);
    return v == null ? "" : v;
  }

  /** A resource cell: blank when absent, but Java null for a JSON null, which is a null sample (RAVEN's JSON). */
  private static String raw(Map<String, String> cells, String column) {
    return cells.containsKey(column) ? cells.get(column) : "";
  }

  /** A cell holding a JSON object; RAVEN writes its commas as semicolons ({@code {"a":1;"b":2}}). */
  private static Map<String, Object> jsonObject(String column, String text) {
    for (final var candidate : List.of(text, text.replace(';', ','))) {
      try (final var r = javax.json.Json.createReader(new StringReader(candidate))) {
        return new LinkedHashMap<>(r.readObject());
      } catch (RuntimeException ignored) {
        // try the next spelling
      }
    }
    throw new IllegalArgumentException("column \"" + column + "\" is not a JSON object: " + text);
  }

  // ---- resources ----

  /** Cell values with a meaning of their own in a resource column. */
  static final String NULL_TOKEN = "null", GAP_TOKEN = "gap";

  /** What a resource column holds, from a first pass over every row. */
  static final class Column {
    final String key;
    String firstNumber, firstBoolean, firstText;
    boolean allIntegers = true;

    Column(String key) { this.key = key; }

    void see(String where, String value) {
      if (value == null || value.isEmpty() || value.equalsIgnoreCase(NULL_TOKEN) || value.equalsIgnoreCase(GAP_TOKEN)) return;
      if (isNumber(value)) {
        if (firstNumber == null) firstNumber = where;
        if (!value.trim().matches("-?\\d+")) allIntegers = false;
      } else if (Generic.isBoolean(value)) {
        if (firstBoolean == null) firstBoolean = where;
      } else if (firstText == null) {
        firstText = where + " (\"" + value + "\")";
      }
    }

    /** "real", "integer", "boolean" or "string": declared in the config, else what every value is. */
    String type(JsonObject declared) {
      final var t = declared == null ? null : declared.getString("type", null);
      if (t != null) return declaredType(t, key);
      if (firstNumber != null && (firstText != null || firstBoolean != null)) {
        throw new IllegalArgumentException("resource \"" + key + "\" mixes numbers (first on " + firstNumber + ") with text (first on "
            + (firstText != null ? firstText : firstBoolean) + "). Fix the values, or declare its type as \"string\" in the adapter config");
      }
      if (firstNumber != null) return allIntegers ? "integer" : "real";
      if (firstBoolean != null && firstText == null) return "boolean";
      return "string";
    }
  }

  static String declaredType(String t, String key) {
    return switch (t.toLowerCase(Locale.ROOT)) {
      case "real", "float", "double", "number", "numeric" -> "real";
      case "integer", "int" -> "integer";
      case "boolean", "bool" -> "boolean";
      case "string", "state", "text", "discrete" -> "string";
      default -> throw new IllegalArgumentException("resource \"" + key + "\": unknown type \"" + t
          + "\" (real, integer, boolean or string)");
    };
  }

  private static final Pattern NUMBER = Pattern.compile("\\s*[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?\\s*|(?i)\\s*[-+]?(nan|inf|infinity)\\s*");

  static boolean isNumber(String s) {
    return NUMBER.matcher(s).matches();
  }

  /** A number as {@link #isNumber} takes it; NaN and infinity become null samples, counted, as the importer does for any. */
  private static double parseNumber(String v) {
    final var lower = v.toLowerCase(Locale.ROOT);
    if (lower.endsWith("nan")) return Double.NaN;
    if (lower.endsWith("inf") || lower.endsWith("infinity")) return lower.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    return Double.parseDouble(v);
  }

  /** Units in a header: {@code Power (W)} or {@code Power [W]}. */
  private static final Pattern HEADER_UNITS = Pattern.compile("(.*\\S)\\s*[(\\[]([^()\\[\\]]+)[)\\]]\\s*");

  /** The declaration of a resource: the config's facts over the header's, over the defaults. */
  static ResourceDecl declaration(String key, String type, JsonObject declared, Config config) {
    final var m = HEADER_UNITS.matcher(key);
    final boolean headerUnits = m.matches();
    final var d = declared == null ? JsonValue.EMPTY_JSON_OBJECT : declared;
    final boolean numeric = type.equals("real") || type.equals("integer");
    final var name = d.getString("name", headerUnits ? m.group(1) : key);
    final var units = d.getString("units", headerUnits ? m.group(2).trim() : null);
    final var interpolation = numeric ? interpolation(d.getString("interpolation", config.interpolation)) : "constant";
    return new ResourceDecl(key, name, List.of(), type.equals("real") ? "float" : type, numeric, units, interpolation,
        d.getString("category", null), type.equals("boolean") ? List.of("false", "true") : List.of(), null, null);
  }

  private static void readResources(List<String> header, Rows rows, Sink sink, Config config) throws Exception {
    final var roles = roles(header, config);
    final var time = roles.get(Role.TIME);
    if (time == null) throw new IllegalArgumentException("resources need a time column; the header has " + header);
    final var nameColumn = roles.get(Role.NAME);
    final var valueColumn = roles.get(Role.VALUE);
    // Long: time,name,value (one sample per row). Wide: every other column is a resource.
    final boolean longForm = nameColumn != null && valueColumn != null;
    for (final var key : config.resources.keySet()) {
      if (!longForm && !header.contains(key)) {
        throw new IllegalArgumentException("adapter config describes resource \"" + key + "\", but the header has no such column");
      }
    }

    final Map<String, Column> columns = new LinkedHashMap<>();
    if (!longForm) {
      for (final var h : header) {
        final var role = roles.entrySet().stream().filter(e -> e.getValue().equals(h)).map(Map.Entry::getKey).findFirst().orElse(null);
        if (role != Role.TIME) columns.put(h, new Column(h));
      }
    }
    final var errors = new Errors();
    rows.forEach((where, cells) -> {
      if (longForm) {
        final var name = cell(cells, nameColumn);
        if (name.isEmpty()) { errors.add(where + ": the resource name (column \"" + nameColumn + "\") is blank"); return; }
        columns.computeIfAbsent(name, Column::new).see(where, raw(cells, valueColumn));
      } else {
        for (final var c : columns.values()) c.see(where, raw(cells, c.key));
      }
    });
    errors.throwIfAny();
    if (columns.isEmpty()) throw new IllegalArgumentException("no resources: the file has a time column and nothing else");

    final Map<String, Integer> ordinals = new HashMap<>();
    final List<String> types = new ArrayList<>();
    for (final var c : columns.values()) {
      final var declared = config.resources.get(c.key);
      final var type = c.type(declared);
      ordinals.put(c.key, types.size());
      types.add(type);
      sink.declare(declaration(c.key, type, declared, config));
    }
    sink.manifestComplete();

    rows.forEach((where, cells) -> {
      try {
        final var t = cell(cells, time);
        if (t.isEmpty()) throw new IllegalArgumentException("time is blank");
        final long micros = Generic.time(t);
        if (longForm) {
          final var name = cell(cells, nameColumn);
          final int ordinal = ordinals.get(name);
          // In a long table a row is one sample: a blank value is a value of null.
          sample(sink, ordinal, name, types.get(ordinal), micros, raw(cells, valueColumn), SourceAdapter.NULL);
        } else {
          for (final var c : columns.values()) {
            final int ordinal = ordinals.get(c.key);
            // In a wide table a blank cell is no sample: the resource keeps its previous value.
            sample(sink, ordinal, c.key, types.get(ordinal), micros, raw(cells, c.key), (byte) -1);
          }
        }
      } catch (IllegalArgumentException e) {
        errors.add(where + ": " + e.getMessage());
      }
    });
    errors.throwIfAny();
  }

  /** One cell as a sample; {@code blank} is the kind a blank cell is, or -1 for none. */
  private static void sample(Sink sink, int ordinal, String key, String type, long t, String value, byte blank) throws Exception {
    if (value == null) {
      sink.sample(ordinal, t, Double.NaN, null, SourceAdapter.NULL);
      return;
    }
    final var v = value.trim();
    if (v.isEmpty()) {
      if (blank >= 0) sink.sample(ordinal, t, Double.NaN, null, blank);
    } else if (v.equalsIgnoreCase(NULL_TOKEN)) {
      sink.sample(ordinal, t, Double.NaN, null, SourceAdapter.NULL);
    } else if (v.equalsIgnoreCase(GAP_TOKEN)) {
      sink.sample(ordinal, t, Double.NaN, null, SourceAdapter.GAP);
    } else if (type.equals("real") || type.equals("integer")) {
      if (!isNumber(v)) throw new IllegalArgumentException("resource \"" + key + "\" is " + type + ", but the value is \"" + value + "\"");
      final double number = parseNumber(v);
      if (type.equals("integer") && Double.isFinite(number) && number != Math.rint(number)) {
        throw new IllegalArgumentException("resource \"" + key + "\" is integer, but the value is \"" + value + "\"");
      }
      sink.sample(ordinal, t, number, null, SourceAdapter.VALUE);
    } else if (type.equals("boolean")) {
      if (!Generic.isBoolean(v)) throw new IllegalArgumentException("resource \"" + key + "\" is boolean, but the value is \"" + value + "\"");
      sink.sample(ordinal, t, Double.NaN, v.toLowerCase(Locale.ROOT), SourceAdapter.VALUE);
    } else {
      sink.sample(ordinal, t, Double.NaN, value, SourceAdapter.VALUE);
    }
  }
}

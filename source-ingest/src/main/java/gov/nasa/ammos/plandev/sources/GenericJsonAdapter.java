package gov.nasa.ammos.plandev.sources;

import javax.json.JsonArray;
import javax.json.JsonNumber;
import javax.json.JsonObject;
import javax.json.JsonString;
import javax.json.JsonValue;
import javax.json.stream.JsonParser;
import javax.json.stream.JsonParsingException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Generic JSON, in either of two shapes (docs/sources/GENERIC_FORMATS.md, schema in generic-source.schema.json):
 *
 * <ul>
 * <li>PlanDev's: an object with {@code activities} and/or {@code resources} (and optionally {@code product}); each
 * resource declares its type, units and interpolation and lists its samples.</li>
 * <li>RAVEN's generic JSON: an array of flat records with RAVEN's field names ({@code Data Timestamp} /
 * {@code Data Value} for resources, {@code Tstart Assigned} ... for activities), read as {@link GenericTable} reads a
 * CSV with those headers.</li>
 * </ul>
 */
public final class GenericJsonAdapter implements SourceAdapter {
  private static final Descriptor DESCRIPTOR = new Descriptor(
      "generic_json", "JSON activities and resources", "1",
      List.of(".json", ".json.gz"), List.of("application/json"), List.of("resources", "activities"), null);

  @Override public Descriptor descriptor() { return DESCRIPTOR; }

  /** Top-level keys of PlanDev's shape; any other key means the object is something else (seqJSON, sim results...). */
  private static final Set<String> TOP_LEVEL = Set.of("activities", "resources", "product", "$schema", "description");
  private static final Pattern RAVEN_KEY = Pattern.compile("\"(Data Timestamp|Tstart Assigned)\"\\s*:");

  /**
   * An object whose top-level keys, as far as the head shows them, are only PlanDev's and include activities or
   * resources; or an array whose first record has a RAVEN time field.
   */
  @Override
  public boolean probe(byte[] head) {
    final var text = new String(head, StandardCharsets.UTF_8).stripLeading();
    if (text.startsWith("[")) {
      final int firstEnd = text.indexOf('}');
      return RAVEN_KEY.matcher(firstEnd < 0 ? text : text.substring(0, firstEnd)).find();
    }
    if (!text.startsWith("{")) return false;
    boolean data = false;
    try (final var p = javax.json.Json.createParser(new StringReader(text))) {
      p.next();
      while (p.hasNext()) {
        final var ev = p.next();
        if (ev == JsonParser.Event.END_OBJECT) break;
        final var key = p.getString();
        if (!TOP_LEVEL.contains(key)) return false;
        data |= key.equals("activities") || key.equals("resources");
        skipValue(p);
      }
    } catch (JsonParsingException | java.util.NoSuchElementException e) {
      // the head ends mid-document
    }
    return data;
  }

  /** Skips the next value. Not {@code skipArray}/{@code skipObject}: on a truncated document those never return. */
  static void skipValue(JsonParser p) {
    int depth = 0;
    do {
      switch (p.next()) {
        case START_OBJECT, START_ARRAY -> depth++;
        case END_OBJECT, END_ARRAY -> depth--;
        default -> {}
      }
    } while (depth > 0);
  }

  @Override
  public void read(InputStream in, Sink sink, String config) throws Exception {
    // ponytail: copied to a temporary file so every resource is declared (pass 1) before any sample (pass 2), in
    // memory bounded by the number of resources: JSON key order cannot be relied on to put metadata first.
    final Path copy = Files.createTempFile("generic-json", ".json");
    try {
      Files.copy(in, copy, StandardCopyOption.REPLACE_EXISTING);
      final int first;
      try (final var s = Files.newInputStream(copy)) {
        int c;
        do c = s.read(); while (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == 0xEF || c == 0xBB || c == 0xBF);
        first = c;
      }
      if (first == -1) throw new IllegalArgumentException("the file is empty");
      if (first == '[') readRaven(copy, sink, config);
      else if (first == '{') readPlanDev(copy, sink);
      else throw new IllegalArgumentException("not JSON: generic JSON is an object with activities and/or resources");
    } catch (JsonParsingException e) {
      final var at = e.getLocation();
      throw new IllegalArgumentException("malformed JSON at line " + at.getLineNumber() + ", column " + at.getColumnNumber()
          + ": " + e.getMessage());
    } catch (java.util.NoSuchElementException e) {
      throw new IllegalArgumentException("malformed JSON: the document ends early");
    } finally {
      Files.deleteIfExists(copy);
    }
  }

  private static JsonParser parser(Path file) throws java.io.IOException {
    return javax.json.Json.createParser(Files.newInputStream(file));
  }

  // ---- PlanDev's shape ----

  /** What pass 1 learns of a resource; its samples are read in pass 2. */
  private record Declared(SourceAdapter.ResourceDecl decl, String type) {}

  private static void readPlanDev(Path file, Sink sink) throws Exception {
    final List<Declared> resources = new ArrayList<>();
    final Map<String, Integer> keys = new HashMap<>();
    boolean data = false;
    try (final var p = parser(file)) {
      p.next();
      while (p.next() == JsonParser.Event.KEY_NAME) {
        final var key = p.getString();
        if (!TOP_LEVEL.contains(key)) {
          throw new IllegalArgumentException("unsupported top-level field \"" + key + "\" (expected activities, resources, product)");
        }
        if (key.equals("resources")) {
          expect(p, JsonParser.Event.START_ARRAY, "resources must be an array");
          data = true;
          JsonParser.Event ev;
          while ((ev = p.next()) == JsonParser.Event.START_OBJECT) {
            final var d = declare(p, "resources[" + resources.size() + "]");
            final var previous = keys.putIfAbsent(d.decl.key(), resources.size());
            if (previous != null) {
              throw new IllegalArgumentException("resources[" + resources.size() + "]: resource \"" + d.decl.key()
                  + "\" is declared twice (also resources[" + previous + "])");
            }
            resources.add(d);
          }
          if (ev != JsonParser.Event.END_ARRAY) throw new IllegalArgumentException("resources[" + resources.size() + "] is not an object");
        } else {
          data |= key.equals("activities");
          skipValue(p);
        }
      }
    }
    if (!data) throw new IllegalArgumentException("the object has neither activities nor resources");
    for (final var r : resources) sink.declare(r.decl);
    sink.manifestComplete();

    final var errors = new GenericTable.Errors();
    final Map<String, String> ids = new HashMap<>();
    try (final var p = parser(file)) {
      p.next();
      while (p.next() == JsonParser.Event.KEY_NAME) {
        switch (p.getString()) {
          case "product" -> {
            p.next();
            sink.productMetadata(product(p.getObject()));
          }
          case "activities" -> {
            expect(p, JsonParser.Event.START_ARRAY, "activities must be an array");
            int i = 0;
            JsonParser.Event ev;
            while ((ev = p.next()) != JsonParser.Event.END_ARRAY) {
              final var where = "activities[" + i++ + "]";
              if (ev != JsonParser.Event.START_OBJECT) throw new IllegalArgumentException(where + " is not an object");
              try {
                final var a = activity(p.getObject(), where);
                final var first = ids.putIfAbsent(a.key(), where);
                if (first != null) throw new IllegalArgumentException("duplicate id \"" + a.key() + "\" (also " + first + ")");
                sink.activity(a);
              } catch (IllegalArgumentException | ClassCastException e) {
                errors.add(where + ": " + message(e));
              }
            }
          }
          case "resources" -> {
            p.next();
            for (int i = 0; p.next() == JsonParser.Event.START_OBJECT; i++) samples(p, i, resources.get(i), sink, errors);
          }
          default -> skipValue(p);
        }
      }
    }
    errors.throwIfAny();
  }

  private static void expect(JsonParser p, JsonParser.Event event, String message) {
    if (p.next() != event) throw new IllegalArgumentException(message);
  }

  private static String message(Exception e) {
    return e instanceof ClassCastException ? "a field has the wrong JSON type (" + e.getMessage() + ")" : e.getMessage();
  }

  /** A resource object's fields other than its samples, which are only looked at to infer a missing type. */
  private static Declared declare(JsonParser p, String where) {
    final Map<String, JsonValue> fields = new HashMap<>();
    String inferred = null;
    while (p.next() == JsonParser.Event.KEY_NAME) {
      final var field = p.getString();
      if (!field.equals("samples")) {
        p.next();
        fields.put(field, p.getValue());
        continue;
      }
      expect(p, JsonParser.Event.START_ARRAY, where + ": samples must be an array");
      while (p.next() != JsonParser.Event.END_ARRAY) {
        final var value = sampleValue(p.getValue(), where);
        if (inferred == null && value != null && value != JsonValue.NULL) {
          inferred = value instanceof JsonNumber ? "real" : value == JsonValue.TRUE || value == JsonValue.FALSE ? "boolean" : "string";
        }
      }
    }
    final var name = text(fields.get("name"), where + ".name");
    final var key = text(fields.get("key"), where + ".key");
    if (name == null && key == null) throw new IllegalArgumentException(where + ": a resource needs a name");
    final var resourceKey = key != null ? key : name;
    final var declaredType = text(fields.get("type"), where + ".type");
    final var type = declaredType != null ? GenericTable.declaredType(declaredType, resourceKey) : inferred != null ? inferred : "string";
    final var o = javax.json.Json.createObjectBuilder();
    if (name != null) o.add("name", name);
    for (final var f : List.of("units", "interpolation", "category")) {
      final var v = text(fields.get(f), where + "." + f);
      if (v != null) o.add(f, v);
    }
    final var decl = GenericTable.declaration(resourceKey, type, o.build(), GenericTable.Config.NONE);
    return new Declared(new SourceAdapter.ResourceDecl(decl.key(), name != null ? name : resourceKey, List.of(), decl.dataType(),
        decl.numeric(), decl.units(), decl.interpolation(), decl.category(), decl.possibleStates(), null, null), type);
  }

  private static String text(JsonValue v, String where) {
    if (v == null || v == JsonValue.NULL) return null;
    if (v instanceof JsonString s) return s.getString();
    throw new IllegalArgumentException(where + " must be a string");
  }

  /** A sample's value ({@code [time, value]} or {@code {"time", "value"}}), or null for a gap. */
  private static JsonValue sampleValue(JsonValue sample, String where) {
    if (sample instanceof JsonArray a) {
      if (a.size() != 2) throw new IllegalArgumentException(where + ": a sample is [time, value], not " + a);
      return a.get(1);
    }
    if (sample instanceof JsonObject o) {
      if (o.getBoolean("gap", false)) return null;
      if (!o.containsKey("value")) throw new IllegalArgumentException(where + ": a sample object needs a value (or \"gap\": true): " + o);
      return o.get("value");
    }
    throw new IllegalArgumentException(where + ": a sample is [time, value] or {\"time\", \"value\"}, not " + sample);
  }

  private static void samples(JsonParser p, int ordinal, Declared r, Sink sink, GenericTable.Errors errors) throws Exception {
    final var where = "resources[" + ordinal + "] (\"" + r.decl.key() + "\")";
    while (p.next() == JsonParser.Event.KEY_NAME) {
      if (!p.getString().equals("samples")) {
        skipValue(p);
        continue;
      }
      p.next();
      for (int i = 0; p.next() != JsonParser.Event.END_ARRAY; i++) {
        final var sample = p.getValue();
        try {
          final var timeValue = sample instanceof JsonArray a ? a.get(0) : sample.asJsonObject().get("time");
          if (!(timeValue instanceof JsonString time)) throw new IllegalArgumentException("the time must be a string");
          final long t = Generic.time(time.getString());
          final var value = sampleValue(sample, where);
          if (value == null) sink.sample(ordinal, t, Double.NaN, null, SourceAdapter.GAP);
          else if (value == JsonValue.NULL) sink.sample(ordinal, t, Double.NaN, null, SourceAdapter.NULL);
          else if (r.decl.numeric()) {
            if (!(value instanceof JsonNumber n)) throw new IllegalArgumentException("the resource is " + r.type + ", but the value is " + value);
            if (r.type.equals("integer") && !n.isIntegral()) throw new IllegalArgumentException("the resource is integer, but the value is " + value);
            sink.sample(ordinal, t, n.doubleValue(), null, SourceAdapter.VALUE);
          } else if (r.type.equals("boolean")) {
            if (value != JsonValue.TRUE && value != JsonValue.FALSE) throw new IllegalArgumentException("the resource is boolean, but the value is " + value);
            sink.sample(ordinal, t, Double.NaN, value.toString(), SourceAdapter.VALUE);
          } else {
            if (!(value instanceof JsonString s)) throw new IllegalArgumentException("the resource is string, but the value is " + value);
            sink.sample(ordinal, t, Double.NaN, s.getString(), SourceAdapter.VALUE);
          }
        } catch (IllegalArgumentException | ClassCastException | IndexOutOfBoundsException e) {
          errors.add(where + ".samples[" + i + "]: " + message(e));
        }
      }
    }
  }

  private static final Set<String> ACTIVITY_FIELDS =
      Set.of("id", "type", "name", "category", "start", "end", "duration", "parameters", "attributes");

  private static SourceAdapter.ActivityRecord activity(JsonObject o, String where) {
    final var type = text(o.get("type"), "type");
    final var name = text(o.get("name"), "name");
    if (type == null && name == null) throw new IllegalArgumentException("an activity needs a type");
    final var startText = text(o.get("start"), "start");
    if (startText == null) throw new IllegalArgumentException("an activity needs a start");
    final long start = Generic.time(startText);
    final Map<String, Object> metadata = new LinkedHashMap<>();
    long end = start;
    if (o.containsKey("end") && o.get("end") != JsonValue.NULL) {
      final var endText = text(o.get("end"), "end");
      end = Generic.time(endText);
      if (end < start) throw new IllegalArgumentException("end " + endText + " is before start " + startText);
    } else if (o.containsKey("duration") && o.get("duration") != JsonValue.NULL) {
      final var d = o.get("duration");
      end = start + Generic.duration(d instanceof JsonString s ? s.getString() : d.toString());
    } else if (o.containsKey("end") || o.containsKey("duration")) {
      // "end": null says the end is not known; leaving both out says the activity is instantaneous.
      metadata.put("endUnknown", true);
    }
    final var id = o.get("id");
    final Map<String, Object> attributes = new LinkedHashMap<>();
    if (o.get("attributes") instanceof JsonObject a) attributes.putAll(a);
    for (final var e : o.entrySet()) if (!ACTIVITY_FIELDS.contains(e.getKey())) attributes.put(e.getKey(), e.getValue());
    final var parameters = o.get("parameters");
    if (parameters != null && parameters != JsonValue.NULL && !(parameters instanceof JsonObject)) {
      throw new IllegalArgumentException("parameters must be an object");
    }
    return new SourceAdapter.ActivityRecord(
        id == null || id == JsonValue.NULL ? where : id instanceof JsonString s ? s.getString() : id.toString(),
        type != null ? type : name, name != null ? name : type, text(o.get("category"), "category"), start, end,
        Json.write(attributes), parameters instanceof JsonObject ? parameters.toString() : "{}", Json.write(metadata));
  }

  private static ProductMetadata product(JsonObject o) {
    final var generatedAt = text(o.get("generatedAt"), "product.generatedAt");
    final Map<String, Object> mission = o.get("mission") instanceof JsonObject m ? new LinkedHashMap<>(m) : null;
    return new ProductMetadata(generatedAt == null ? null : Instant.ofEpochSecond(0, Generic.time(generatedAt) * 1000),
        text(o.get("version"), "product.version"), text(o.get("name"), "product.name"), mission);
  }

  // ---- RAVEN's shape ----

  private static void readRaven(Path file, Sink sink, String config) throws Exception {
    final Set<String> header = new LinkedHashSet<>();
    forEachRecord(file, (where, record) -> header.addAll(record.keySet()));
    if (header.isEmpty()) throw new IllegalArgumentException("the file is an empty array");
    GenericTable.read(List.copyOf(header), rows -> forEachRecord(file, (where, record) -> {
      final Map<String, String> cells = new LinkedHashMap<>();
      for (final var e : record.entrySet()) {
        final var v = e.getValue();
        // A JSON null stays null: a null sample for a resource, a blank cell anywhere else.
        cells.put(e.getKey(), v == JsonValue.NULL ? null : v instanceof JsonString s ? s.getString() : v.toString());
      }
      rows.accept(where, cells);
    }), sink, GenericTable.Config.parse(config));
  }

  private interface RecordConsumer {
    void accept(String where, JsonObject record) throws Exception;
  }

  private static void forEachRecord(Path file, RecordConsumer f) throws Exception {
    try (final var p = parser(file)) {
      p.next();
      int i = 0;
      while (p.hasNext()) {
        final var ev = p.next();
        if (ev == JsonParser.Event.END_ARRAY) break;
        final var where = "record " + i++;
        if (ev != JsonParser.Event.START_OBJECT) throw new IllegalArgumentException(where + " is not an object");
        f.accept(where, p.getObject());
      }
    }
  }
}

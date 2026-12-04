package gov.nasa.ammos.plandev.sources;

import javax.json.JsonArray;
import javax.json.JsonNumber;
import javax.json.JsonObject;
import javax.json.JsonString;
import javax.json.JsonValue;
import javax.json.stream.JsonParser;
import javax.json.stream.JsonParsingException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Simulation results JSON ("version": "3") as written for a converted state product, e.g. a Raven KPT file:
 * {@code version}, {@code start_time}, {@code model.resource_types} (name, schema, optional unit) and
 * {@code results.profiles}, one per resource, each a list of {@code {duration (µs), dynamics}} segments.
 * Only resources are read: activities, spans and everything else are skipped. This is not the
 * orchestration's SimulationResultsWriter output, and other versions are rejected.
 *
 * Resource schema types: {@code real} (numeric, {@code linear}; dynamics {@code {initial, rate (per second)}}),
 * {@code int} (numeric, held; dynamics a number), {@code string} and {@code boolean} (states; dynamics the
 * value). A {@code null} dynamics is a valid null. Anything else (structs, series, missing or malformed
 * dynamics, negative durations) fails the import rather than being dropped.
 *
 * A real segment's value is a sample at its start. Where its end value ({@code initial + rate * duration})
 * is not the next segment's {@code initial}, a sample at the boundary keeps the jump from being drawn as a
 * ramp; the last segment's end is a sample too.
 *
 * {@code version}, {@code start_time} and {@code model} must come before {@code results}, as the exporter
 * writes them. The product's {@code name} and {@code model.metadata} are reported as {@link ProductMetadata}.
 */
public final class SimResultsJsonAdapter implements SourceAdapter {
  private static final Descriptor DESCRIPTOR = new Descriptor(
      "sim_results_json", "Simulation results v3 (JSON, e.g. converted KPT)", "1",
      List.of(".json", ".json.gz"), List.of("application/json"), List.of("resources"), null);

  private enum Kind { REAL, INT, STRING, BOOLEAN }

  @Override public Descriptor descriptor() { return DESCRIPTOR; }

  @Override
  public boolean probe(byte[] head) {
    final var text = new String(head, StandardCharsets.UTF_8).stripLeading();
    return text.startsWith("{") && text.contains("\"simulation_arguments\"") && text.contains("\"start_time\"");
  }

  @Override
  public void read(InputStream in, Sink sink, String config) throws Exception {
    final Map<String, Integer> ordinals = new HashMap<>();
    final List<Kind> kinds = new ArrayList<>();
    Long start = null;
    String name = null, version = null;
    boolean model = false, resultsRead = false;
    // ponytail: "model" is built as a tree (a few KB with no activity types). Stream it if models get huge.
    try (final JsonParser p = javax.json.Json.createParser(in)) {
      if (!p.hasNext() || p.next() != JsonParser.Event.START_OBJECT) {
        throw new IllegalArgumentException("simulation results JSON must be an object");
      }
      while (p.hasNext()) {
        final var ev = p.next();
        if (ev == JsonParser.Event.END_OBJECT) break;
        if (ev != JsonParser.Event.KEY_NAME) continue;
        switch (p.getString()) {
          case "version" -> {
            final var e = p.next();
            version = e == JsonParser.Event.VALUE_STRING || e == JsonParser.Event.VALUE_NUMBER ? p.getString() : "?";
            if (!version.equals("3")) throw new IllegalArgumentException("simulation results version " + version + " is not supported (only version 3)");
          }
          case "name" -> name = p.next() == JsonParser.Event.VALUE_STRING ? p.getString() : null;
          case "start_time" -> {
            if (p.next() != JsonParser.Event.VALUE_STRING) throw new IllegalArgumentException("start_time must be a string");
            final var text = p.getString();
            try {
              start = ChronoUnit.MICROS.between(Instant.EPOCH, OffsetDateTime.parse(text).toInstant());
            } catch (DateTimeParseException e) {
              throw new IllegalArgumentException("start_time \"" + text + "\" is not an ISO-8601 time with an offset");
            }
          }
          case "model" -> {
            if (p.next() != JsonParser.Event.START_OBJECT) throw new IllegalArgumentException("model must be an object");
            final var m = p.getObject();
            if (!(m.get("resource_types") instanceof JsonArray types)) throw new IllegalArgumentException("model.resource_types is missing");
            for (final var t : types) {
              final var where = "model.resource_types[" + kinds.size() + "]";
              if (!(t instanceof JsonObject type)) throw new IllegalArgumentException(where + " is not an object");
              final var decl = decl(type, where, kinds);
              if (ordinals.put(decl.key(), ordinals.size()) != null) throw new IllegalArgumentException("resource " + decl.key() + " is declared twice");
              sink.declare(decl);
            }
            final Map<String, Object> mission = new LinkedHashMap<>();
            if (m.get("metadata") instanceof JsonObject metadata) metadata.forEach((k, v) -> mission.put(k, v instanceof JsonString s ? s.getString() : v.toString()));
            sink.productMetadata(new ProductMetadata(null, null, name, mission.isEmpty() ? null : mission));
            model = true;
          }
          case "results" -> {
            if (version == null) throw new IllegalArgumentException("version must come before results");
            if (start == null) throw new IllegalArgumentException("start_time must come before results");
            if (!model) throw new IllegalArgumentException("model must come before results");
            if (resultsRead) throw new IllegalArgumentException("results appears twice");
            if (p.next() != JsonParser.Event.START_OBJECT) throw new IllegalArgumentException("results must be an object");
            sink.manifestComplete();
            results(p, sink, start, ordinals, kinds);
            resultsRead = true;
          }
          default -> GenericJsonAdapter.skipValue(p);
        }
      }
    } catch (NoSuchElementException | JsonParsingException e) {
      throw new IllegalArgumentException("malformed JSON: " + e.getMessage());
    }
    if (version == null || start == null) throw new IllegalArgumentException("not simulation results: version or start_time is missing");
    if (!resultsRead) sink.manifestComplete();
  }

  private static ResourceDecl decl(JsonObject type, String where, List<Kind> kinds) {
    if (!(type.get("name") instanceof JsonString n) || n.getString().isEmpty()) throw new IllegalArgumentException(where + " has no name");
    final var name = n.getString();
    if (!(type.get("schema") instanceof JsonObject schema) || !(schema.get("type") instanceof JsonString t)) {
      throw new IllegalArgumentException("resource " + name + " has no schema type");
    }
    final var kind = switch (t.getString()) {
      case "real" -> Kind.REAL;
      case "int" -> Kind.INT;
      case "string" -> Kind.STRING;
      case "boolean" -> Kind.BOOLEAN;
      default -> throw new IllegalArgumentException("resource " + name + " has schema type " + t.getString()
          + ", which is not supported (real, int, string, boolean)");
    };
    kinds.add(kind);
    String unit = "";
    if (schema.get("metadata") instanceof JsonObject metadata && metadata.get("unit") instanceof JsonObject u) unit = u.getString("value", "");
    final boolean numeric = kind == Kind.REAL || kind == Kind.INT;
    return new ResourceDecl(name, name, List.of(),
        switch (kind) { case REAL -> "float"; case INT -> "integer"; case STRING -> "string"; case BOOLEAN -> "boolean"; },
        numeric, unit, kind == Kind.REAL ? "linear" : "constant", "",
        kind == Kind.BOOLEAN ? List.of("false", "true") : List.of(), null, null);
  }

  private static void results(
      JsonParser p, Sink sink, long start, Map<String, Integer> ordinals, List<Kind> kinds) throws Exception
  {
    while (p.hasNext()) {
      final var ev = p.next();
      if (ev == JsonParser.Event.END_OBJECT) return;
      if (ev != JsonParser.Event.KEY_NAME) continue;
      if (!p.getString().equals("profiles")) { GenericJsonAdapter.skipValue(p); continue; }
      if (p.next() != JsonParser.Event.START_OBJECT) throw new IllegalArgumentException("results.profiles must be an object");
      while (p.hasNext()) {
        final var pe = p.next();
        if (pe == JsonParser.Event.END_OBJECT) break;
        final var name = p.getString();
        final Integer ordinal = ordinals.get(name);
        // The catalog is published before samples, so every profile must be in model.resource_types.
        if (ordinal == null) throw new IllegalArgumentException("profile for undeclared resource " + name);
        if (p.next() != JsonParser.Event.START_OBJECT) throw new IllegalArgumentException("profile " + name + " must be an object");
        profile(p, new Walk(sink, ordinal, name, kinds.get(ordinal), start));
      }
    }
  }

  private static void profile(JsonParser p, Walk walk) throws Exception {
    while (p.hasNext()) {
      final var ev = p.next();
      if (ev == JsonParser.Event.END_OBJECT) break;
      if (ev != JsonParser.Event.KEY_NAME) continue;
      if (!p.getString().equals("segments")) { GenericJsonAdapter.skipValue(p); continue; }
      if (p.next() != JsonParser.Event.START_ARRAY) throw new IllegalArgumentException("profile " + walk.name + ": segments must be an array");
      int i = 0;
      for (var e = p.next(); e != JsonParser.Event.END_ARRAY; e = p.next(), i++) {
        if (e != JsonParser.Event.START_OBJECT) throw new IllegalArgumentException("profile " + walk.name + " segment " + i + " is not an object");
        segment(p.getObject(), walk, "profile " + walk.name + " segment " + i);
      }
    }
    walk.finish();
  }

  /** One {@code {duration, dynamics}} segment, checked against the resource's kind. */
  private static void segment(JsonObject o, Walk walk, String where) throws Exception {
    if (!(o.get("duration") instanceof JsonNumber d) || !d.isIntegral() || d.longValue() < 0) {
      throw new IllegalArgumentException(where + ": duration must be a non-negative whole number of microseconds");
    }
    if (!o.containsKey("dynamics")) throw new IllegalArgumentException(where + ": dynamics is missing");
    final var v = o.get("dynamics");
    double initial = Double.NaN, rate = 0;
    String text = null;
    if (v != JsonValue.NULL) {
      switch (walk.kind) {
        case REAL -> {
          if (v instanceof JsonObject dyn && dyn.keySet().equals(Set.of("initial", "rate"))
              && dyn.get("initial") instanceof JsonNumber i && dyn.get("rate") instanceof JsonNumber r) {
            initial = i.doubleValue();
            rate = r.doubleValue();
          } else if (v instanceof JsonNumber n) {
            initial = n.doubleValue();
          } else {
            throw new IllegalArgumentException(where + ": real dynamics must be {initial, rate} numbers, not " + v);
          }
        }
        case INT -> {
          if (!(v instanceof JsonNumber n) || !n.isIntegral()) throw new IllegalArgumentException(where + ": int dynamics must be a whole number, not " + v);
          initial = n.doubleValue();
        }
        case STRING -> {
          if (!(v instanceof JsonString s)) throw new IllegalArgumentException(where + ": string dynamics must be a string, not " + v);
          text = s.getString();
        }
        case BOOLEAN -> {
          if (v != JsonValue.TRUE && v != JsonValue.FALSE) throw new IllegalArgumentException(where + ": boolean dynamics must be true or false, not " + v);
          text = v.toString();
        }
      }
    }
    walk.segment(d.longValue(), initial, rate, text);
  }

  /** Emits one profile's samples as its segments arrive. */
  private static final class Walk {
    private final Sink sink;
    private final int ordinal;
    private final String name;
    private final Kind kind;
    private final boolean numeric;
    private long t, lastDuration;
    private double endValue = Double.NaN;
    private String lastText;
    private boolean any;

    Walk(Sink sink, int ordinal, String name, Kind kind, long start) {
      this.sink = sink;
      this.ordinal = ordinal;
      this.name = name;
      this.kind = kind;
      this.numeric = kind == Kind.REAL || kind == Kind.INT;
      this.t = start;
    }

    void segment(long duration, double initial, double rate, String text) throws Exception {
      if (numeric) {
        // The previous segment ended off this one's start: a jump, not a ramp.
        if (any && !Double.isNaN(endValue) && !close(endValue, initial)) sink.sample(ordinal, t, endValue, null, VALUE);
        if (Double.isNaN(initial)) sink.sample(ordinal, t, Double.NaN, null, NULL);
        else sink.sample(ordinal, t, initial, null, VALUE);
        endValue = initial + rate * duration / 1e6;
      } else if (text == null) {
        sink.sample(ordinal, t, Double.NaN, null, NULL);
      } else {
        sink.sample(ordinal, t, Double.NaN, text, VALUE);
      }
      lastText = text;
      lastDuration = duration;
      any = true;
      t += duration;
    }

    /** The end of the last segment, when it has any length: it is where the profile's coverage ends. */
    void finish() throws Exception {
      if (!any || lastDuration == 0) return;
      if (numeric && !Double.isNaN(endValue)) sink.sample(ordinal, t, endValue, null, VALUE);
      else if (!numeric && lastText != null) sink.sample(ordinal, t, Double.NaN, lastText, VALUE);
    }

    private static boolean close(double a, double b) {
      return Math.abs(a - b) <= 1e-9 * Math.max(1, Math.max(Math.abs(a), Math.abs(b)));
    }
  }
}

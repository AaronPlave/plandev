package gov.nasa.ammos.plandev.sources;

import javax.json.JsonObject;
import javax.json.JsonString;
import javax.json.stream.JsonParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Simulation results JSON ("version": "3"), as exported for a converted state file such as a Raven KPT product:
 * {@code start_time}, {@code model.resource_types} (name, schema, optional unit) and
 * {@code results.profiles}, one per resource, each a list of {@code {duration (µs), dynamics}} segments.
 * Only resources are read: activities, spans and everything else are skipped.
 *
 * {@code real} (and {@code int}) resources are numeric, declared {@code linear}. A segment's {@code dynamics}
 * is {@code {initial, rate (per second)}}: its value is a sample at the segment start. Where the segment's
 * end value ({@code initial + rate * duration}) is not the next segment's {@code initial}, a sample at the
 * boundary keeps the jump from being drawn as a ramp; the last segment's end is a sample too. Anything
 * else (string, boolean) is a discrete resource whose {@code dynamics} is the value.
 *
 * {@code model} must come before {@code results}, as the exporter writes it. The product's {@code name} and
 * {@code model.metadata} are reported as {@link ProductMetadata}.
 */
public final class SimResultsJsonAdapter implements SourceAdapter {
  private static final Descriptor DESCRIPTOR = new Descriptor(
      "sim_results_json", "Simulation results (JSON)", "1",
      List.of(".json", ".json.gz"), List.of("application/json"), List.of("resources"), null);

  @Override public Descriptor descriptor() { return DESCRIPTOR; }

  @Override
  public boolean probe(byte[] head) {
    final var text = new String(head, StandardCharsets.UTF_8).stripLeading();
    return text.startsWith("{") && text.contains("\"simulation_arguments\"") && text.contains("\"start_time\"");
  }

  @Override
  public void read(InputStream in, Sink sink, String config) throws Exception {
    final Map<String, Integer> ordinals = new HashMap<>();
    final List<ResourceDecl> decls = new java.util.ArrayList<>();
    long start = 0;
    String name = null;
    boolean manifestDone = false;
    // ponytail: "model" is built as a tree (a few KB with no activity types). Stream it if models get huge.
    try (final JsonParser p = javax.json.Json.createParser(in)) {
      if (!p.hasNext() || p.next() != JsonParser.Event.START_OBJECT) {
        throw new IllegalArgumentException("Simulation results JSON must be an object");
      }
      while (p.hasNext()) {
        final var ev = p.next();
        if (ev == JsonParser.Event.END_OBJECT) break;
        if (ev != JsonParser.Event.KEY_NAME) continue;
        switch (p.getString()) {
          case "name" -> { p.next(); name = p.getString(); }
          case "start_time" -> {
            p.next();
            start = ChronoUnit.MICROS.between(Instant.EPOCH, OffsetDateTime.parse(p.getString()).toInstant());
          }
          case "model" -> {
            p.next();
            final var model = p.getObject();
            for (final var type : model.getJsonArray("resource_types").getValuesAs(JsonObject.class)) {
              final var decl = decl(type);
              ordinals.put(decl.key(), decls.size());
              decls.add(decl);
              sink.declare(decl);
            }
            final Map<String, Object> mission = new LinkedHashMap<>();
            final var metadata = model.getJsonObject("metadata");
            if (metadata != null) metadata.forEach((k, v) -> mission.put(k, v instanceof JsonString s ? s.getString() : v.toString()));
            sink.productMetadata(new ProductMetadata(null, null, name, mission.isEmpty() ? null : mission));
          }
          case "results" -> {
            p.next();
            if (!manifestDone) { manifestDone = true; sink.manifestComplete(); }
            results(p, sink, start, ordinals, decls);
          }
          default -> skipValue(p);
        }
      }
    }
    if (!manifestDone) sink.manifestComplete();
  }

  private static ResourceDecl decl(JsonObject type) {
    final var schema = type.getJsonObject("schema");
    final var kind = schema.getString("type", "string");
    final boolean real = kind.equals("real"), numeric = real || kind.equals("int");
    String unit = "";
    final var metadata = schema.getJsonObject("metadata");
    if (metadata != null && metadata.getJsonObject("unit") != null) unit = metadata.getJsonObject("unit").getString("value", "");
    final var name = type.getString("name");
    return new ResourceDecl(name, name, List.of(), real ? "float" : numeric ? "integer" : "string", numeric, unit,
        real ? "linear" : "constant", "", List.of(), null, null);
  }

  private static void results(
      JsonParser p, Sink sink, long start, Map<String, Integer> ordinals, List<ResourceDecl> decls) throws Exception
  {
    while (p.hasNext()) {
      final var ev = p.next();
      if (ev == JsonParser.Event.END_OBJECT) return;
      if (ev != JsonParser.Event.KEY_NAME) continue;
      if (!p.getString().equals("profiles")) { skipValue(p); continue; }
      p.next(); // START_OBJECT
      while (p.hasNext()) {
        final var pe = p.next();
        if (pe == JsonParser.Event.END_OBJECT) break;
        if (pe != JsonParser.Event.KEY_NAME) continue;
        final var name = p.getString();
        final Integer ordinal = ordinals.get(name);
        // The catalog is published before samples, so every profile must be in model.resource_types.
        if (ordinal == null) throw new IllegalArgumentException("Profile for undeclared resource " + name);
        p.next(); // START_OBJECT
        profile(p, new Walk(sink, ordinal, decls.get(ordinal).numeric(), start));
      }
    }
  }

  private static void profile(JsonParser p, Walk walk) throws Exception {
    while (p.hasNext()) {
      final var ev = p.next();
      if (ev == JsonParser.Event.END_OBJECT) break;
      if (ev != JsonParser.Event.KEY_NAME) continue;
      if (!p.getString().equals("segments")) { skipValue(p); continue; }
      p.next(); // START_ARRAY
      while (p.next() == JsonParser.Event.START_OBJECT) segment(p, walk);
    }
    walk.finish();
  }

  /** One {@code {duration, dynamics}} object; the parser is on its START_OBJECT. */
  private static void segment(JsonParser p, Walk walk) throws Exception {
    long duration = 0;
    double initial = Double.NaN, rate = 0;
    String text = null;
    while (p.hasNext()) {
      final var ev = p.next();
      if (ev == JsonParser.Event.END_OBJECT) break;
      if (ev != JsonParser.Event.KEY_NAME) continue;
      if (p.getString().equals("duration")) {
        p.next();
        duration = Long.parseLong(p.getString());
      } else if (p.getString().equals("dynamics")) {
        switch (p.next()) {
          case START_OBJECT -> {
            while (p.next() == JsonParser.Event.KEY_NAME) {
              final var key = p.getString();
              final var v = p.next();
              if (v == JsonParser.Event.VALUE_NUMBER && key.equals("initial")) initial = Double.parseDouble(p.getString());
              else if (v == JsonParser.Event.VALUE_NUMBER && key.equals("rate")) rate = Double.parseDouble(p.getString());
              else if (v == JsonParser.Event.START_OBJECT) p.skipObject();
              else if (v == JsonParser.Event.START_ARRAY) p.skipArray();
            }
          }
          case VALUE_NUMBER -> initial = Double.parseDouble(p.getString());
          case VALUE_STRING -> text = p.getString();
          case VALUE_TRUE -> text = "true";
          case VALUE_FALSE -> text = "false";
          case START_ARRAY -> p.skipArray();
          default -> {} // null: a valid null sample
        }
      }
    }
    walk.segment(duration, initial, rate, text);
  }

  /** Emits one profile's samples as its segments arrive. */
  private static final class Walk {
    private final Sink sink;
    private final int ordinal;
    private final boolean numeric;
    private long t, lastDuration;
    private double endValue = Double.NaN;
    private String lastText;
    private boolean any;

    Walk(Sink sink, int ordinal, boolean numeric, long start) {
      this.sink = sink;
      this.ordinal = ordinal;
      this.numeric = numeric;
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

  /** Skips the value after a key: the parser is on the KEY_NAME. */
  private static void skipValue(JsonParser p) {
    switch (p.next()) {
      case START_OBJECT -> p.skipObject();
      case START_ARRAY -> p.skipArray();
      default -> {}
    }
  }
}

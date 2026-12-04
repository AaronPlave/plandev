package gov.nasa.ammos.plandev.sources;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SimResultsJsonAdapterTest {
  private static final long T0 = TolAdapter.parseTime("2026-106T00:00:00.000");
  private static final long S = 1_000_000L;

  private static final String FILE = """
      {"version":"3","name":"Raven kpt","start_time":"2026-04-16T00:00:00+00:00","duration":"1:00:00",
       "simulation_arguments":{},"activities":[{"x":1}],"tags":[],
       "model":{"activity_types":[],"resource_types":[
         {"name":"q","schema":{"type":"real"}},
         {"name":"rate","schema":{"type":"real","metadata":{"unit":{"value":"deg/s"}}}},
         {"name":"mode","schema":{"type":"string"}}],
        "metadata":{"mission":"Raven","source":"x.xml"}},
       "results":{"spans":[],"profiles":{
         "q":{"type":"real","schema":{"type":"real"},"segments":[
           {"duration":20000000,"dynamics":{"initial":1.0,"rate":0.1}},
           {"duration":10000000,"dynamics":{"initial":3.0,"rate":0.0}},
           {"duration":5000000,"dynamics":{"initial":9.0,"rate":-1.0}}]},
         "rate":{"type":"real","schema":{"type":"real"},"segments":[{"duration":0,"dynamics":{"initial":5,"rate":0}}]},
         "mode":{"type":"discrete","schema":{"type":"string"},"segments":[
           {"duration":30000000,"dynamics":"A"},{"duration":0,"dynamics":"B"}]}}}}
      """;

  private record Sample(String key, long t, double num, String text) {}

  private static final class Collect implements SourceAdapter.Sink {
    final List<SourceAdapter.ResourceDecl> decls = new ArrayList<>();
    final List<Sample> samples = new ArrayList<>();
    SourceAdapter.ProductMetadata product;
    boolean manifest;

    @Override public void declare(SourceAdapter.ResourceDecl d) { decls.add(d); }
    @Override public void manifestComplete() { manifest = true; }
    @Override public void productMetadata(SourceAdapter.ProductMetadata p) { product = p; }
    @Override public void sample(int resource, long t, double num, String text, byte kind) {
      if (!manifest) throw new AssertionError("sample before the manifest");
      samples.add(new Sample(decls.get(resource).key(), t, num, text));
    }
    List<Sample> of(String key) { return samples.stream().filter(s -> s.key.equals(key)).toList(); }
  }

  private static Collect read(String json) throws Exception {
    final var sink = new Collect();
    new SimResultsJsonAdapter().read(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), sink, null);
    return sink;
  }

  @Test
  void readsSegmentsAsLinearSamplesWithJumpsAndAFinalEnd() throws Exception {
    final var sink = read(FILE);
    assertEquals("linear", sink.decls.get(0).interpolation());
    assertEquals("deg/s", sink.decls.get(1).units());
    assertFalse(sink.decls.get(2).numeric());
    assertEquals("Raven kpt", sink.product.suggestedName());
    assertEquals("Raven", sink.product.mission().get("mission"));

    // 1.0 ramps to 3.0 (continuous: no boundary sample); 3.0 holds, then jumps to 9.0 (boundary sample of 3.0);
    // 9.0 ramps down to 4.0 at the end.
    assertEquals(List.of(
        new Sample("q", T0, 1.0, null), new Sample("q", T0 + 20 * S, 3.0, null),
        new Sample("q", T0 + 30 * S, 3.0, null), new Sample("q", T0 + 30 * S, 9.0, null),
        new Sample("q", T0 + 35 * S, 4.0, null)), sink.of("q"));
    assertEquals(List.of(new Sample("rate", T0, 5.0, null)), sink.of("rate")); // zero-length: no end sample
    assertEquals(List.of(new Sample("mode", T0, Double.NaN, "A"), new Sample("mode", T0 + 30 * S, Double.NaN, "B")),
        sink.of("mode"));
  }

  @Test
  void probeTakesASimulationResultsObjectOnly() {
    final var adapter = new SimResultsJsonAdapter();
    assertTrue(adapter.probe(FILE.getBytes(StandardCharsets.UTF_8)));
    assertFalse(adapter.probe("[{\"inputFiles\": []}]".getBytes(StandardCharsets.UTF_8)));
    assertFalse(adapter.probe("{\"a\": 1}".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void readsIntBooleanAndNullDynamics() throws Exception {
    final var sink = read("""
        {"version":"3","start_time":"2026-04-16T00:00:00Z","simulation_arguments":{},
         "model":{"resource_types":[{"name":"n","schema":{"type":"int"}},{"name":"on","schema":{"type":"boolean"}}]},
         "results":{"profiles":{
           "n":{"segments":[{"duration":10000000,"dynamics":2},{"duration":0,"dynamics":null}]},
           "on":{"segments":[{"duration":10000000,"dynamics":true},{"duration":0,"dynamics":false}]}}}}""");
    assertEquals("integer", sink.decls.get(0).dataType());
    assertEquals("constant", sink.decls.get(0).interpolation());
    assertEquals(List.of("false", "true"), sink.decls.get(1).possibleStates());
    final var n = sink.of("n");
    assertEquals(2.0, n.get(0).num);
    assertTrue(Double.isNaN(n.get(n.size() - 1).num), "null dynamics is a null sample");
    assertEquals(List.of("true", "false"), sink.of("on").stream().map(Sample::text).toList());
  }

  @Test
  void rejectsWhatItCannotReadInsteadOfDroppingIt() {
    final var undeclared = failure(FILE.replace("\"rate\":{\"type\"", "\"nope\":{\"type\""));
    assertTrue(undeclared.contains("undeclared resource nope"), undeclared);
    assertTrue(failure(FILE.replace("\"version\":\"3\"", "\"version\":\"4\"")).contains("version 4 is not supported"));
    assertTrue(failure(FILE.replace("\"start_time\":\"2026-04-16T00:00:00+00:00\",", "")).contains("start_time must come before results"));
    assertTrue(failure(FILE.replace("2026-04-16T00:00:00+00:00", "yesterday")).contains("start_time \"yesterday\""));
    assertTrue(failure(FILE.replace("\"type\":\"string\"}}]", "\"type\":\"struct\"}}]")).contains("schema type struct"));
    assertTrue(failure(FILE.replace("\"dynamics\":\"A\"", "\"dynamics\":{\"a\":1}")).contains("string dynamics must be a string"));
    assertTrue(failure(FILE.replace("{\"initial\":3.0,\"rate\":0.0}", "{\"initial\":3.0}")).contains("real dynamics must be {initial, rate}"));
    assertTrue(failure(FILE.replace("{\"initial\":3.0,\"rate\":0.0}", "[3.0]")).contains("real dynamics"));
    assertTrue(failure(FILE.replace("\"duration\":10000000", "\"duration\":-1")).contains("duration must be a non-negative"));
    assertTrue(failure(FILE.replace(",\"dynamics\":\"B\"", "")).contains("dynamics is missing"));
    final var order = FILE.replace("\"model\":{", "\"modelx\":{");
    assertTrue(failure(order).contains("model must come before results"));
  }

  private static String failure(String json) {
    return assertThrows(IllegalArgumentException.class, () -> read(json)).getMessage();
  }
}

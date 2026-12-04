package gov.nasa.ammos.plandev.sources;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The generic CSV and JSON adapters, on the SYNTHETIC examples in docs/sources/examples and small inline files. */
@org.junit.jupiter.api.Timeout(30)
final class GenericAdaptersTest {
  private static final Path EXAMPLES = Path.of("../docs/sources/examples");

  private record Sample(int resource, long t, double num, String text, byte kind) {}

  private static final class Collect implements SourceAdapter.Sink {
    final List<SourceAdapter.ResourceDecl> decls = new ArrayList<>();
    final List<Sample> samples = new ArrayList<>();
    final List<SourceAdapter.ActivityRecord> activities = new ArrayList<>();
    SourceAdapter.ProductMetadata product;
    boolean manifest;

    @Override public void declare(SourceAdapter.ResourceDecl decl) { assertFalse(manifest); decls.add(decl); }
    @Override public void manifestComplete() { manifest = true; }
    @Override public void sample(int resource, long t, double num, String text, byte kind) {
      assertTrue(manifest, "every resource is declared before any sample");
      samples.add(new Sample(resource, t, num, text, kind));
    }
    @Override public void activity(SourceAdapter.ActivityRecord a) { activities.add(a); }
    @Override public void productMetadata(SourceAdapter.ProductMetadata p) { product = p; }

    SourceAdapter.ResourceDecl decl(String key) {
      return decls.stream().filter(d -> d.key().equals(key)).findFirst().orElseThrow();
    }

    List<Sample> of(String key) {
      final int i = decls.indexOf(decl(key));
      return samples.stream().filter(s -> s.resource == i).toList();
    }

    SourceAdapter.ActivityRecord activity(String key) {
      return activities.stream().filter(a -> a.key().equals(key)).findFirst().orElseThrow();
    }
  }

  private static Collect read(SourceAdapter adapter, String text, String config) throws Exception {
    final var sink = new Collect();
    adapter.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), sink, config);
    return sink;
  }

  private static Collect csv(String text) throws Exception { return read(new GenericCsvAdapter(), text, null); }

  private static Collect json(String text) throws Exception { return read(new GenericJsonAdapter(), text, null); }

  private static String example(String name) throws Exception { return Files.readString(EXAMPLES.resolve(name)); }

  private static String failure(SourceAdapter adapter, String text) {
    return failure(adapter, text, null);
  }

  private static String failure(SourceAdapter adapter, String text, String config) {
    return assertThrows(IllegalArgumentException.class, () -> read(adapter, text, config)).getMessage();
  }

  private static long t(String iso) { return Generic.time(iso); }

  @Test
  void activitiesCsv() throws Exception {
    final var sink = csv(example("synthetic-activities.csv"));
    assertEquals(8, sink.activities.size());
    final var img = sink.activity("img-001");
    assertEquals("Imaging", img.type());
    assertEquals("Europa limb mosaic", img.name());
    assertEquals("Science", img.category());
    assertEquals(t("2031-01-01T09:00:00Z"), img.startMicros());
    assertEquals(t("2031-01-01T09:40:00Z"), img.endMicros());
    // Extra columns are parameters, typed conservatively; blank cells are left out.
    assertEquals("{\"target\":\"Europa\",\"instrument\":\"NAC\",\"exposure_ms\":120,\"data_volume_mbit\":850}", img.parameters());
    final var event = sink.activity("evt-001");
    assertEquals(event.startMicros(), event.endMicros());
    assertEquals("{}", event.metadata(), "an end equal to the start is an instantaneous event, not an unknown end");
  }

  @Test
  void wideResourcesCsv() throws Exception {
    final var sink = csv(example("synthetic-resources.csv"));
    assertEquals(List.of("Battery SOC (%)", "Power draw (W)", "spacecraft_mode", "transmitter_enabled", "NAC temperature (C)"),
        sink.decls.stream().map(SourceAdapter.ResourceDecl::key).toList());
    final var soc = sink.decl("Battery SOC (%)");
    assertEquals("Battery SOC", soc.name());
    assertEquals("%", soc.units());
    assertEquals("float", soc.dataType());
    assertTrue(soc.numeric());
    assertEquals("constant", soc.interpolation(), "held unless the config says linear");
    assertEquals("integer", sink.decl("Power draw (W)").dataType());
    assertEquals("W", sink.decl("Power draw (W)").units());
    final var mode = sink.decl("spacecraft_mode");
    assertFalse(mode.numeric());
    assertNull(mode.units(), "no units are made up from a name");
    assertEquals(List.of("false", "true"), sink.decl("transmitter_enabled").possibleStates());
    assertEquals(145, sink.of("Battery SOC (%)").size());

    // The mode is written only when it changes; blank cells are not samples.
    assertEquals(List.of("IDLE", "IMAGING", "IDLE", "CALIBRATION", "IDLE"),
        sink.of("spacecraft_mode").stream().limit(5).map(Sample::text).toList());
    final var transmitter = sink.of("transmitter_enabled");
    assertEquals("false", transmitter.get(0).text());

    // The temperature has a gap at 11:00 and no samples until 11:30.
    final var temperature = sink.of("NAC temperature (C)");
    final var gap = temperature.stream().filter(s -> s.kind == SourceAdapter.GAP).toList();
    assertEquals(1, gap.size());
    assertEquals(t("2031-01-01T11:00:00Z"), gap.get(0).t);
    final int after = temperature.indexOf(gap.get(0)) + 1;
    assertEquals(t("2031-01-01T11:30:00Z"), temperature.get(after).t);
    assertEquals(SourceAdapter.VALUE, temperature.get(after).kind);
  }

  @Test
  void configDeclaresMetadataAndInterpolation() throws Exception {
    final var sink = read(new GenericCsvAdapter(), example("synthetic-resources.csv"), """
        {"interpolation": "linear",
         "resources": {"spacecraft_mode": {"name": "Spacecraft mode", "category": "Modes"},
                       "Power draw (W)": {"interpolation": "constant", "type": "real"}}}""");
    assertEquals("linear", sink.decl("Battery SOC (%)").interpolation());
    assertEquals("constant", sink.decl("Power draw (W)").interpolation());
    assertEquals("float", sink.decl("Power draw (W)").dataType());
    assertEquals("Spacecraft mode", sink.decl("spacecraft_mode").name());
    assertEquals("Modes", sink.decl("spacecraft_mode").category());
    assertEquals("constant", sink.decl("spacecraft_mode").interpolation(), "states never interpolate");
  }

  @Test
  void combinedJson() throws Exception {
    final var sink = json(example("synthetic-mission-data.json"));
    assertEquals(4, sink.activities.size());
    assertEquals("{\"endUnknown\":true}", sink.activity("opnav-001").metadata(), "\"end\": null: unknown, not instantaneous");
    final var pass = sink.activity("pass-43-001");
    assertEquals("Ground station pass", pass.type());
    assertEquals(t("2031-01-01T11:45:00Z"), pass.startMicros(), "day-of-year times");
    assertEquals("{\"station\":\"DSS-43\",\"elevation_max_deg\":62.5,\"band\":\"X\"}", pass.parameters());
    final var note = sink.activity("note-001");
    assertEquals(note.startMicros(), note.endMicros());
    assertEquals("{}", note.metadata(), "no end and no duration: instantaneous");

    assertEquals(List.of("Onboard data storage", "Downlink lock", "Uplink window open"),
        sink.decls.stream().map(SourceAdapter.ResourceDecl::key).toList());
    final var storage = sink.decl("Onboard data storage");
    assertEquals("Mbit", storage.units());
    assertEquals("linear", storage.interpolation());
    assertEquals("Data", storage.category());
    assertEquals(49, sink.of("Onboard data storage").size());
    assertEquals("LOCKED", sink.of("Downlink lock").get(2).text());
    final var uplink = sink.of("Uplink window open");
    assertEquals("true", uplink.get(1).text());
    assertEquals(SourceAdapter.GAP, uplink.get(3).kind);

    assertEquals("SYNTHETIC ground passes and onboard storage", sink.product.suggestedName());
    assertEquals("2030-12-31T18:00:00Z", sink.product.generatedAt().toString());
  }

  @Test
  void jsonWithOnlyActivitiesOrOnlyResourcesAndNullsAndInferredTypes() throws Exception {
    final var activities = json("""
        {"activities": [{"type": "Turn", "start": "2031-01-01T00:00:00Z", "duration": "PT10M"},
                        {"type": "Turn", "start": "2031-01-01T01:00:00Z", "duration": 90},
                        {"type": "Turn", "start": "2031-01-01T02:00:00Z", "end": null}]}""");
    assertTrue(activities.decls.isEmpty());
    assertEquals(t("2031-01-01T00:10:00Z"), activities.activities.get(0).endMicros());
    assertEquals(t("2031-01-01T01:01:30Z"), activities.activities.get(1).endMicros());
    assertEquals("activities[0]", activities.activities.get(0).key(), "a key of its own when the file has none");
    assertEquals("{\"endUnknown\":true}", activities.activities.get(2).metadata());

    final var resources = json("""
        {"resources": [{"samples": [{"time": "2031-001T00:00:00", "value": 3}, ["2031-001T00:01:00", null]], "name": "Count"},
                       {"name": "Flag", "samples": [["2031-001T00:00:00", true]]}]}""");
    assertTrue(resources.activities.isEmpty());
    assertTrue(resources.decl("Count").numeric(), "a type inferred from the values, wherever the name is");
    assertEquals(SourceAdapter.NULL, resources.of("Count").get(1).kind, "null is a valid null, not zero or a gap");
    assertEquals("boolean", resources.decl("Flag").dataType());
  }

  @Test
  void ravenGenericFiles() throws Exception {
    // Long: Data Timestamp, name, Data Value; one resource per name.
    final var longCsv = csv(example("synthetic-raven-style-resources.csv"));
    assertEquals(List.of("Solar array current", "Heater state"), longCsv.decls.stream().map(SourceAdapter.ResourceDecl::key).toList());
    assertTrue(longCsv.decl("Solar array current").numeric());
    assertEquals(t("2031-001T08:00:00"), longCsv.of("Heater state").get(0).t);

    // Activities with RAVEN's headers, a duration in minutes and parameters with semicolons for commas.
    final var activities = csv("""
        Activity ID,Activity Name,Activity Type,Tstart Assigned,Duration (Min),Activity Parameters,Color
        a1,Scan,OBS,2031-001T10:00:00,15,{"target":"Io";"rate":2},#ff0000
        a2,Slew,TURN,2031-001T11:00:00.500 UTC,,{},
        """);
    final var a1 = activities.activity("a1");
    assertEquals(t("2031-001T10:15:00"), a1.endMicros());
    assertEquals("{\"target\":\"Io\",\"rate\":2}", a1.parameters());
    assertEquals("{\"Color\":\"#ff0000\"}", a1.attributes(), "display columns are attributes, not parameters");
    assertEquals("{\"endUnknown\":true}", activities.activity("a2").metadata());
    assertEquals(t("2031-01-01T11:00:00.5Z"), activities.activity("a2").startMicros());

    // RAVEN's generic JSON: an array of flat records. An explicit null is a null sample; an absent field is no sample.
    final var json = json("""
        [{"Data Timestamp": "2031-001T08:00:00", "Data Value": 10},
         {"Data Timestamp": "2031-001T08:05:00", "Data Value": null},
         {"Data Timestamp": "2031-001T08:07:00"},
         {"Data Timestamp": "2031-001T08:10:00", "Data Value": 20}]""");
    assertEquals("Data Value", json.decls.get(0).key());
    assertEquals(List.of(SourceAdapter.VALUE, SourceAdapter.NULL, SourceAdapter.VALUE),
        json.samples.stream().map(Sample::kind).toList());
    assertEquals(t("2031-001T08:05:00"), json.samples.get(1).t);
    // ...but in an activity field a null is a blank cell: here, an unknown end.
    final var nullEnd = json("""
        [{"Activity Name": "Scan", "Tstart Assigned": "2031-001T10:00:00", "Tend Assigned": null}]""");
    assertEquals("{\"endUnknown\":true}", nullEnd.activities.get(0).metadata());
  }

  @Test
  void spreadsheetCsvQuirks() throws Exception {
    final var sink = csv("﻿id,type,start,end,note\r\n"
        + "\"x,1\",Pass,2031-01-01 00:00:00,2031-01-01T01:00:00+01:00,\"says \"\"hi\"\", then\r\nmore\"\r\n"
        + "\r\n"
        + "007,Pass,2031-01-01T00:00:00.123456789Z,2031-01-01T00:00:01Z,007\r\n");
    assertEquals(List.of("x,1", "007"), sink.activities.stream().map(SourceAdapter.ActivityRecord::key).toList());
    final var first = sink.activities.get(0);
    assertEquals(first.startMicros(), first.endMicros(), "+01:00 is an hour behind UTC");
    assertEquals("{\"note\":\"says \\\"hi\\\", then\\r\\nmore\"}", first.parameters());
    assertEquals("{\"note\":\"007\"}", sink.activities.get(1).parameters(), "leading zeros stay text");
    assertEquals(t("2031-01-01T00:00:00.123456Z"), sink.activities.get(1).startMicros());

    final var tsv = csv("time\tvalue A\n2031-01-01T00:00:00Z\t1\n");
    assertEquals("value A", tsv.decls.get(0).key());
  }

  @Test
  void timesAndDurations() {
    final long t0 = t("2031-01-01T00:00:00Z");
    assertEquals(t0, t("2031-001T00:00:00"));
    assertEquals(t0, t("2031-001/00:00:00"));
    assertEquals(t0, t("2031-001T00:00:00Z"));
    assertEquals(t0, t("2031-01-01T00:00:00"));
    assertEquals(t0, t("2031-01-01T02:00:00+02:00"));
    assertEquals(90_000_000L, Generic.duration("00:01:30"));
    assertEquals(86_400_000_000L + 1_000_000L, Generic.duration("001T00:00:01"));
    assertEquals(600_000_000L, Generic.duration("PT10M"));
    assertEquals(1_500_000L, Generic.duration("1.5"));
    assertThrows(IllegalArgumentException.class, () -> Generic.duration("-PT1M"));
    assertThrows(IllegalArgumentException.class, () -> Generic.duration("soon"));
    assertThrows(IllegalArgumentException.class, () -> t("2031-13-01T00:00:00Z"));
  }

  @Test
  void invalidFilesSayWhereAndWhy() throws Exception {
    final var csv = new GenericCsvAdapter();
    final var invalid = failure(csv, example("synthetic-invalid-activities.csv"));
    assertTrue(invalid.contains("line 3: end 2031-01-01T10:00:00Z is before start 2031-01-01T11:00:00Z"), invalid);
    assertTrue(invalid.contains("line 4: not a time"), invalid);

    assertEquals("the file is empty: no header row", failure(csv, ""));
    assertTrue(failure(csv, "id,type,start\na,b,\"2031").contains("never closed"));
    assertEquals("line 2: 2 fields, but the header has 3", failure(csv, "id,type,start\na,b\n"));
    assertTrue(failure(csv, "id,type,start\na,T,2031-01-01T00:00:00Z\na,T,2031-01-01T00:00:00Z\n")
        .contains("line 3: duplicate id \"a\" (first on line 2)"));
    assertTrue(failure(csv, "type,start,end\nT,,2031-01-01T00:00:00Z\n").contains("line 2: start is blank"));
    final var mixed = failure(csv, "time,power\n2031-01-01T00:00:00Z,1\n2031-01-01T00:01:00Z,high\n");
    assertTrue(mixed.contains("resource \"power\" mixes numbers (first on line 2) with text (first on line 3 (\"high\"))"), mixed);
    final var declared = failure(csv, "time,power\n2031-01-01T00:00:00Z,x\n", "{\"resources\": {\"power\": {\"type\": \"real\"}}}");
    assertTrue(declared.contains("line 2: resource \"power\" is real, but the value is \"x\""), declared);
    final var fractional = failure(csv, "time,count\n2031-01-01T00:00:00Z,2.0\n2031-01-01T00:01:00Z,1.5\n",
        "{\"resources\": {\"count\": {\"type\": \"integer\"}}}");
    assertTrue(fractional.contains("line 3: resource \"count\" is integer, but the value is \"1.5\""), fractional);
    assertFalse(fractional.contains("line 2"), "2.0 is integral");
    assertTrue(failure(csv, "time,a\n,1\n").contains("line 2: time is blank"));

    final var json = new GenericJsonAdapter();
    assertTrue(failure(json, "{\"activities\": [").startsWith("malformed JSON"));
    assertTrue(failure(json, "{\"activities\": [], \"steps\": []}").contains("unsupported top-level field \"steps\""));
    assertTrue(failure(json, "{\"resources\": [{\"name\": \"a\", \"samples\": []}, {\"name\": \"a\", \"samples\": []}]}")
        .contains("resource \"a\" is declared twice"));
    final var conflict = failure(json, "{\"resources\": [{\"name\": \"a\", \"type\": \"real\", \"samples\": [[\"2031-001T00:00:00\", \"x\"]]}]}");
    assertTrue(conflict.contains("resources[0] (\"a\").samples[0]: the resource is real, but the value is \"x\""), conflict);
    assertTrue(failure(json, "{\"activities\": [{\"type\": \"T\"}]}").contains("activities[0]: an activity needs a start"));
    assertEquals("the object has neither activities nor resources", failure(json, "{}"));
    assertEquals("the file is empty", failure(json, ""));
  }

  @Test
  void probesClaimOnlyTheirOwnFiles() throws Exception {
    final var registry = AdapterRegistry.load();
    final Map<String, String> expected = Map.of(
        "synthetic-activities.csv", "generic_csv",
        "synthetic-resources.csv", "generic_csv",
        "synthetic-raven-style-resources.csv", "generic_csv",
        "synthetic-mission-data.json", "generic_json");
    for (final var e : expected.entrySet()) {
      final var head = Files.readAllBytes(EXAMPLES.resolve(e.getKey()));
      assertEquals(e.getValue(), registry.select("auto", head).descriptor().id(), e.getKey());
    }
    final var csv = new GenericCsvAdapter();
    final var json = new GenericJsonAdapter();
    for (final var other : List.of("/predicted-events.pef.json", "/predicted-events-no-header.pef.json", "/seqdev-ban00001.seq.json",
        "/activities.tol.xml", "/activities.csv", "/unknown.txt")) {
      try (final var in = GenericAdaptersTest.class.getResourceAsStream(other)) {
        final var head = in.readNBytes(4096);
        assertFalse(csv.probe(head), other);
        assertFalse(json.probe(head), other);
      }
    }
    for (final var text : List.of("{\"id\": 1, \"activities\": []}", "[{\"id\": 1}]", "{\"simulation_arguments\": {}, \"resources\": []}",
        "just some text", "a,a\n1,2\n")) {
      final var head = text.getBytes(StandardCharsets.UTF_8);
      assertFalse(csv.probe(head) || json.probe(head), text);
    }
    assertTrue(json.probe("[{\"Tstart Assigned\": \"2031-001T00:00:00\"}]".getBytes(StandardCharsets.UTF_8)));
    // Any table is the CSV adapter's, so an unrecognized header says what is missing.
    assertEquals("generic_csv", registry.select("auto", "When,What\nx,y\n".getBytes(StandardCharsets.UTF_8)).descriptor().id());
    assertTrue(failure(csv, "When,What\nx,y\n").startsWith("the header has no start column (activities) or time column (resources)"));
    assertEquals(1, read(csv, "When,What\n2031-01-01T00:00:00Z,Turn\n", "{\"columns\": {\"start\": \"When\", \"type\": \"What\"}}").activities.size());
  }

  /** Keeps the import's error short enough to read. */
  @Test
  void reportsAtMostTenRowProblems() {
    final var rows = new StringBuilder("type,start\n");
    for (int i = 0; i < 25; i++) rows.append("T,never\n");
    final var message = failure(new GenericCsvAdapter(), rows.toString());
    assertEquals(10, message.split("; line").length);
    assertTrue(message.endsWith("and 15 more"), message);
  }
}

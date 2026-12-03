package gov.nasa.ammos.plandev.sources;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AdapterRegistryTest {
  private static final byte[] TOL = "<?xml version=\"1.0\"?>\n<XML_TOL>".getBytes(StandardCharsets.UTF_8);
  private static final byte[] CSV = "# csv-activities\ntype,name,start,end".getBytes(StandardCharsets.UTF_8);
  private static final byte[] TEXT = "just some text".getBytes(StandardCharsets.UTF_8);

  /** Recognizes everything, so it makes any file ambiguous. */
  private static SourceAdapter greedy(String id) {
    return new SourceAdapter() {
      @Override public Descriptor descriptor() { return new Descriptor(id, id, "1", List.of(), List.of(), List.of(), null); }
      @Override public boolean probe(byte[] head) { return true; }
      @Override public void read(InputStream in, Sink sink, String config) {}
    };
  }

  @Test
  void discoversEveryAdapterOnTheClasspath() {
    assertEquals(List.of("csv_activities", "generic_csv", "generic_json", "pef_json", "seq_json", "sim_results_json", "xml_tol"), AdapterRegistry.load().adapters.keySet().stream().sorted().toList());
  }

  @Test
  void rejectsTwoAdaptersWithOneId() {
    final var e = assertThrows(IllegalStateException.class, () -> new AdapterRegistry(List.of(new TolAdapter(), greedy("xml_tol"))));
    assertTrue(e.getMessage().startsWith("Two adapters have id xml_tol"), e.getMessage());
  }

  @Test
  void autoPicksTheOnlyAdapterThatRecognizesTheFile() {
    final var registry = AdapterRegistry.load();
    assertEquals("xml_tol", registry.select("auto", TOL).descriptor().id());
    assertEquals("csv_activities", registry.select("auto", CSV).descriptor().id());
  }

  @Test
  void autoFailsWhenNoneOrSeveralRecognizeTheFile() {
    final var none = assertThrows(IllegalArgumentException.class, () -> AdapterRegistry.load().select("auto", TEXT));
    assertTrue(none.getMessage().startsWith("No installed adapter recognizes this file (installed: "), none.getMessage());
    assertTrue(none.getMessage().contains("xml_tol") && none.getMessage().contains("csv_activities"), none.getMessage());
    final var several = assertThrows(IllegalArgumentException.class,
        () -> new AdapterRegistry(List.of(new TolAdapter(), greedy("any"))).select("auto", TOL));
    assertEquals("Several adapters recognize this file, choose one explicitly: [xml_tol, any]", several.getMessage());
  }

  @Test
  void pefJsonIsSelectedAutomaticallyAndExplicitlyWithOrWithoutItsHeader() throws Exception {
    final var registry = AdapterRegistry.load();
    for (final var resource : List.of("/predicted-events.pef.json", "/predicted-events-no-header.pef.json")) {
      try (final var in = AdapterRegistryTest.class.getResourceAsStream(resource)) {
        final var head = in.readNBytes(4096);
        assertEquals("pef_json", registry.select("auto", head).descriptor().id(), resource);
        assertEquals("pef_json", registry.select("pef_json", head).descriptor().id(), resource);
      }
    }
  }

  @Test
  void seqJsonIsSelectedAutomatically() throws Exception {
    try (final var in = AdapterRegistryTest.class.getResourceAsStream("/seqdev-ban00001.seq.json")) {
      assertEquals("seq_json", AdapterRegistry.load().select("auto", in.readNBytes(4096)).descriptor().id());
    }
  }

  @Test
  void unrelatedJsonIsNotPefJson() {
    final var json = "[{\"id\": 1, \"name\": \"x\"}]".getBytes(StandardCharsets.UTF_8);
    final var registry = AdapterRegistry.load();
    assertTrue(assertThrows(IllegalArgumentException.class, () -> registry.select("auto", json))
        .getMessage().startsWith("No installed adapter recognizes this file"));
    assertEquals("File is not readable by adapter pef_json",
        assertThrows(IllegalArgumentException.class, () -> registry.select("pef_json", json)).getMessage());
  }

  @Test
  void anExplicitIdMustBeInstalledAndRecognizeTheFile() {
    final var registry = AdapterRegistry.load();
    assertEquals("No adapter kml is installed (installed: [xml_tol])",
        assertThrows(IllegalArgumentException.class, () -> new AdapterRegistry(List.of(new TolAdapter())).select("kml", TOL)).getMessage());
    assertEquals("File is not readable by adapter xml_tol",
        assertThrows(IllegalArgumentException.class, () -> registry.select("xml_tol", CSV)).getMessage());
    assertEquals("csv_activities", registry.select("csv_activities", CSV).descriptor().id());
  }
}

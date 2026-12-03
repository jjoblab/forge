package jo.forge.json;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests du parseur/écriteur JSON : aller-retours, rejets stricts.
 */
class JsonTest {

    @Test
    void parseObjectComplete() {
        Object value = Json.parse("""
                {"a": 1, "b": "texte", "c": true, "d": null, "e": [1, 2], "f": {"g": -3}}
                """);
        Map<String, Object> expected = new java.util.HashMap<>();
        expected.put("a", 1L);
        expected.put("b", "texte");
        expected.put("c", true);
        expected.put("d", null);
        expected.put("e", List.of(1L, 2L));
        expected.put("f", Map.of("g", -3L));
        assertEquals(expected, value);
    }

    @Test
    void parseTypesCounts() {
        Object value = Json.parse("{\"entier\": 42, \"negatif\": -7, \"decimal\": 1.5}");
        assertEquals(Map.of("entier", 42L, "negatif", -7L, "decimal", 1.5), value);
    }

    @Test
    void parseAccentsAndEscapings() {
        Object value = Json.parse("{\"nom\": \"échappé \\\"quoted\\\" et \\\\ et é\"}");
        assertEquals("échappé \"quoted\" et \\ et é",
                ((Map<?, ?>) value).get("nom"));
    }

    @Test
    void writeThenReparsRoundTrip() {
        Map<String, Object> root = new java.util.LinkedHashMap<>();
        root.put("liste", List.of("a", "b"));
        root.put("nombre", 12L);
        root.put("booleen", false);
        root.put("vide", Map.of());
        String json = Json.write(root);
        Object relue = Json.parse(json);
        assertEquals(root, relue);
    }

    @Test
    void contenuResiduelRejected() {
        assertThrows(JsonException.class, () -> Json.parse("{\"a\": 1} résidu"));
    }

    @Test
    void stringNoClosedRejected() {
        assertThrows(JsonException.class, () -> Json.parse("{\"a\": \"oups}"));
    }

    @Test
    void escapingUnknownRejected() {
        assertThrows(JsonException.class, () -> Json.parse("{\"a\": \"\\x\"}"));
    }

    @Test
    void depthExcessiveRejected() {
        String deep = "[".repeat(100) + "]".repeat(100);
        assertThrows(JsonException.class, () -> Json.parse(deep));
    }

    @Test
    void virguleTraineeRejected() {
        assertThrows(JsonException.class, () -> Json.parse("[1, 2,]"));
    }
}

package jo.forge.engine.deps;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Suite du comparateur de versions : l'ordre canonique Maven sur les cas connus
 * (qualificatifs, alias, inconnus, nombres longs, séparateurs).
 */
class MavenVersionTest {

    @Test
    void orderCanonicalOfQualificatifs() {
        String[] order = {
                "1.0-alpha", "1.0-beta", "1.0-milestone", "1.0-rc", "1.0-SNAPSHOT",
                "1.0", "1.0-sp", "1.0-xyz", "1.1"
        };
        for (int i = 1; i < order.length; i++) {
            assertTrue(MavenVersion.INSTANCE.compare(order[i - 1], order[i]) < 0,
                    order[i - 1] + " doit précéder " + order[i]);
            assertTrue(MavenVersion.INSTANCE.compare(order[i], order[i - 1]) > 0,
                    "antisymétrie : " + order[i] + " doit suivre " + order[i - 1]);
        }
    }

    @Test
    void aliasAndEquivalences() {
        assertEquals(0, MavenVersion.INSTANCE.compare("1.0.0", "1.0"));
        assertEquals(0, MavenVersion.INSTANCE.compare("1.0.ga", "1.0"));
        assertEquals(0, MavenVersion.INSTANCE.compare("1.0.final", "1.0"));
        assertEquals(0, MavenVersion.INSTANCE.compare("1.0.a", "1.0.alpha"));
        assertEquals(0, MavenVersion.INSTANCE.compare("1.0.b", "1.0.beta"));
        assertEquals(0, MavenVersion.INSTANCE.compare("1.0.m", "1.0.milestone"));
        assertEquals(0, MavenVersion.INSTANCE.compare("1.0.cr", "1.0.rc"));
        assertEquals(0, MavenVersion.INSTANCE.compare("1.0-release", "1.0"));
        assertTrue(MavenVersion.INSTANCE.compare("1.0.1", "1.0") > 0);
        assertTrue(MavenVersion.INSTANCE.compare("2.0.0", "1.9.9") > 0);
        assertTrue(MavenVersion.INSTANCE.compare("1.10", "1.9") > 0,
                "1.10 suit 1.9 (comparaison numérique, pas lexicographique)");
    }

    @Test
    void countDominatedQualifier() {
        assertTrue(MavenVersion.INSTANCE.compare("1.0", "1.0-rc") > 0);
        assertTrue(MavenVersion.INSTANCE.compare("1.1", "1.0-anything") > 0);
    }

    @Test
    void separatorsAndUnknown() {
        assertTrue(MavenVersion.INSTANCE.compare("1.0.0-1", "1.0.0") > 0,
                "un complément numérique est un numéro : 1.0.0-1 suit 1.0.0");
        assertEquals(0, MavenVersion.INSTANCE.compare("1_0", "1.0"));
        assertTrue(MavenVersion.INSTANCE.compare("1.0-abc", "1.0-abd") < 0,
                "inconnus entre eux : ordre lexicographique");
        assertTrue(MavenVersion.INSTANCE.compare("1.0-dev-1", "1.0-dev-2") < 0);
        assertTrue(MavenVersion.INSTANCE.compare("1.0-1", "1.0-2") < 0);
    }

    @Test
    void plusRecent() {
        assertEquals("2.0",
                MavenVersion.plusRecent(java.util.List.of("1.0", "2.0", "1.5")));
        assertEquals("1.0-rc2", MavenVersion.plusRecent(
                java.util.List.of("1.0-rc1", "1.0-rc2")));
        assertNull(MavenVersion.plusRecent(java.util.List.of()));
    }
}

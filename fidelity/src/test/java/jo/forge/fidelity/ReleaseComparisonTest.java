package jo.forge.fidelity;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les tests de la comparaison RELEASE (chantier 7) : la TOLÉRANCE
 * DOCUMENTÉE sur la liste des classes conservées. R8 est déterministe à
 * version égale — la référence Gradle (l'AGP du projet) et Forge (le R8
 * embarqué) ne le sont PAS : l'EFFECTIF est le détecteur (une règle
 * manquante retire des classes ENTIÈRES), la liste exacte ne sert qu'au
 * détail.
 */
class ReleaseComparisonTest {

    /** Des classes gardées NOMMÉES (le motif du manifeste : MainActivity). */
    private static Set<String> classes(String... names) {
        return new TreeSet<>(List.of(names));
    }

    /** Le même effectif, les mêmes nommées : ÉQUIVALENT. */
    @Test
    void sameEffectiveListIsEquivalent() {
        ReleaseComparison.Result result = ReleaseComparison.compare(
                classes("com.exemple.MainActivity", "com.exemple.Modele",
                        "a.a", "a.b"),
                classes("com.exemple.MainActivity", "com.exemple.Modele",
                        "a.a", "a.b"));
        assertEquals(ReleaseComparison.EQUIVALENT, result.verdict());
        assertEquals(4, result.referenceCount());
        assertEquals(4, result.forgeCount());
        assertEquals(4, result.commonCount());
        assertTrue(result.missingNamed().isEmpty(),
                "aucune nommée manquante");
    }

    /**
     * Le cas RÉEL : les obfusquées diffèrent (les deux R8 renomment
     * différemment), l'effectif tient — ÉQUIVALENT, les nommées communes
     * comptées, les obfusquées absentes ne polluent PAS le verdict.
     */
    @Test
    void renamedObfuscatedClassesWithinToleranceStayEquivalent() {
        ReleaseComparison.Result result = ReleaseComparison.compare(
                classes("com.exemple.MainActivity", "com.exemple.Modele",
                        "a.a", "a.b", "a.c", "a.d", "a.e", "a.f", "a.g",
                        "a.h", "a.i", "a.j"),
                classes("com.exemple.MainActivity", "com.exemple.Modele",
                        "b.a", "b.b", "b.c", "b.d", "b.e", "b.f", "b.g",
                        "b.h", "b.i", "b.j"));
        assertEquals(ReleaseComparison.EQUIVALENT, result.verdict(),
                "l'effectif tient (12/12) : les noms obfusqués diffèrent, "
                        + "c'est la tolérance documentée");
        assertEquals(2, result.commonCount(),
                "les nommées (MainActivity, Modele) sont communes");
    }

    /**
     * Une règle manquante : R8 retire une bibliothèque ENTIÈRE côté Forge
     * (l'effectif chute au-delà de la tolérance) — ÉCART, le détecteur
     * principal fonctionne.
     */
    @Test
    void missingConsumerRuleIsAnEcart() {
        Set<String> reference = new TreeSet<>();
        reference.add("com.exemple.MainActivity");
        for (int i = 0; i < 99; i++) {
            reference.add("com.biblio.Classe" + i);
        }
        // Forge n'en garde que 80 : 20 % de perte, hors tolérance.
        Set<String> forge = new TreeSet<>();
        forge.add("com.exemple.MainActivity");
        for (int i = 0; i < 79; i++) {
            forge.add("com.biblio.Classe" + i);
        }
        ReleaseComparison.Result result = ReleaseComparison.compare(
                reference, forge);
        assertEquals(ReleaseComparison.ECART, result.verdict());
        assertEquals(100, result.referenceCount());
        assertEquals(80, result.forgeCount());
        assertTrue(result.missingNamed().size() >= 10,
                "les manquantes sont listées (plafonnées à 10 + …)");
        assertTrue(result.detail().contains("écart relatif"),
                "le détail cite l'écart : " + result.detail());
    }

    /** La frontière EXACTE de la tolérance : 5 % pile reste ÉQUIVALENT. */
    @Test
    void exactlyAtTheToleranceStaysEquivalent() {
        Set<String> reference = new TreeSet<>();
        for (int i = 0; i < 100; i++) {
            reference.add("com.exemple.Classe" + i);
        }
        Set<String> forge = new TreeSet<>();
        for (int i = 0; i < 95; i++) {
            forge.add("com.exemple.Classe" + i);
        }
        ReleaseComparison.Result result = ReleaseComparison.compare(
                reference, forge);
        assertEquals(ReleaseComparison.EQUIVALENT, result.verdict(),
                "5,0 % pile : la tolérance est INCLUSIVE");
    }

    /** La vue JSON porte les effectifs et les nommées manquantes. */
    @Test
    void jsonCarriesTheCounts() {
        ReleaseComparison.Result result = ReleaseComparison.compare(
                classes("com.exemple.A", "com.exemple.B"),
                classes("com.exemple.A"));
        assertEquals(ReleaseComparison.ECART, result.verdict());
        assertEquals(2, result.json().get("classesRéférence"));
        assertEquals(1, result.json().get("classesForge"));
        assertEquals(1, result.json().get("classesCommunes"));
        assertEquals("ÉCART_RELEASE", result.json().get("classement"));
    }
}

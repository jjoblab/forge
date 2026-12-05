package jo.forge.bench;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rapports et comparaison CI du banc : le JSON s'écrit et se RELIT à
 * l'identique (la référence CI dépend de cette symétrie), le Markdown dit
 * l'essentiel, et la tolérance de 20 % alerte sans faux positif.
 */
class ResultatsComparaisonTest {

    @TempDir
    Path temp;

    private static MesureScenario mesure(String projet, CodeScenario code,
                                         boolean succes, long dureeMs) {
        return new MesureScenario(projet, code, succes, dureeMs,
                Map.of("app:compileJava", new MesureScenario.TacheMesuree(
                        succes ? "SUCCEEDED" : "FAILED", dureeMs,
                        Map.of("fichiersRecompiles", 3L))),
                1024, 220, 40, succes ? "" : "erreur de compilation");
    }

    @Test
    void leJsonFaitUnAllerRetourExact() throws IOException {
        MesureScenario.Rapport rapport = new MesureScenario.Rapport(
                "ci-jvm", "2026-12-06", "0.4.8",
                List.of(mesure("multi-modules-java", CodeScenario.S3, true, 1234)));
        Path fichier = temp.resolve("rapport.json");
        Resultats.ecrireJson(rapport, fichier);
        MesureScenario.Rapport relu = Resultats.lireJson(fichier);
        assertEquals(rapport.appareil(), relu.appareil());
        assertEquals(rapport.dateIso(), relu.dateIso());
        assertEquals(rapport.versionMoteur(), relu.versionMoteur());
        assertEquals(1, relu.mesures().size());
        MesureScenario mesureRelue = relu.mesures().get(0);
        assertEquals("multi-modules-java", mesureRelue.projet());
        assertEquals(CodeScenario.S3, mesureRelue.scenario());
        assertTrue(mesureRelue.succes());
        assertEquals(1234, mesureRelue.dureeMs());
        assertEquals(1024, mesureRelue.octetsTelecharges());
        assertEquals(220, mesureRelue.picMoteurMo());
        MesureScenario.TacheMesuree tache =
                mesureRelue.taches().get("app:compileJava");
        assertEquals("SUCCEEDED", tache.etat());
        assertEquals(Map.of("fichiersRecompiles", 3L), tache.compteurs());
    }

    @Test
    void leMarkdownPorteLesMesuresEtLesCompteurs() throws IOException {
        MesureScenario.Rapport rapport = new MesureScenario.Rapport(
                "jvm-banc", "2026-12-06", "0.4.8",
                List.of(mesure("multi-modules-java", CodeScenario.S3, true, 1234)));
        String markdown = Resultats.markdown(rapport);
        assertTrue(markdown.contains("multi-modules-java"), "le projet doit y être");
        assertTrue(markdown.contains("S3"), "le scénario doit y être");
        assertTrue(markdown.contains("1234 ms"), "la durée doit y être");
        assertTrue(markdown.contains("fichiersRecompiles=3"),
                "les compteurs du détail par tâche doivent y être");
        assertFalse(markdown.contains("ÉCHEC"), "une réussite n'est pas un échec");
    }

    @Test
    void laSommeDesCompteursParcourtLesTaches() {
        MesureScenario mesure = new MesureScenario("p", CodeScenario.S3, true, 1,
                Map.of("a:compileJava", new MesureScenario.TacheMesuree(
                                "SUCCEEDED", 1, Map.of("fichiersRecompiles", 3L)),
                        "b:compileKotlin", new MesureScenario.TacheMesuree(
                                "SUCCEEDED", 1, Map.of("fichiersRecompiles", 4L))),
                0, 0, 0, "");
        assertEquals(7, Resultats.sommeCompteur(mesure, "fichiersRecompiles"));
    }

    @Test
    void laComparaisonAlerteAuDelaDeVingtPourCentEtDuPlancher() {
        MesureScenario.Rapport reference = new MesureScenario.Rapport(
                "ci-jvm", "2026-11-01", "0.4.8",
                List.of(mesure("multi-modules-java", CodeScenario.S2, true, 1000)));
        // +50 % ET +500 ms (au-delà du plancher) : régression signalée.
        Comparaison.Verdict lent = Comparaison.comparer(reference,
                List.of(mesure("multi-modules-java", CodeScenario.S2, true, 1500)));
        assertTrue(lent.enEchec());
        assertEquals(1, lent.comparees());
        // +20 % exactement : toléré (le seuil est strictement AU-DELÀ de 20 %).
        Comparaison.Verdict limite = Comparaison.comparer(reference,
                List.of(mesure("multi-modules-java", CodeScenario.S2, true, 1200)));
        assertFalse(limite.enEchec(), "+20 % exactement reste dans la tolérance");
        // Plus rapide : jamais une alerte.
        Comparaison.Verdict rapide = Comparaison.comparer(reference,
                List.of(mesure("multi-modules-java", CodeScenario.S2, true, 400)));
        assertFalse(rapide.enEchec());
        // Absent de la référence : ignoré, pas une régression.
        Comparaison.Verdict inconnu = Comparaison.comparer(reference,
                List.of(mesure("kotlin-hilt", CodeScenario.S4, true, 99999)));
        assertFalse(inconnu.enEchec());
        assertEquals(1, inconnu.ignorees());
    }

    /**
     * Le plancher ABSOLU (constat du 2026-12-05, exécutants partagés de la
     * CI) : un écart relatif énorme sur une durée minuscule (60 ms → 246 ms,
     * mesuré sur le MÊME code d'un run à l'autre) est la variance de la
     * machine, pas une régression — verdict « bruit », le job ne tombe pas.
     */
    @Test
    void unEcartRelatifSurUneDureeMinusculeEstDuBruitPasUneRegression() {
        MesureScenario.Rapport reference = new MesureScenario.Rapport(
                "ci-jvm", "2026-11-01", "0.4.8",
                List.of(mesure("multi-modules-java", CodeScenario.S3, true, 60)));
        Comparaison.Verdict bruit = Comparaison.comparer(reference,
                List.of(mesure("multi-modules-java", CodeScenario.S3, true, 246)));
        assertFalse(bruit.enEchec(),
                "+310 % sur 60 ms = +186 ms absolus, sous le plancher : bruit");
        assertEquals(1, bruit.comparees());
        assertTrue(bruit.lignes().stream().anyMatch(l -> l.contains("bruit")),
                "l'écart se VOIT quand même (verdict bruit) : " + bruit.lignes());
        // Au-delà du plancher en ABSOLU, la régression alerte même petite en
        // relatif : 4 000 ms → 4 500 ms = +12,5 % mais +500 ms — pas de bruit
        // ici (sous la tolérance relative) ; 4 000 → 5 000 ms = +25 % ET
        // +1 000 ms : régression.
        MesureScenario.Rapport grosse = new MesureScenario.Rapport(
                "ci-jvm", "2026-11-01", "0.4.8",
                List.of(mesure("kotlin-hilt", CodeScenario.S4, true, 4000)));
        assertTrue(Comparaison.comparer(grosse, List.of(
                mesure("kotlin-hilt", CodeScenario.S4, true, 5000))).enEchec(),
                "+25 % ET +1 000 ms : régression franche");
        assertFalse(Comparaison.comparer(grosse, List.of(
                mesure("kotlin-hilt", CodeScenario.S4, true, 4500))).enEchec(),
                "+12,5 % reste dans la tolérance relative");
    }
}

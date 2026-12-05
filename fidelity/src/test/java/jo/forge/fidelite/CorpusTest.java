package jo.forge.fidelite;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le lecteur de corpus contre le VRAI corpus du dépôt : le schéma tient, les
 * commits sont épinglés (40 hexadécimaux — jamais HEAD), les catégories sont
 * connues, et un corpus cassé refusé avec sa ligne.
 */
class CorpusTest {

    private static Path corpusDuDepot() throws IOException {
        Path racine = FideliteMain.racineDepot();
        Path corpus = racine.resolve("fidelity/corpus.yml");
        assertTrue(Files.isRegularFile(corpus), "corpus.yml introuvable : " + corpus);
        return corpus;
    }

    @Test
    void leCorpusDuDepotSeLitAvecDesCommitsEpingles() throws IOException {
        List<EntreeCorpus> entrees = Corpus.lire(corpusDuDepot());
        assertTrue(entrees.size() >= 30,
                "la feuille de route exige 30 à 50 projets : " + entrees.size());
        for (EntreeCorpus entree : entrees) {
            assertEquals(40, entree.commit().length(),
                    entree.nom() + " : le commit doit être un SHA-1 complet (figé)");
            assertTrue(entree.commit().matches("[0-9a-f]{40}"),
                    entree.nom() + " : SHA hexadécimal");
            assertTrue(entree.url().startsWith("https://github.com/"),
                    entree.nom() + " : URL GitHub https");
            assertNotNull(entree.nomDepot(), entree.nom() + " : nom de dépôt");
            assertTrue(!entree.module().isBlank(), entree.nom() + " : module défini");
        }
    }

    @Test
    void leCorpusCouvreLesCategoriesExigees() throws IOException {
        List<EntreeCorpus> entrees = Corpus.lire(corpusDuDepot());
        List<String> toutes = entrees.stream().flatMap(e -> e.categories().stream())
                .distinct().toList();
        for (String exigee : List.of("java", "kotlin", "compose", "hilt", "room",
                "multimodule", "dsl-groovy", "dsl-kotlin", "catalogue",
                "plugins-non-supportes")) {
            assertTrue(toutes.contains(exigee),
                    "catégorie exigée absente du corpus : " + exigee);
        }
        assertTrue(entrees.stream().anyMatch(e -> e.est("plugins-non-supportes")),
                "les sondeurs de refus franc sont exigés (safeargs, google-services…)");
    }

    @Test
    void unChampInconnuRefuseAvecSaLigne(@TempDir Path temp) throws IOException {
        Path fichier = temp.resolve("corpus.yml");
        Files.writeString(fichier, """
                corpus:
                  - nom: test
                    url: https://github.com/x/y
                    commit: 0123456789abcdef0123456789abcdef01234567
                    champInconnu: valeur
                """, StandardCharsets.UTF_8);
        IllegalArgumentException refus = assertThrows(IllegalArgumentException.class,
                () -> Corpus.lire(fichier));
        assertTrue(refus.getMessage().contains("corpus.yml:5"),
                "le message cite la ligne : " + refus.getMessage());
    }

    @Test
    void uneEntreeIncompleteRefuse() throws IOException {
        Path fichier = tempFichier("""
                corpus:
                  - nom: incomplet
                    url: https://github.com/x/y
                """);
        assertThrows(IllegalArgumentException.class, () -> Corpus.lire(fichier));
    }

    private Path tempFichier(String contenu) throws IOException {
        Path fichier = Path.of(System.getProperty("java.io.tmpdir"),
                "corpus-test-" + System.nanoTime() + ".yml");
        Files.writeString(fichier, contenu, StandardCharsets.UTF_8);
        return fichier;
    }

    @Test
    void lesEcartsAcceptesSeLisentAvecLeursRaisons() throws IOException {
        Path fichier = tempFichier("""
                # commentaire
                ecarts-acceptes:
                  - axe: contenus
                    motif: "META-INF/kotlin.*"
                    raison: "métadonnées d'outillage, sans effet à l'exécution"
                  - axe: ""
                    motif: ""
                    raison: "règle attrape-tout interdite en production — test"
                """);
        List<Classement.EcartAccepte> regles = Classement.ecartsAcceptes(fichier);
        assertEquals(2, regles.size());
        assertEquals("contenus", regles.get(0).axe());
        assertTrue(regles.get(1).couvre(
                new CompareApk.Ecart("classes", "n'importe quoi")));
    }

    @Test
    void leClassementSuitLaGrilleDeLaFeuilleDeRoute() {
        assertEquals("RÉFÉRENCE_EN_ÉCHEC",
                Classement.classer(false, false, true, List.of(), List.of()));
        assertEquals("NON_PRIS_EN_CHARGE_SIGNALÉ",
                Classement.classer(true, true, false, List.of(), List.of()));
        assertEquals("ÉCHEC",
                Classement.classer(true, false, false, List.of(), List.of()));
        assertEquals("IDENTIQUE",
                Classement.classer(true, false, true, List.of(), List.of()));
        // Un écart sans règle d'acceptation : ÉCART (le bug bloquant).
        CompareApk.Ecart ecart = new CompareApk.Ecart("contenus",
                "entrée absente de Forge : kotlin/metadata");
        assertEquals("ÉCART",
                Classement.classer(true, false, true, List.of(ecart), List.of()));
        // La même avec la règle : ÉQUIVALENT.
        Classement.EcartAccepte accepte = new Classement.EcartAccepte("contenus",
                "kotlin/metadata", "outillage");
        assertEquals("ÉQUIVALENT",
                Classement.classer(true, false, true, List.of(ecart),
                        List.of(accepte)));
        // L'axe de la règle ne couvre pas : reste ÉCART.
        Classement.EcartAccepte autreAxe = new Classement.EcartAccepte("classes",
                "kotlin/metadata", "mauvais axe");
        assertEquals("ÉCART",
                Classement.classer(true, false, true, List.of(ecart),
                        List.of(autreAxe)));
    }
}

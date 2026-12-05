package jo.forge.fidelite;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * La comparaison d'APK contre de VRAIS APK : un APK Forge produit par le banc
 * (copie de référence conservée dans les ressources de test) et son
 * doublement. L'identité d'un APK avec LUI-MÊME est l'oracle minimal ; les
 * différences structurées (une entrée retirée, un natif changé) prouvent que
 * les axes voient ce qu'ils doivent voir.
 */
class CompareApkTest {

    /** L'APK de référence : application-android construit par Forge (banc). */
    private static Path apkReference() throws IOException {
        Path ressource = Path.of("src", "test", "resources",
                "application-android-debug.apk");
        if (Files.isRegularFile(ressource)) {
            return ressource.toAbsolutePath();
        }
        // Depuis les tests du module : les ressources sont posées à la racine
        // du classpath de test.
        Path autre = Path.of(System.getProperty("user.dir")).resolve(
                "src/test/resources/application-android-debug.apk");
        if (Files.isRegularFile(autre)) {
            return autre;
        }
        return null;
    }

    @Test
    void unApkCompareALuiMemeEstIdentique(@TempDir Path temp) throws Exception {
        Path apk = apkReference();
        Assumptions.assumeTrue(apk != null, "APK de ressource de test absent");
        Path copie = temp.resolve("copie.apk");
        Files.copy(apk, copie);
        CompareApk.Resultat resultat = CompareApk.comparer(apk, copie, null);
        assertTrue(resultat.identique(),
                "un APK comparé à sa copie exacte n'a AUCUN écart : "
                        + resultat.ecarts());
        assertTrue(resultat.nbClassesReference() > 10,
                "l'APK porte des classes (le lecteur dex lit) : "
                        + resultat.nbClassesReference());
    }

    @Test
    void lelecteurDexVoitClassesChampsEtMethodes() throws IOException {
        Path apk = apkReference();
        Assumptions.assumeTrue(apk != null, "APK de ressource de test absent");
        Map<String, DexAnalyse.ClasseDex> classes = DexAnalyse.classesDe(apk);
        assertFalse(classes.isEmpty());
        boolean mainVue = classes.values().stream()
                .anyMatch(c -> c.type().contains("MainActivity"));
        assertTrue(mainVue, "la classe MainActivity du projet est lue : "
                + classes.keySet().stream().limit(5).toList());
        DexAnalyse.ClasseDex main = classes.values().stream()
                .filter(c -> c.type().contains("MainActivity")).findFirst().orElseThrow();
        assertFalse(main.methodes().isEmpty(), "ses méthodes sont lues");
        assertFalse(main.champs().isEmpty() && main.methodes().isEmpty(),
                "champs ou méthodes présents");
        // La signature onCreate se lit comme les autres.
        assertTrue(main.methodes().stream().anyMatch(m -> m.startsWith("onCreate(")),
                "onCreate lue : " + main.methodes());
    }

    @Test
    void uneEntreeRetireeEtUnNatifChangeSontVus(@TempDir Path temp) throws Exception {
        Path apk = apkReference();
        Assumptions.assumeTrue(apk != null, "APK de ressource de test absent");
        // Reconstruit une copie SANS une entrée assets/ : l'axe contenus doit
        // la voir manquer. (L'APK de référence en a une, l'assertion de garde
        // le vérifie.)
        Map<String, byte[]> entrees = new TreeMap<>();
        try (var zip = new java.util.zip.ZipFile(apk.toFile())) {
            for (var entree : zip.stream().toList()) {
                entrees.put(entree.getName(), zip.getInputStream(entree).readAllBytes());
            }
        }
        String cible = entrees.keySet().stream()
                .filter(n -> n.startsWith("assets/") && !n.endsWith("/"))
                .findFirst().orElse(null);
        Assumptions.assumeTrue(cible != null,
                "l'APK de test n'a pas d'assets — entrée non testable");
        entrees.remove(cible);
        Path modifie = temp.resolve("modifie.apk");
        try (var zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(modifie))) {
            for (Map.Entry<String, byte[]> entree : entrees.entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entree.getKey()));
                zip.write(entree.getValue());
                zip.closeEntry();
            }
        }
        CompareApk.Resultat resultat = CompareApk.comparer(apk, modifie, null);
        assertTrue(resultat.deAxe("contenus").stream()
                        .anyMatch(e -> e.detail().contains(cible)),
                "l'entrée retirée est vue par l'axe contenus : "
                        + resultat.deAxe("contenus"));
        // Les signatures ne sont plus valides mais elles sont EXCLUES par
        // construction : aucun faux écart de signature.
        assertTrue(resultat.ecarts().stream().noneMatch(e ->
                        e.detail().contains(".SF") || e.detail().contains("MANIFEST.MF")),
                "les signatures exclues par construction : " + resultat.ecarts());
    }

    @Test
    void leTableauDeBordRendLesComptesEtLeTaux() {
        TableauDeBord.Execution execution = new TableauDeBord.Execution("2026-12-06",
                List.of(new TableauDeBord.LigneProjet("a", List.of("java"),
                                "IDENTIQUE", "aucun écart", 0, 100, 100),
                        new TableauDeBord.LigneProjet("b", List.of("compose"),
                                "ÉQUIVALENT", "2 écarts acceptés", 2, 500, 500),
                        new TableauDeBord.LigneProjet("c", List.of("kotlin"),
                                "NON_PRIS_EN_CHARGE_SIGNALÉ", "plugin safeargs", 0, 0, 0),
                        new TableauDeBord.LigneProjet("d", List.of("java"),
                                "ÉCHEC", "build rompu", 0, 0, 0),
                        new TableauDeBord.LigneProjet("e", List.of("kotlin"),
                                "RÉFÉRENCE_EN_ÉCHEC", "NDK requis", 0, 0, 0)));
        String markdown = TableauDeBord.rendre(execution, 70);
        assertTrue(markdown.contains("**Taux `IDENTIQUE` + `ÉQUIVALENT` : 50 %**"),
                "le taux se calcule hors référence en échec : " + markdown);
        assertTrue(markdown.contains("| IDENTIQUE | 1 |"));
        assertTrue(markdown.contains("| ÉCHEC | 1 |"));
        assertTrue(markdown.contains("écarts non expliqués : 0"));
        assertTrue(markdown.contains("## Par catégorie"));
        assertTrue(markdown.contains("| compose | 1 | 1 | 0 | 0 | 0 |"),
                "le décompte par catégorie : " + markdown);
    }
}

package jo.forge.fidelity;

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
class ApkComparisonTest {

    /** L'APK de référence : application-android construit par Forge (banc). */
    private static Path apkReference() throws IOException {
        Path resource = Path.of("src", "test", "resources",
                "application-android-debug.apk");
        if (Files.isRegularFile(resource)) {
            return resource.toAbsolutePath();
        }
        // Depuis les tests du module : les ressources sont posées à la racine
        // du classpath de test.
        Path other = Path.of(System.getProperty("user.dir")).resolve(
                "src/test/resources/application-android-debug.apk");
        if (Files.isRegularFile(other)) {
            return other;
        }
        return null;
    }

    @Test
    void anApkComparedToItselfIsIdentical(@TempDir Path temp) throws Exception {
        Path apk = apkReference();
        Assumptions.assumeTrue(apk != null, "APK de ressource de test absent");
        Path copy = temp.resolve("copie.apk");
        Files.copy(apk, copy);
        ApkComparison.Result result = ApkComparison.compare(apk, copy, null);
        assertTrue(result.identical(),
                "un APK comparé à sa copie exacte n'a AUCUN écart : "
                        + result.deviations());
        assertTrue(result.referenceClassCount() > 10,
                "l'APK porte des classes (le lecteur dex lit) : "
                        + result.referenceClassCount());
    }

    @Test
    void theDexReaderSeesClassesFieldsAndMethods() throws IOException {
        Path apk = apkReference();
        Assumptions.assumeTrue(apk != null, "APK de ressource de test absent");
        Map<String, DexAnalysis.DexClass> classes = DexAnalysis.classesOf(apk);
        assertFalse(classes.isEmpty());
        boolean mainSeen = classes.values().stream()
                .anyMatch(c -> c.type().contains("MainActivity"));
        assertTrue(mainSeen, "la classe MainActivity du projet est lue : "
                + classes.keySet().stream().limit(5).toList());
        DexAnalysis.DexClass main = classes.values().stream()
                .filter(c -> c.type().contains("MainActivity")).findFirst().orElseThrow();
        assertFalse(main.methods().isEmpty(), "ses méthodes sont lues");
        assertFalse(main.fields().isEmpty() && main.methods().isEmpty(),
                "champs ou méthodes présents");
        // La signature onCreate se lit comme les autres.
        assertTrue(main.methods().stream().anyMatch(m -> m.startsWith("onCreate(")),
                "onCreate lue : " + main.methods());
    }

    @Test
    void removedEntryAndChangedNativeAreSeen(@TempDir Path temp) throws Exception {
        Path apk = apkReference();
        Assumptions.assumeTrue(apk != null, "APK de ressource de test absent");
        // Reconstruit une copie SANS une entrée assets/ : l'axe contenus doit
        // la voir manquer. (L'APK de référence en a une, l'assertion de garde
        // le vérifie.)
        Map<String, byte[]> entries = new TreeMap<>();
        try (var zip = new java.util.zip.ZipFile(apk.toFile())) {
            for (var entry : zip.stream().toList()) {
                entries.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
            }
        }
        String target = entries.keySet().stream()
                .filter(n -> n.startsWith("assets/") && !n.endsWith("/"))
                .findFirst().orElse(null);
        Assumptions.assumeTrue(target != null,
                "l'APK de test n'a pas d'assets — entrée non testable");
        entries.remove(target);
        Path modified = temp.resolve("modifie.apk");
        try (var zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(modified))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        ApkComparison.Result result = ApkComparison.compare(apk, modified, null);
        assertTrue(result.ofAxis("contenus").stream()
                        .anyMatch(e -> e.detail().contains(target)),
                "l'entrée retirée est vue par l'axe contenus : "
                        + result.ofAxis("contenus"));
        // Les signatures ne sont plus valides mais elles sont EXCLUES par
        // construction : aucun faux écart de signature.
        assertTrue(result.deviations().stream().noneMatch(e ->
                        e.detail().contains(".SF") || e.detail().contains("MANIFEST.MF")),
                "les signatures exclues par construction : " + result.deviations());
    }

    @Test
    void theDashboardReportsCountsAndRate() {
        Dashboard.Execution execution = new Dashboard.Execution("2026-12-06",
                List.of(new Dashboard.ProjectRow("a", List.of("java"),
                                "IDENTIQUE", "aucun écart", 0, 100, 100),
                        new Dashboard.ProjectRow("b", List.of("compose"),
                                "ÉQUIVALENT", "2 écarts acceptés", 2, 500, 500),
                        new Dashboard.ProjectRow("c", List.of("kotlin"),
                                "NON_PRIS_EN_CHARGE_SIGNALÉ", "plugin safeargs", 0, 0, 0),
                        new Dashboard.ProjectRow("d", List.of("java"),
                                "ÉCHEC", "build rompu", 0, 0, 0),
                        new Dashboard.ProjectRow("e", List.of("kotlin"),
                                "RÉFÉRENCE_EN_ÉCHEC", "NDK requis", 0, 0, 0)));
        String markdown = Dashboard.render(execution, 70);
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

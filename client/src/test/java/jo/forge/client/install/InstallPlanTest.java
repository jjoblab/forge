package jo.forge.client.install;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le plan d'installation (chantier 9, étape 1) : les verdicts sur des index
 * RÉELS (le format du moteur), les replis honnêtes (absent, illisible, format
 * étranger) et la frontière dex/structure.
 */
class InstallPlanTest {

    @TempDir
    Path temporary;

    @Test
    void firstInstallWithoutSnapshotIsFull() throws IOException {
        Path current = index(Map.of(
                "classes.dex", entry("d", "sha-1"),
                "res/layout/main.xml", entry("b", "sha-2")));
        InstallPlan.Plan plan = InstallPlan.of(temporary.resolve("absent.index"),
                current);
        assertEquals(InstallPlan.Kind.FULL, plan.kind(),
                "sans instantané : réinstallation complète, jamais un verdict déduit");
        assertEquals(0, plan.changedEntries());
    }

    @Test
    void identicalIndexesAreUpToDate() throws IOException {
        Map<String, String[]> entries = new LinkedHashMap<>();
        entries.put("classes.dex", new String[]{"d", "sha-1"});
        entries.put("classes2.dex", new String[]{"d", "sha-2"});
        entries.put("res/layout/main.xml", new String[]{"b", "sha-3"});
        InstallPlan.Plan plan = InstallPlan.of(index(entries), index(entries));
        assertEquals(InstallPlan.Kind.UP_TO_DATE, plan.kind(),
                "rien n'a changé : l'application installée EST le build courant");
        assertEquals(0, plan.changedEntries());
        assertEquals(3, plan.totalEntries());
    }

    @Test
    void changedDexOnlyIsTheFastPath() throws IOException {
        Map<String, String[]> installed = new LinkedHashMap<>();
        installed.put("classes.dex", new String[]{"d", "sha-1"});
        installed.put("classes2.dex", new String[]{"d", "sha-2"});
        installed.put("classes3.dex", new String[]{"d", "sha-3-vieux"});
        installed.put("res/layout/main.xml", new String[]{"b", "sha-4"});
        Map<String, String[]> current = new LinkedHashMap<>(installed);
        current.put("classes3.dex", new String[]{"d", "sha-3-neuf"});
        InstallPlan.Plan plan = InstallPlan.of(index(installed), index(current));
        assertEquals(InstallPlan.Kind.DEX_ONLY, plan.kind(),
                "un dex changé, le reste intact : la voie rapide");
        assertEquals(1, plan.changedEntries());
        assertEquals(java.util.List.of("classes3.dex"), plan.changedDex(),
                "le dex changé est nommé");
    }

    @Test
    void changedResourceIsStructural() throws IOException {
        Map<String, String[]> installed = new LinkedHashMap<>();
        installed.put("classes.dex", new String[]{"d", "sha-1"});
        installed.put("res/layout/main.xml", new String[]{"b", "sha-2-vieux"});
        Map<String, String[]> current = new LinkedHashMap<>();
        current.put("classes.dex", new String[]{"d", "sha-1"});
        current.put("res/layout/main.xml", new String[]{"b", "sha-2-neuf"});
        InstallPlan.Plan plan = InstallPlan.of(index(installed), index(current));
        assertEquals(InstallPlan.Kind.FULL, plan.kind(),
                "une ressource changée : réinstallation complète");
    }

    @Test
    void addedOrRemovedEntryIsStructural() throws IOException {
        Map<String, String[]> installed = new LinkedHashMap<>();
        installed.put("classes.dex", new String[]{"d", "sha-1"});
        installed.put("classes2.dex", new String[]{"d", "sha-2"});
        Map<String, String[]> current = new LinkedHashMap<>();
        current.put("classes.dex", new String[]{"d", "sha-1"});
        current.put("classes2.dex", new String[]{"d", "sha-2"});
        current.put("classes3.dex", new String[]{"d", "sha-3"});
        assertEquals(InstallPlan.Kind.FULL,
                InstallPlan.of(index(installed), index(current)).kind(),
                "un dex EN PLUS (multidex qui grandit) : structurel");
        assertEquals(InstallPlan.Kind.FULL,
                InstallPlan.of(index(current), index(installed)).kind(),
                "un dex EN MOINS : structurel aussi");
    }

    @Test
    void unreadableSnapshotFallsBackToFull() throws IOException {
        Path broken = temporary.resolve("installed.apk.index");
        Files.write(broken, "{ ceci n'est pas du json".getBytes(
                StandardCharsets.UTF_8));
        Path current = index(Map.of("classes.dex", entry("d", "sha-1")));
        assertEquals(InstallPlan.Kind.FULL,
                InstallPlan.of(broken, current).kind(),
                "un instantané illisible vaut complet, jamais un mensonge");
    }

    @Test
    void foreignFormatIsFull() throws IOException {
        Map<String, String[]> entries = Map.of("classes.dex",
                new String[]{"d", "sha-1"});
        Path foreign = temporary.resolve("vieux.index");
        Files.write(foreign, "{\"format\":0,\"entries\":{}}".getBytes(
                StandardCharsets.UTF_8));
        assertEquals(InstallPlan.Kind.FULL,
                InstallPlan.of(foreign, index(entries)).kind(),
                "un format d'index d'un autre âge : complet");
        assertTrue(InstallPlan.of(temporary.resolve("absent"),
                temporary.resolve("absent-aussi")).kind()
                == InstallPlan.Kind.FULL,
                "les deux absents : complet");
    }

    // ---- L'index au format du moteur (ApkEntryIndex côté moteur) -------------

    /** Le compteur des index écrits (des noms UNIQUES dans le temporaire). */
    private static final java.util.concurrent.atomic.AtomicInteger COUNT =
            new java.util.concurrent.atomic.AtomicInteger();

    private static String[] entry(String group, String sha) {
        return new String[]{group, sha};
    }

    private Path index(Map<String, String[]> entries) throws IOException {
        StringBuilder json = new StringBuilder("{\"format\":1,");
        json.append("\"apkBase\":\"base-sha\",\"entries\":{");
        boolean first = true;
        for (Map.Entry<String, String[]> entry : entries.entrySet()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('"').append(entry.getKey()).append("\":{")
                    .append("\"g\":\"").append(entry.getValue()[0]).append("\",")
                    .append("\"sha\":\"").append(entry.getValue()[1]).append("\",")
                    .append("\"m\":8,\"crc\":1,\"size\":2,\"csize\":1,\"off\":0")
                    .append('}');
        }
        json.append("}}");
        Path file = temporary.resolve("index-" + COUNT.incrementAndGet()
                + ".json");
        Files.write(file, json.toString().getBytes(StandardCharsets.UTF_8));
        return file;
    }
}

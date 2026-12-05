package jo.forge.engine.pipeline.android;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les ressources Java embarquées dans l'APK (constat C4 du rapport d'analyse) :
 * ce qui vit DANS les jars — META-INF/services (ServiceLoader !), .properties… —
 * et dans les répertoires de ressources du module. Règles d'AGP : signatures
 * exclues, services FUSIONNÉS, pickFirst ailleurs, l'APK de base reste maître
 * de ses noms.
 */
class JavaResourcesTest {

    @TempDir
    Path temporary;

    /** Fabrique un jar : entrées chemin → contenu. */
    private Path jar(Map<String, byte[]> entries) throws IOException {
        Path file = Files.createTempFile(temporary, "lib", ".jar");
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(file))) {
            for (Map.Entry<String, byte[]> entered : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entered.getKey()));
                zip.write(entered.getValue());
                zip.closeEntry();
            }
        }
        return file;
    }

    private static byte[] text(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    /** Le service typique : kotlinx-coroutines-android et son Dispatchers.Main. */
    @Test
    void serviceLoaderFilesArePackagedAndMerged() throws IOException {
        Path coroutines = jar(Map.of(
                "META-INF/services/kotlinx.coroutines.CoroutineDispatcher",
                text("kotlinx.coroutines.android.AndroidDispatcherFactory")));
        Path autre = jar(Map.of(
                "META-INF/services/kotlinx.coroutines.CoroutineDispatcher",
                text("une.autre.Usine")));
        TreeMap<String, byte[]> merged = JavaResources.merge(List.of(),
                List.of(coroutines, autre));

        byte[] service = merged.get("META-INF/services/kotlinx.coroutines.CoroutineDispatcher");
        assertEquals("kotlinx.coroutines.android.AndroidDispatcherFactory\n"
                        + "une.autre.Usine",
                new String(service, StandardCharsets.UTF_8),
                "META-INF/services FUSIONNE : un service par ligne (règle AGP) — "
                        + "le « Module with the Main dispatcher is missing » de "
                        + "coroutines-android disparaît");
    }

    /** Les exclusions d'AGP : classes dexées, signatures et manifestes de jar. */
    @Test
    void signaturesAndClassesAreExcluded() throws IOException {
        java.util.Map<String, byte[]> entrees = new java.util.LinkedHashMap<>();
        entrees.put("demo/Lib.class", new byte[] {1, 2, 3});
        entrees.put("module-info.class", new byte[] {4});
        entrees.put("META-INF/MANIFEST.MF", text("Manifest-Version: 1.0"));
        entrees.put("META-INF/BIBLIOTHE.SF", text("signature"));
        entrees.put("META-INF/BIBLIOTHE.RSA", new byte[] {9});
        entrees.put("META-INF/INDEX.LIST", text("index"));
        entrees.put("META-INF/services/demo.Service", text("demo.Impl"));
        entrees.put("un/fichier.properties", text("cle=valeur"));
        Path bibliotheque = jar(entrees);

        TreeMap<String, byte[]> merged = JavaResources.merge(List.of(),
                List.of(bibliotheque));
        assertFalse(merged.containsKey("demo/Lib.class"),
                "les classes sont dexées, jamais embarquées deux fois");
        assertFalse(merged.containsKey("module-info.class"),
                "module-info.class est une classe");
        assertFalse(merged.containsKey("META-INF/MANIFEST.MF"),
                "le manifeste du jar n'a pas sa place dans l'APK");
        assertFalse(merged.containsKey("META-INF/BIBLIOTHE.SF"),
                "les signatures de jar sont exclues");
        assertFalse(merged.containsKey("META-INF/BIBLIOTHE.RSA"),
                "les blocs RSA sont exclus");
        assertFalse(merged.containsKey("META-INF/INDEX.LIST"),
                "l'index de jar est exclu");
        assertTrue(merged.containsKey("META-INF/services/demo.Service"),
                "les services passent");
        assertTrue(merged.containsKey("un/fichier.properties"),
                "les ressources passent");
    }

    /** Doublon hors services : pickFirst — le premier jar gagne (règle AGP). */
    @Test
    void duplicateOutsideServicesPicksFirst() throws IOException {
        Path premier = jar(Map.of("un/partage.properties", text("premier")));
        Path second = jar(Map.of("un/partage.properties", text("second")));
        TreeMap<String, byte[]> merged = JavaResources.merge(List.of(),
                List.of(premier, second));
        assertEquals("premier",
                new String(merged.get("un/partage.properties"),
                        StandardCharsets.UTF_8),
                "pickFirst : le premier gagne, jamais d'écrasement silencieux");
    }

    /** Les répertoires de ressources du module passent, avant les jars. */
    @Test
    void moduleResourceDirsComeFirst() throws IOException {
        Path resources = temporary.resolve("src/main/resources");
        Files.createDirectories(resources.resolve("config"));
        Files.writeString(resources.resolve("config/app.properties"), "module");
        Path bibliotheque = jar(Map.of("config/app.properties", text("jar")));

        TreeMap<String, byte[]> merged = JavaResources.merge(List.of(resources),
                List.of(bibliotheque));
        assertEquals("module",
                new String(merged.get("config/app.properties"),
                        StandardCharsets.UTF_8),
                "les ressources du MODULE ombragent celles des bibliothèques "
                        + "(le même ordre que le dex)");
    }

    /** L'APK de base (aapt2) reste maître : ses noms ne sont pas écrasés. */
    @Test
    void baseApkEntriesWinOverJavaResources() throws IOException {
        TreeMap<String, byte[]> javaResources = new TreeMap<>();
        javaResources.put("resources.arsc", text("java"));
        javaResources.put("meta/propriété.txt", text("java"));
        TreeMap<String, byte[]> base = new TreeMap<>();
        base.put("resources.arsc", text("aapt2"));

        TreeMap<String, byte[]> kept = JavaResources.withoutBase(javaResources, base);
        assertNull(kept.get("resources.arsc"),
                "le nom de l'APK de base n'est JAMAIS écrasé");
        assertEquals("java", new String(kept.get("meta/propriété.txt"),
                StandardCharsets.UTF_8),
                "les autres noms passent");
    }
}

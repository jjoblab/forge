package jo.forge.engine.deps;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de l'explosion d'AAR dans le cache de résolution (v0.2.15, prérequis
 * Compose) : parties servies (classes, libs, res, assets, manifeste,
 * métadonnées), explosion atomique réutilisable, garde zip-slip, jar vide
 * pour un AAR sans classes, borne minCompileSdk.
 */
class ExplodedAarTest {

    @TempDir
    Path temporary;

    /** Fabrique un AAR : entrées chemin → contenu (les répertoires implicites). */
    private byte[] aar(java.util.Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (java.util.Map.Entry<String, byte[]> entered : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entered.getKey()));
                zip.write(entered.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] jarEmpty() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.finish();
        }
        return bytes.toByteArray();
    }

    @Test
    void partiesServedAndMarker() throws Exception {
        Path aar = temporary.resolve("lib-1.0.aar");
        Files.write(aar, aar(java.util.Map.of(
                "classes.jar", jarEmpty(),
                "libs/imbrique.jar", jarEmpty(),
                "AndroidManifest.xml", ("<manifest package=\"demo.lib\">\n"
                        + "  <uses-sdk android:minSdkVersion=\"21\"/>\n"
                        + "</manifest>").getBytes(),
                "res/values/values.xml", "<resources/>".getBytes(),
                "META-INF/com/android/build/gradle/aar-metadata.properties",
                        "aarFormatVersion=1.0\nminCompileSdk=31\n".getBytes(),
                "proguard.txt", "-keep class **".getBytes())));
        Path target = temporary.resolve("exploded");

        ExplodedAar exploded = ExplodedAar.explode(aar, target);

        assertTrue(Files.isRegularFile(target.resolve(".forge-exploded")),
                "le marqueur est posé (en dernier) — l'explosion est complète");
        assertEquals(target.resolve("classes.jar"), exploded.classesJar(),
                "le jar de classes est l'entrée de classpath");
        assertEquals(List.of(target.resolve("libs").resolve("imbrique.jar")),
                exploded.jarsLibraries(), "les libs/*.jar sont servis, triés");
        assertEquals(Optional.of(target.resolve("res")), exploded.resDir());
        assertEquals(Optional.empty(), exploded.assetsDir(),
                "pas d'assets dans ce fixture");
        assertEquals(Optional.of("demo.lib"), exploded.packageOfManifest(),
                "le paquet du manifeste devient un --extra-packages");
        assertEquals(OptionalInt.of(31), exploded.minCompileSdk(),
                "la borne minCompileSdk est lue des métadonnées AAR");
        // Chantier 7 : le proguard.txt CONSOMMATEUR est extrait (format v3
        // de l'explosion) — les règles R8 des AAR rejoignent la minification.
        assertTrue(Files.exists(target.resolve("proguard.txt")),
                "les règles consommateurs sont extraites (chantier 7)");

        // Ré-explosion : le marqueur court-circuite (le répertoire est réutilisé).
        ExplodedAar relue = ExplodedAar.explode(aar, target);
        assertEquals(Optional.of("demo.lib"), relue.packageOfManifest());
    }

    /**
     * Constat C3 : le marqueur porte le FORMAT d'explosion et l'EMPREINTE de
     * l'AAR — un AAR remplacé (même chemin, autre contenu) force la
     * re-explosion, un marqueur de l'ancien format (« ok ») aussi.
     */
    @Test
    void staleMarkerForcesReExplosion() throws Exception {
        Path aar = temporary.resolve("lib-1.0.aar");
        Files.write(aar, aar(java.util.Map.of(
                "classes.jar", jarEmpty(),
                "AndroidManifest.xml",
                "<manifest package=\"demo.lib\"/>".getBytes())));
        Path target = temporary.resolve("exploded");

        ExplodedAar first = ExplodedAar.explode(aar, target);
        assertEquals(Optional.of("demo.lib"), first.packageOfManifest());

        // Le marqueur porte format et empreinte (C3) — le format est la
        // CONSTANTE du moteur (v4 depuis le chantier 8 : le R.txt y est
        // extrait), jamais un nombre recopié qui vieillirait mal.
        String marker = Files.readString(target.resolve(".forge-exploded"));
        assertTrue(marker.startsWith(
                        "format=" + ExplodedAar.FORMAT_EXPLOSION + "\nsha256="),
                "le marqueur porte le format et l'empreinte : " + marker);

        // L'AAR est REMPLACÉ (même chemin, autre contenu) : la ré-explosion
        // se refait — l'explosion périmée n'est plus réutilisée en silence.
        Files.write(aar, aar(java.util.Map.of(
                "classes.jar", jarEmpty(),
                "AndroidManifest.xml",
                "<manifest package=\"demo.remplacé\"/>".getBytes())));
        ExplodedAar second = ExplodedAar.explode(aar, target);
        assertEquals(Optional.of("demo.remplacé"), second.packageOfManifest(),
                "un AAR de contenu différent re-explose");

        // Marqueur de l'ANCIEN format (« ok », sans empreinte) : re-explosion.
        Files.writeString(target.resolve(".forge-exploded"), "ok");
        ExplodedAar third = ExplodedAar.explode(aar, target);
        assertEquals(Optional.of("demo.remplacé"), third.packageOfManifest(),
                "un marqueur d'avant C3 force la re-explosion — et le nouveau "
                        + "marqueur reprend sa place");
        assertTrue(Files.readString(target.resolve(".forge-exploded"))
                        .startsWith("format=" + ExplodedAar.FORMAT_EXPLOSION),
                "le marqueur re-écrit porte le format");
    }

    @Test
    void aarWithoutClassesReceivesJarValid() throws Exception {
        Path aar = temporary.resolve("vide-1.0.aar");
        Files.write(aar, aar(java.util.Map.of(
                "AndroidManifest.xml",
                "<manifest package=\"demo.vide\"/>".getBytes())));
        ExplodedAar exploded = ExplodedAar.explode(aar, temporary.resolve("explosé"));
        assertEquals(22, Files.size(exploded.classesJar()),
                "un AAR sans classes.jar reçoit un zip vide VALIDE (22 octets) — "
                        + "d8 comme le classpath d'ART exigent un fichier zip réel");
    }

    @Test
    void explosionsConcurrentOfSameAarAllValables() throws Exception {
        // Régression v0.2.16 (rapport appareil v0.2.15) : le provisoire était
        // nommé par java.lang.ProcessHandle.current().pid() — CONSTANT dans un
        // processus donné, donc DEUX explosions concurrentes de la même
        // coordonnée (tâches resolveDependencies de modules frères parallèles)
        // partageaient LE MÊME répertoire provisoire, s'écrasaient dessus, et
        // la perdante du renommage détruisait l'œuvre du gagnant. Le
        // provisoire est désormais UNIQUE PAR APPEL (createTempDirectory) et
        // la perdante réutilise le résultat complet du gagnant.
        byte[] archive = aar(java.util.Map.of(
                "classes.jar", jarEmpty(),
                "AndroidManifest.xml", "<manifest package=\"demo.lib\"/>"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "res/values/ids.xml", "<resources/>"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        Path aarFile = temporary.resolve("demo.aar");
        Files.write(aarFile, archive);
        Path target = temporary.resolve("demo-exploded");

        java.util.concurrent.ExecutorService threads =
                java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Future<ExplodedAar>> results = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) {
                results.add(threads.submit(() -> ExplodedAar.explode(aarFile, target)));
            }
            for (java.util.concurrent.Future<ExplodedAar> result : results) {
                ExplodedAar exploded = result.get(30, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(target.resolve("classes.jar"), exploded.classesJar(),
                        "chaque explosion concurrente sert le même classes.jar final");
                assertEquals(Optional.of("demo.lib"), exploded.packageOfManifest());
            }
        } finally {
            threads.shutdownNow();
        }
        // Le répertoire final est complet et AUCUN provisoire ne survit à la course.
        assertTrue(Files.isRegularFile(target.resolve(".forge-exploded")),
                "le marqueur d'explosion complète est posé");
        assertTrue(Files.isRegularFile(target.resolve("AndroidManifest.xml")));
        assertTrue(Files.isDirectory(target.resolve("res/values")));
        try (var walk = Files.list(temporary)) {
            assertTrue(walk.filter(p -> p.getFileName().toString()
                                    .startsWith("demo-exploded.part-"))
                            .findAny().isEmpty(),
                    "aucun provisoire .part- ne doit survivre à la course");
        }
    }

    @Test
    void guardZipSlip() throws Exception {
        Path aar = temporary.resolve("malveillant-1.0.aar");
        Files.write(aar, aar(java.util.Map.of(
                "classes.jar", jarEmpty(),
                "../évasion.txt", "hors de la cible".getBytes())));
        IOException refused = assertThrows(IOException.class,
                () -> ExplodedAar.explode(aar, temporary.resolve("cible")),
                "une entrée qui sort du répertoire d'explosion est rejetée nommément");
        assertTrue(refused.getMessage().contains("évasion"),
                "le message nomme l'entrée fautive : " + refused.getMessage());
        assertTrue(!Files.exists(temporary.resolve("évasion.txt")),
                "rien n'est écrit hors de la cible");
    }
}

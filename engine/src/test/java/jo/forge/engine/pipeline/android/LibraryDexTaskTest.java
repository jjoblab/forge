package jo.forge.engine.pipeline.android;

import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du dexage PAR BIBLIOTHÈQUE (décision D-16) : seaux à hash de contenu scellés
 * par sentinelle, reprise après mort brutale (un seau partiel est RE-dexé, les autres
 * repris tels quels), fusion en {@code classes*.dex} vérifiée (en-tête dex), et
 * réutilisation intégrale au deuxième passage (plus AUCUN re-dexage). Depuis la
 * D-19 : la VOIE FINALE (minApi ≥ 26) assemble par COPIE, module d'abord, et se
 * vérifie sur les classes DÉFINIES.
 *
 * <p>Le contexte du constat : la mort par signal 9 de la v0.2.21 au dexage monolithique
 * d'une fermeture Compose — chaque seau terminé doit SURVIVRE à une mort brutale, le
 * build suivant ne re-dexe que ce qui manque ; puis le constat v0.2.22 : la FUSION
 * restait le goulot (104 s) et la fenêtre de tir du tueur de processus.</p>
 */
class LibraryDexTaskTest {

    @TempDir
    Path tmp;

    /** Contexte minimal (journal muet, annulation jamais posée). */
    private static final class Context implements TaskContext {
        @Override
        public Path projectRoot() {
            return null;
        }

        @Override
        public TaskLogger logger() {
            return new TaskLogger() {
                @Override
                public void debug(String message) {
                }

                @Override
                public void info(String message) {
                }

                @Override
                public void warn(String message) {
                }

                @Override
                public void error(String message) {
                }
            };
        }

        @Override
        public CancellationFlag cancellation() {
            return new CancellationFlag();
        }
    }

    /** Compile des sources en .class puis les emballe en jar déterministe. */
    private Path jarOf(String name, Map<String, String> sources) throws IOException {
        Path classes = tmp.resolve("classes-" + name);
        Files.createDirectories(classes);
        List<String> arguments = new ArrayList<>(List.of("-d", classes.toString()));
        for (Map.Entry<String, String> source : sources.entrySet()) {
            Path file = tmp.resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            arguments.add(file.toString());
        }
        javax.tools.JavaCompiler compiler =
                javax.tools.ToolProvider.getSystemJavaCompiler();
        int code = compiler.run(null, new ByteArrayOutputStream(),
                new ByteArrayOutputStream(), arguments.toArray(new String[0]));
        assertEquals(0, code, "javac doit réussir : " + sources.keySet());
        Path jar = tmp.resolve(name + ".jar");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(jar))) {
            List<Path> files = new ArrayList<>();
            try (var walk = Files.walk(classes)) {
                walk.filter(Files::isRegularFile).forEach(files::add);
            }
            files.sort(Path::compareTo);
            for (Path file : files) {
                java.util.zip.ZipEntry entered = new java.util.zip.ZipEntry(
                        classes.relativize(file).toString().replace('\\', '/'));
                entered.setTime(315532800000L);
                zip.putNextEntry(entered);
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
        return jar;
    }

    /** Les .dex par classe d'un seau (parcours récursif). */
    private static List<Path> dexOfBucket(Path bucket) throws IOException {
        List<Path> files = new ArrayList<>();
        try (var walk = Files.walk(bucket)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".dex"))
                    .forEach(files::add);
        }
        return files;
    }

    @Test
    void bucketsResumedAfterDiedBrutaleAndMergeValid() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Context context = new Context();

        Path jarA = jarOf("bibli-a", Map.of(
                "A.java", "public class A { public static int un() { return 1; } }"));
        Path jarB = jarOf("bibli-b", Map.of(
                "B.java", "public class B { public static int deux() { return 2; } }",
                "C.java", "public class C {}"));

        // minApi 21 : voie INTERMÉDIAIRE de D-16 (sous 26, le désucrage exige la
        // fusion par lots — la voie finale D-19 a ses tests dédiés plus bas).
        LibraryDexTask dexer = new LibraryDexTask(tmp.resolve("cache"), 21);
        Path bucketA = dexer.bucketOf(jarA, androidJar, context);
        Path bucketB = dexer.bucketOf(jarB, androidJar, context);
        assertEquals(1, dexOfBucket(bucketA).size(), "une classe dans A");
        assertEquals(2, dexOfBucket(bucketB).size(), "deux classes dans B");
        assertTrue(Files.isRegularFile(bucketA.resolve(".bucket-complete")),
                "seau A scellé");
        assertTrue(Files.isRegularFile(bucketB.resolve(".bucket-complete")),
                "seau B scellé");

        // MORT BRUTALE simulée sur B : le seau partiel (sentinelle retirée, un
        // .dex amputé) doit être RE-dexé intégralement ; A reste tel quel.
        long timestampA = dexOfBucket(bucketA).get(0).toFile().lastModified();
        Files.deleteIfExists(bucketB.resolve(".bucket-complete"));
        Files.deleteIfExists(dexOfBucket(bucketB).get(0));
        Path bucketB2 = dexer.bucketOf(jarB, androidJar, context);
        assertEquals(bucketB, bucketB2, "même clé de contenu, même seau");
        assertEquals(2, dexOfBucket(bucketB2).size(), "B entièrement re-dexé");
        assertTrue(Files.isRegularFile(bucketB2.resolve(".bucket-complete")));
        assertEquals(timestampA, dexOfBucket(bucketA).get(0).toFile().lastModified(),
                "A n'a pas été re-dexé — le seau survit à la mort brutale");

        // Fusion : un classes.dex d'en-tête valide (magic « dex\n »).
        Path exited = tmp.resolve("dex");
        dexer.merge(List.of(bucketA, bucketB2), exited, androidJar, context);
        Path classesDex = exited.resolve("classes.dex");
        assertTrue(Files.isRegularFile(classesDex), "classes.dex produit");
        byte[] inHead = new byte[4];
        try (var entered = Files.newInputStream(classesDex)) {
            assertEquals(4, entered.read(inHead));
        }
        assertEquals('d', inHead[0], "magic dex");
        assertEquals('e', inHead[1]);
        assertEquals('x', inHead[2]);
        assertEquals('\n', inHead[3]);

        // Deuxième passage : les seaux sont repris SANS re-dexage (l'empreinte du
        // contenu n'a pas changé) et la fusion re-produit le dex.
        Path bucketA3 = dexer.bucketOf(jarA, androidJar, context);
        assertEquals(bucketA, bucketA3);
        assertEquals(timestampA, dexOfBucket(bucketA3).get(0).toFile().lastModified(),
                "reprise immédiate — zéro re-dexage au deuxième passage");
    }

    @Test
    void mergeMultidexPerBatchesProductSeveralClassesDex() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");

        // Deux jars d'un paquet chacun : la fusion par lots garde le multidex
        // natif (minSdk 21+) — ici un seul lot (peu de classes), un classes.dex.
        Path jarA = jarOf("multi-a", Map.of(
                "A.java", "package p.a; public class A {}"));
        Path jarB = jarOf("multi-b", Map.of(
                "B.java", "package p.b; public class B {}"));
        Context context = new Context();
        LibraryDexTask dexer = new LibraryDexTask(tmp.resolve("cache"), 21);
        List<Path> buckets = List.of(dexer.bucketOf(jarA, androidJar, context),
                dexer.bucketOf(jarB, androidJar, context));
        Path exited = tmp.resolve("dex");
        dexer.merge(buckets, exited, androidJar, context);
        try (DirectoryStream<Path> walk =
                     Files.newDirectoryStream(exited, "classes*.dex")) {
            List<Path> products = new ArrayList<>();
            walk.forEach(products::add);
            assertFalse(products.isEmpty(), "au moins un classes*.dex");
        }
        // Sous minSdk 21 : un SEUL lot (multidex légendaire interdit) — le même
        // seaux doit fusionner en un classes.dex unique.
        LibraryDexTask dexerLow = new LibraryDexTask(
                tmp.resolve("cache-bas"), 19);
        List<Path> bucketsLow = List.of(dexerLow.bucketOf(jarA, androidJar, context),
                dexerLow.bucketOf(jarB, androidJar, context));
        Path exitedLow = tmp.resolve("dex-bas");
        dexerLow.merge(bucketsLow, exitedLow, androidJar, context);
        try (DirectoryStream<Path> walk =
                     Files.newDirectoryStream(exitedLow, "classes*.dex")) {
            List<Path> products = new ArrayList<>();
            walk.forEach(products::add);
            assertEquals(1, products.size(), "un seul classes.dex sous minSdk 21");
        }
    }

    @Test
    void wayFinalAssemblePerCopyWithModuleFirst() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Context context = new Context();

        Path jarModule = jarOf("module-app", Map.of(
                "Main.java", "package p.app; public class Main {}"));
        Path jarLib = jarOf("bibli-externe", Map.of(
                "Outil.java", "package p.lib; public class Outil {}",
                "Aide.java", "package p.lib; public class Aide {}"));

        // minApi 28 : voie FINALE (D-19) — seaux en dex INDEXÉS à la racine, un
        // classes.dex par bibliothèque (d8 découpe seul au-delà de 64 k réf.),
        // scellés et vérifiés sur les classes DÉFINIES.
        LibraryDexTask dexer = new LibraryDexTask(tmp.resolve("cache-final"), 28);
        Path bucketModule = dexer.bucketOf(jarModule, androidJar, context);
        Path bucketLib = dexer.bucketOf(jarLib, androidJar, context);
        assertTrue(Files.isRegularFile(bucketModule.resolve("classes.dex")),
                "seau final : classes.dex indexé à la racine");
        assertTrue(Files.isRegularFile(bucketLib.resolve("classes.dex")),
                "les deux classes de la bibliothèque tiennent dans UN dex final");
        assertTrue(Files.isRegularFile(bucketModule.resolve(".bucket-complete")));
        assertTrue(DexDefinedClasses.read(bucketLib.resolve("classes.dex"))
                        .containsAll(List.of("Lp/lib/Outil;", "Lp/lib/Aide;")),
                "les classes DÉFINIES couvrent le jar entier");

        // Assemblage PAR COPIE : le module D'ABORD (classes.dex — ses classes
        // ombragent celles des bibliothèques à l'exécution), la bibliothèque en
        // classes2.dex. Les octets des seaux sont recopiés TELS QUELS.
        Path exited = tmp.resolve("dex-final");
        dexer.merge(List.of(bucketModule, bucketLib), exited, androidJar, context);
        Path classesDex = exited.resolve("classes.dex");
        Path classes2Dex = exited.resolve("classes2.dex");
        assertTrue(Files.isRegularFile(classesDex), "classes.dex = module");
        assertTrue(Files.isRegularFile(classes2Dex), "classes2.dex = bibliothèque");
        assertEquals(-1L, Files.mismatch(bucketModule.resolve("classes.dex"), classesDex),
                "classes.dex = copie EXACTE du seau du module (aucune fusion d8)");
        assertEquals(-1L, Files.mismatch(bucketLib.resolve("classes.dex"), classes2Dex),
                "classes2.dex = copie EXACTE du seau de la bibliothèque");
        assertTrue(DexDefinedClasses.read(classesDex).contains("Lp/app/Main;"));
        assertTrue(DexDefinedClasses.read(classes2Dex).contains("Lp/lib/Outil;"));

        // MORT BRUTALE simulée sur la bibliothèque (sentinelle amputée + dex
        // supprimé) : son seau est RE-dexé, le seau du module est repris TEL QUEL.
        long before = Files.getLastModifiedTime(
                bucketModule.resolve("classes.dex")).toMillis();
        Files.deleteIfExists(bucketLib.resolve(".bucket-complete"));
        Files.deleteIfExists(bucketLib.resolve("classes.dex"));
        Path bucketLib2 = dexer.bucketOf(jarLib, androidJar, context);
        assertEquals(bucketLib, bucketLib2, "même clé de contenu, même seau");
        assertTrue(Files.isRegularFile(bucketLib2.resolve("classes.dex")),
                "bibliothèque entièrement re-dexée");
        assertEquals(before, Files.getLastModifiedTime(
                        bucketModule.resolve("classes.dex")).toMillis(),
                "le seau du module survit à la mort brutale — zéro re-dexage");

        // Ré-assemblage : reprise immédiate de TOUS les seaux, sorties identiques.
        Path exited2 = tmp.resolve("dex-final-2");
        dexer.merge(List.of(bucketModule, bucketLib2), exited2, androidJar, context);
        assertEquals(-1L, Files.mismatch(exited.resolve("classes.dex"),
                exited2.resolve("classes.dex")), "assemblage déterministe");
        assertEquals(-1L, Files.mismatch(exited.resolve("classes2.dex"),
                exited2.resolve("classes2.dex")), "assemblage déterministe");
    }

    @Test
    void under26MergeIntermediateReste() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Context context = new Context();

        // minApi 21 : la voie de D-16 est INCHANGÉE sous 26 — un .dex PAR CLASSE
        // dans l'arborescence des paquets, fusion d8 par lots à la fin.
        Path jarA = jarOf("inter-a", Map.of(
                "A.java", "package q.a; public class A {}"));
        LibraryDexTask dexer = new LibraryDexTask(tmp.resolve("cache-inter"), 21);
        Path bucket = dexer.bucketOf(jarA, androidJar, context);
        assertTrue(Files.isRegularFile(bucket.resolve("q/a/A.dex")),
                "mode intermédiaire conservé sous 26 : un .dex par classe");
        assertFalse(Files.isRegularFile(bucket.resolve("classes.dex")),
                "pas de dex final sous 26");
        Path exited = tmp.resolve("dex-inter");
        dexer.merge(List.of(bucket), exited, androidJar, context);
        assertTrue(Files.isRegularFile(exited.resolve("classes.dex")),
                "la fusion par lots produit toujours le classes.dex");
    }

    @Test
    void wayFinalTolerantAtJarEmpty() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Context context = new Context();

        // Zip vide VALIDE (22 octets) — le cas réel d'un AAR sans classes.jar
        // (AarExplodé en produit un) : d8 ne produit RIEN, le seau se scelle
        // sans erreur et l'assemblage le SAUTE sans casser le build.
        Path empty = tmp.resolve("vide.jar");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(empty))) {
            // Aucune entrée : zip vide valide.
        }
        LibraryDexTask dexer = new LibraryDexTask(tmp.resolve("cache-vide"), 28);
        Path bucketEmpty = dexer.bucketOf(empty, androidJar, context);
        assertTrue(Files.isRegularFile(bucketEmpty.resolve(".bucket-complete")),
                "un jar vide se scelle sans erreur (aucune classe attendue)");
        Path jarFull = jarOf("plein", Map.of(
                "P.java", "package p; public class P {}"));
        Path bucketFull = dexer.bucketOf(jarFull, androidJar, context);
        Path exited = tmp.resolve("dex-vide");
        dexer.merge(List.of(bucketFull, bucketEmpty), exited, androidJar, context);
        assertTrue(Files.isRegularFile(exited.resolve("classes.dex")),
                "le seau vide est sauté, le seau plein embarqué");
        try (DirectoryStream<Path> walk =
                     Files.newDirectoryStream(exited, "classes*.dex")) {
            List<Path> products = new ArrayList<>();
            walk.forEach(products::add);
            assertEquals(1, products.size(), "un seul classes.dex : le seau vide n'y est pas");
        }
    }
}

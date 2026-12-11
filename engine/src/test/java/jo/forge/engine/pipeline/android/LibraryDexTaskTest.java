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

    // ------------------------------------------------------------------
    // D-20 : les LOTS de bibliothèques — une invocation d8 par groupe,
    // la bibliothèque de référence analysée une fois par lot (constat
    // appareil du 2026-12-10 : ~73 s FIXES par invocation sur ART).
    // ------------------------------------------------------------------

    /** Un fichier d'une taille donnée (le contenu ne compte pas pour lotsDe). */
    private Path fileOf(String name, long taille) throws IOException {
        Path file = tmp.resolve(name);
        try (java.io.RandomAccessFile opened =
                     new java.io.RandomAccessFile(file.toFile(), "rw")) {
            opened.setLength(taille);
        }
        return file;
    }

    @Test
    void lotsDéterministesBornésEtStables() throws IOException {
        // Bornes : neuf jars de 2 Mo → trois lots de 8 Mo (le plafond), pas un
        // monolithe de 18 Mo — l'esprit de D-16 garde la frontière de mémoire.
        List<Path> petits = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            petits.add(fileOf("petit-" + i + ".jar", 2L * 1024 * 1024));
        }
        List<List<Path>> lots = LibraryDexTask.lotsDe(petits);
        assertEquals(3, lots.size(), "2 Mo × 9 → trois lots de 8 Mo");
        for (List<Path> lot : lots) {
            long octets = 0;
            for (Path jar : lot) {
                octets += Files.size(jar);
            }
            assertTrue(octets <= LibraryDexTask.CAP_LOT_OCTETS,
                    "chaque lot respecte le plafond (" + octets + " octets)");
        }
        // Un jar plus GROS que le plafond a son lot à lui — jamais monolithe.
        List<List<Path>> gros = LibraryDexTask.lotsDe(List.of(
                fileOf("gros.jar", 3 * LibraryDexTask.CAP_LOT_OCTETS),
                fileOf("petit-a.jar", 1024)));
        assertEquals(2, gros.size(), "le gros jar vit seul dans son lot");

        // Déterminisme : l'ordre d'entrée ne compte pas (tri par nom, taille).
        java.util.Collections.shuffle(petits, new java.util.Random(42));
        List<List<Path>> mélangés = LibraryDexTask.lotsDe(petits);
        assertEquals(lots, mélangés, "le même ensemble donne les mêmes lots");

        // Stabilité : ajouter un jar l'insère à SA place de tri (jamais un
        // re-groupage au hasard) — le lot d'accueil l'absorbe s'il a de la
        // place, le débordement ne déplace que les lots en aval du point
        // d'insertion, jamais ceux d'avant. L'ensemble reste DÉTERMINISTE.
        List<Path> avecNouveau = new ArrayList<>(petits);
        avecNouveau.add(fileOf("0-nouveau.jar", 1024));
        java.util.Collections.shuffle(avecNouveau, new java.util.Random(7));
        List<List<Path>> aprèsAjout = LibraryDexTask.lotsDe(avecNouveau);
        List<Path> ordreInverse = new ArrayList<>(avecNouveau);
        java.util.Collections.reverse(ordreInverse);
        List<List<Path>> aprèsAjout2 = LibraryDexTask.lotsDe(ordreInverse);
        assertEquals(aprèsAjout, aprèsAjout2,
                "le même ensemble donne les mêmes lots, quel que soit l'ordre d'entrée");
        assertEquals("0-nouveau.jar",
                aprèsAjout.get(0).get(0).getFileName().toString(),
                "le nouveau jar tombe à sa place de tri (en tête, par son nom)");
    }

    @Test
    void wayFinalLotOfDexeUneInvocationEtReprend() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Context context = new Context();

        // Trois bibliothèques d'un lot : UNE invocation d8, un seau, TOUTES
        // les classes des trois membres définies dans ses dex.
        Path jarA = jarOf("lot-a", Map.of(
                "A.java", "public class A { public static int un() { return 1; } }"));
        Path jarB = jarOf("lot-b", Map.of(
                "B.java", "public class B { public static int deux() { return 2; } }",
                "C.java", "public class C {}"));
        Path jarC = jarOf("lot-c", Map.of(
                "D.java", "package p; public class D {}"));
        LibraryDexTask dexer = new LibraryDexTask(tmp.resolve("cache-lot"), 28);
        LibraryDexTask.SeauDexe seau = dexer.lotOfDetaille(
                List.of(jarA, jarB, jarC), androidJar, context);
        assertTrue(seau.reconstruit(), "premier passage : le lot se dex");
        assertTrue(Files.isRegularFile(seau.seau().resolve(".bucket-complete")),
                "le seau de lot se scelle");
        java.util.Set<String> defined = new java.util.HashSet<>();
        for (Path dex : LibraryDexTask.dexFiniauxOfBucket(seau.seau())) {
            defined.addAll(DexDefinedClasses.read(dex));
        }
        for (String attendue : List.of("LA;", "LB;", "LC;", "Lp/D;")) {
            assertTrue(defined.contains(attendue),
                    "la classe " + attendue + " est définie dans le lot : " + defined);
        }

        // Deuxième passage : reprise immédiate, ZÉRO re-dexage — et la clé ne
        // dépend pas de l'ORDRE des membres (empreintes triées).
        LibraryDexTask.SeauDexe repris = dexer.lotOfDetaille(
                List.of(jarC, jarA, jarB), androidJar, context);
        assertFalse(repris.reconstruit(), "reprise immédiate du lot complet");
        assertEquals(seau.seau(), repris.seau(),
                "l'ordre des membres ne change pas la clé du lot");

        // Un membre CHANGE (une classe de plus) : SON lot seul se re-dexe,
        // la clé suit les empreintes des membres.
        Path jarB2 = jarOf("lot-b-v2", Map.of(
                "B.java", "public class B { public static int deux() { return 2; } }",
                "C.java", "public class C {}",
                "E.java", "public class E {}"));
        LibraryDexTask.SeauDexe reDexé = dexer.lotOfDetaille(
                List.of(jarA, jarB2, jarC), androidJar, context);
        assertTrue(reDexé.reconstruit(), "un membre change → le lot se re-dexe");
        assertTrue(reDexé.seau().getFileName().toString().startsWith("lot-"),
                "le seau de lot vit sous son préfixe");
    }

    @Test
    void lotIntermédiaireSous26VérifieChaqueClasse() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Context context = new Context();

        // La voie intermédiaire (minApi 21, désucrage à la fusion) groupe
        // AUSSI : un .dex par classe de l'UNION des membres, vérifiés tous.
        Path jarA = jarOf("inter-a", Map.of(
                "A.java", "public class A { public static int un() { return 1; } }"));
        Path jarB = jarOf("inter-b", Map.of(
                "B.java", "public class B {}"));
        LibraryDexTask dexer = new LibraryDexTask(
                tmp.resolve("cache-inter-lot"), 21, "univers-test");
        LibraryDexTask.SeauDexe seau = dexer.lotOfDetaille(
                List.of(jarA, jarB), androidJar, context);
        assertTrue(seau.reconstruit());
        assertTrue(Files.isRegularFile(seau.seau().resolve("A.dex")),
                "la classe A vit au chemin par classe de d8");
        assertTrue(Files.isRegularFile(seau.seau().resolve("B.dex")),
                "la classe B vit au chemin par classe de d8");
        assertTrue(Files.isRegularFile(seau.seau().resolve(".bucket-complete")),
                "le seau de lot intermédiaire se scelle");
        // La fusion des seaux de lot reste celle de D-16 (les .dex par classe
        // se regroupent en lots de fusion) : le lot n'y change rien.
        Path exited = tmp.resolve("dex-inter-lot");
        dexer.merge(List.of(seau.seau()), exited, androidJar, context);
        assertTrue(Files.isRegularFile(exited.resolve("classes.dex")),
                "la fusion par lots produit toujours le classes.dex");
    }

    @Test
    void synthèseDuLotParCopieQuandLesSeauxMembresExistent() throws IOException {
        Path androidJar = jo.forge.engine.testutil.AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar requis (la CI l'installe)");
        Context context = new Context();

        // LE constat du banc CI du 2026-12-11 (échauffement de kotlin-hilt :
        // app:dexBuilderDebug tombé sur NoSuchFileException — la synthèse
        // copiait dans un répertoire de lot absent) : quand les seaux PAR JAR
        // des membres EXISTENT déjà (un cache restauré d'une version
        // précédente, ou des seaux rapportés par le distant), le lot se
        // SYNTHÉTISE par copie, SANS d8 — et le répertoire doit être créé
        // AVANT d'y copier.
        Path jarA = jarOf("symb-a", Map.of(
                "A.java", "public class A { public static int un() { return 1; } }"));
        Path jarB = jarOf("symb-b", Map.of(
                "B.java", "public class B {}"));
        // 1. Les seaux PAR JAR d'abord (comme un cache de la version
        //    précédente les aurait laissés — le distant n'est pas consulté).
        LibraryDexTask dexerParJar = new LibraryDexTask(tmp.resolve("cache-symb"), 28);
        dexerParJar.bucketOf(jarA, androidJar, context);
        dexerParJar.bucketOf(jarB, androidJar, context);

        // 2. Le MÊME cache, un lot des deux jars, un distant RÉEL mais
        //    inatteignable (port fermé : toute demande vaut échec franc —
        //    ici les seaux membres existent, la synthèse ne le consulte pas).
        String avant = System.getProperty("forge.cacheDistant");
        System.setProperty("forge.cacheDistant", "http://127.0.0.1:1/absent");
        try {
            jo.forge.engine.deps.RemoteDerivedCache distant =
                    jo.forge.engine.deps.RemoteDerivedCache.of(true, false);
            LibraryDexTask dexer = new LibraryDexTask(
                    tmp.resolve("cache-symb"), 28, "", distant);
            LibraryDexTask.SeauDexe seau = dexer.lotOfDetaille(
                    List.of(jarA, jarB), androidJar, context);
            // La synthèse a réussi : le lot est COMPLET sans d8 local —
            // c'était le crash (NoSuchFileException) avant le correctif.
            assertFalse(seau.reconstruit(),
                    "un lot synthétisé de seaux existants ne se dex pas localement");
            assertTrue(Files.isRegularFile(seau.seau().resolve(".bucket-complete")),
                    "le seau de lot synthétisé se scelle");
            assertTrue(Files.isRegularFile(seau.seau().resolve("classes.dex")),
                    "les dex des membres y sont copiés renumérotés");
            java.util.Set<String> defined = new java.util.HashSet<>();
            for (Path dex : LibraryDexTask.dexFiniauxOfBucket(seau.seau())) {
                defined.addAll(DexDefinedClasses.read(dex));
            }
            assertTrue(defined.containsAll(List.of("LA;", "LB;")),
                    "toutes les classes des membres sont définies : " + defined);

            // 3. Un membre SANS seau local et un distant muet : la synthèse
            //    s'abandonne, le lot se dex LOCALEMENT — repli franc.
            Path jarC = jarOf("symb-c", Map.of(
                    "C.java", "public class C {}"));
            LibraryDexTask.SeauDexe local = dexer.lotOfDetaille(
                    List.of(jarA, jarC), androidJar, context);
            assertTrue(local.reconstruit(),
                    "un membre manquant au distant : le lot se dex localement");
            assertTrue(Files.isRegularFile(local.seau().resolve(".bucket-complete")),
                    "le seau du lot dexé localement se scelle");
        } finally {
            if (avant == null) {
                System.clearProperty("forge.cacheDistant");
            } else {
                System.setProperty("forge.cacheDistant", avant);
            }
        }
    }
}

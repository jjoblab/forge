package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le contrat du TRAVAILLEUR CHAUD (chantier 1 de la feuille de route) : un
 * processus persistant qui compile, garde ses caches entre les builds, se
 * relance après une mort, et NE CONTAMINE JAMAIS deux builds de classpaths
 * différents.
 *
 * <p>Les tests lancent le VRAI travailleur : un processus {@code java} séparé,
 * même classpath que le moteur (celui de l'exécuteur de test), canal privé
 * sur ses flux standards — exactement la mécanique de l'appareil, où le
 * lancement passe par {@code app_process} (le code de lancement seul diffère,
 * la sonde ART décide).</p>
 *
 * <p>Critères d'acceptation du chantier, côté tests :</p>
 * <ul>
 *   <li>le travailleur tué en pleine requête donne une reprise transparente,
 *       et le build réussit ;</li>
 *   <li>deux builds successifs avec des classpaths différents ne se
 *       contaminent pas (le cache ne sert QUE les jars immuables, l'empreinte
 *       vérifiée) ;</li>
 *   <li>l'échappatoire {@code forge.worker=off} revient au passage
 *       interne sans casser rien.</li>
 * </ul>
 */
class CompilerWorkerTest {

    /** Le puits des diagnostics collectés (les assertions les lisent). */
    private final List<Diagnostic> diagnostics = new ArrayList<>();

    /**
     * La bibliothèque de plate-forme du test : le passage interne (comme sur
     * l'appareil) exige une source de {@code java.lang} — android.jar, le
     * VRAI de la machine de test (SDK, CI) ou du bac à sable.
     */
    private Path plateforme;

    @BeforeEach
    void before() throws IOException {
        CompilerWorker.reset();
        diagnostics.clear();
        plateforme = AndroidTestTools.androidJar();
        Assumptions.assumeTrue(plateforme != null,
                "android.jar indisponible — le test du travailleur exige une"
                        + " bibliothèque de plate-forme");
    }

    @AfterEach
    void after() {
        // Jamais d'orphelin : le travailleur d'un test ne survit pas au test.
        CompilerWorker.reset();
    }

    /**
     * La compilation passe par le travailleur : succès, classes écrites, et
     * le MÊME processus sert la compilation suivante (c'est le sens de
     * « persistant » — pas une VM relancée par build).
     */
    @Test
    void compilesThroughTheWorkerAndStaysAlive(@TempDir Path temp) throws Exception {
        Path sources = writeSources(temp.resolve("src"), 3);
        Path outputs = temp.resolve("sortie");
        EcjCompiler.CompileResult result = HeadlessCompiler.compiler(
                List.copyOf(listeJava(sources)), List.of(plateforme),
                outputs, 17, diagnostics::add, Texts.FRENCH,
                List.of(), null);
        assertTrue(result.success(),
                "la première compilation réussit : " + result.consoleLines());
        assertTrue(Files.isRegularFile(outputs.resolve("exemple/A0.class"))
                        && Files.isRegularFile(outputs.resolve("exemple/A2.class")),
                "les classes sont écrites");
        Process first = CompilerWorker.liveProcess();
        assertTrue(first != null && first.isAlive(),
                "le travailleur vit après la compilation (persistant)");
        assertTrue(diagnostics.stream().anyMatch(d ->
                        d.message().contains("travailleur chaud")),
                "la ligne d'INFO du travailleur chaud se dit une fois : "
                        + diagnostics);

        // La deuxième compilation sur le MÊME travailleur (le cache y gagne).
        Path autres = writeSources(temp.resolve("src2"), 2);
        EcjCompiler.CompileResult deuxieme = HeadlessCompiler.compiler(
                List.copyOf(listeJava(autres)), List.of(plateforme),
                temp.resolve("sortie2"), 17, diagnostics::add, Texts.FRENCH,
                List.of(), null);
        assertTrue(deuxieme.success(),
                "la deuxième compilation réussit : "
                        + deuxieme.consoleLines());
        Process second = CompilerWorker.liveProcess();
        assertTrue(second == first && second.isAlive(),
                "le MÊME travailleur sert la deuxième compilation "
                        + "(pas de relance) : " + second + " contre " + first);
    }

    /**
     * Deux classpaths différents, un même travailleur : chaque requête voit
     * SES jars — le cache partagé ne fait JAMAIS fuir une classe d'un build
     * dans l'autre. Deux jars portent la MÊME classe avec des méthodes
     * différentes : compiler contre l'un puis l'autre doit résoudre chacun
     * la sienne, et une classe de l'un ne compile PAS contre l'autre.
     */
    @Test
    void twoClasspathsWithoutContamination(@TempDir Path temp) throws Exception {
        Path jarUn = jar(temp, "un", "int unSeul()");
        Path jarDeux = jar(temp, "deux", "int deuxSeul()");
        // Contre le jar UN : la méthode unSeul y est, la compilation passe.
        assertTrue(compileContre(temp, "t1", jarUn, "unSeul", diagnostics).success(),
                "unSeul compile contre le jar un");
        // Contre le jar DEUX : la méthode deuxSeul y est, la compilation
        // passe — le cache du jar un ne doit PAS se substituer au jar deux.
        assertTrue(compileContre(temp, "t2", jarDeux, "deuxSeul", diagnostics).success(),
                "deuxSeul compile contre le jar deux (pas de contamination du cache)");
        // La méthode du jar DEUX contre le jar UN : DOIT échouer — si le
        // cache laissait fuir la classe du jar deux, cette compilation
        // passerait : ce serait une contamination, donc un bug bloquant.
        EcjCompiler.CompileResult fuite = compileContre(temp, "t3", jarUn,
                "deuxSeul", diagnostics);
        assertFalse(fuite.success(),
                "deuxSeul NE compile PAS contre le jar un — le cache ne fuit pas");
        // Et recompiler contre le jar UN (cache CHAUD maintenant) marche
        // toujours : l'échec précédent n'a rien pollué non plus.
        assertTrue(compileContre(temp, "t4", jarUn, "unSeul", diagnostics).success(),
                "unSeul recompile contre le jar un (cache chaud)");
    }

    /**
     * Le travailleur tué en pleine requête : reprise transparente — la
     * compilation finit par RÉUSSIR (une relance, puis le repli si besoin),
     * et le build d'après repart d'un travailleur sain.
     */
    @Test
    void mortEnPleineRequeteRepriseTransparente(@TempDir Path temp) throws Exception {
        // Premier passage : le travailleur démarre et répond (poignée
        // PING/PONG franchie).
        Path petits = writeSources(temp.resolve("warm"), 3);
        assertTrue(HeadlessCompiler.compiler(List.copyOf(listeJava(petits)),
                List.of(plateforme), temp.resolve("s1"), 17, diagnostics::add,
                Texts.FRENCH, List.of(), null).success(),
                "le premier passage réchauffe le travailleur");
        Process worker = CompilerWorker.liveProcess();
        assertTrue(worker != null && worker.isAlive(),
                "le travailleur est vivant avant l'attaque");

        // L'attaque : un gros lot part dans le travailleur, un tueur le
        // détruit EN PLEINE REQUÊTE (le moment exact importe peu : mort
        // pendant la compilation ou juste après, la reprise doit couvrir).
        Path gros = writeSources(temp.resolve("gros"), 400);
        List<Path> sourcesGrosses = listeJava(gros);
        Thread compilatrice = new Thread(() -> {
            try {
                HeadlessCompiler.compiler(sourcesGrosses, List.of(plateforme),
                        temp.resolve("s2"), 17, diagnostics::add,
                        Texts.FRENCH, List.of(), null);
            } catch (IOException ignored) {
                // Le thread secondaire ne fait pas échouer le test : la
                // compilation principale parle.
            }
        }, "forge-test-compilatrice");
        compilatrice.start();
        Thread tueur = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                // Tuer tout de suite, alors.
            }
            worker.destroyForcibly();
        }, "forge-test-tueur");
        tueur.setDaemon(true);
        tueur.start();
        compilatrice.join(120_000);
        tueur.join(5_000);
        assertFalse(compilatrice.isAlive(), "la compilation s'est conclue");

        // Le build d'après : un travailleur sain sert — la mort n'a laissé
        // NI orphelin NI panne durable.
        EcjCompiler.CompileResult after = HeadlessCompiler.compiler(
                List.copyOf(listeJava(petits)), List.of(plateforme),
                temp.resolve("s3"), 17, diagnostics::add, Texts.FRENCH,
                List.of(), null);
        assertTrue(after.success(),
                "la compilation d'après la mort réussit (reprise transparente) : "
                        + after.consoleLines());
        Process next = CompilerWorker.liveProcess();
        assertTrue(next != null && next.isAlive()
                        && next != worker,
                "un travailleur NEUF et vivant sert la suite");
        assertTrue(diagnostics.stream().anyMatch(d -> d.message().contains(
                        "travailleur") && (d.message().contains("reprise")
                        || d.message().contains("repli"))),
                "la panne s'est dite (reprise ou repli) : " + diagnostics);
    }

    /**
     * L'échappatoire de diagnostic : {@code forge.worker=off} coupe le
     * travailleur — la compilation suit le passage interne, résultat juste.
     */
    @Test
    void echappatoireOffCompileEnInterne(@TempDir Path temp) throws Exception {
        System.setProperty(CompilerWorker.PROPERTY_OFF, "off");
        try {
            Path sources = writeSources(temp.resolve("src"), 3);
            EcjCompiler.CompileResult result = HeadlessCompiler.compiler(
                    List.copyOf(listeJava(sources)), List.of(plateforme),
                    temp.resolve("sortie"), 17, diagnostics::add, Texts.FRENCH,
                    List.of(), null);
            assertTrue(result.success(),
                    "la compilation sans travailleur réussit (passage interne)");
            assertNull(CompilerWorker.liveProcess(),
                    "aucun travailleur n'a été lancé (échappatoire)");
        } finally {
            System.clearProperty(CompilerWorker.PROPERTY_OFF);
        }
    }

    /**
     * KOTLIN par le travailleur chaud (chantier 1, la suite du plan) : le
     * MÊME processus persistant sert ECJ puis kotlinc, la compilation Kotlin
     * réussit, le rapport du fil dit le chemin CHAUD — et deux classpaths
     * différents ne se contaminent PAS (l'environnement Kotlin persistant du
     * travailleur ne fait pas fuir un jar d'un build dans l'autre).
     */
    @Test
    void kotlinThroughTheWorkerWithoutContamination(@TempDir Path temp) throws Exception {
        Assumptions.assumeTrue(KotlinCompiler.available(),
                "compilateur Kotlin absent du classpath de test");
        // Le travailleur se réchauffe côté ECJ d'abord (le MÊME processus doit
        // servir la compilation Kotlin qui suit — c'est la promesse).
        Path java = writeSources(temp.resolve("src-java"), 2);
        assertTrue(HeadlessCompiler.compiler(List.copyOf(listeJava(java)),
                List.of(plateforme), temp.resolve("classes-java"), 17,
                diagnostics::add, Texts.FRENCH, List.of(), null).success(),
                "le passage ECJ réchauffe le travailleur");
        Process beforeKotlin = CompilerWorker.liveProcess();
        assertTrue(beforeKotlin != null && beforeKotlin.isAlive(),
                "le travailleur vit après le passage ECJ");

        // Deux jars aux classes différentes (montés par le moteur, motif du
        // test ECJ) : le Kotlin compile CONTRE l'un puis l'autre — jamais une
        // classe de l'un ne doit résoudre contre l'autre.
        Path jarUn = jar(temp, "kt-un", "int unSeul()");
        Path jarDeux = jar(temp, "kt-deux", "int deuxSeul()");
        CompilerWorker.forgetReport();
        assertTrue(kotlinContre(temp, "un", jarUn, "unSeul").success(),
                "le Kotlin compile contre le jar un (travailleur chaud)");
        CompilerWorker.Report report = CompilerWorker.lastReport();
        assertTrue(report != null && CompilerWorker.WARM_PATH
                        .equals(report.path()),
                "le rapport du fil dit le passage CHAUD : " + report);
        assertTrue(kotlinContre(temp, "deux", jarDeux, "deuxSeul").success(),
                "le Kotlin compile contre le jar deux (pas de contamination)");
        assertFalse(kotlinContre(temp, "fuite", jarUn, "deuxSeul").success(),
                "deuxSeul NE compile PAS contre le jar un — l'environnement"
                        + " Kotlin persistant ne fuit pas d'un build à l'autre");
        // Le MÊME travailleur a tout servi (la promesse de persistance).
        Process after = CompilerWorker.liveProcess();
        assertTrue(after == beforeKotlin && after.isAlive(),
                "le MÊME travailleur a servi ECJ et les compilations Kotlin");
    }

    /** Compile un petit fichier Kotlin qui appelle la méthode donnée du jar. */
    private KotlinCompiler.CompileResult kotlinContre(Path temp, String name,
                                                      Path jar, String method)
            throws IOException {
        Path source = temp.resolve(name + ".kt");
        Files.writeString(source, "fun principale_" + name + "() {"
                + " println(com.exemple.Salut." + method + "()) }",
                StandardCharsets.UTF_8);
        KotlinIncremental.Result result = CompilerWorker.compilerKotlin(
                List.of(source), List.of(),
                List.of(jar), List.of(), null, List.of(),
                temp.resolve("classes-kt-" + name), 17, null, List.of(),
                List.of(), null, null, null, diagnostics::add,
                Texts.FRENCH);
        return result == null ? null : result.result();
    }

    /**
     * Les DOCUMENTS du travailleur (chantier 1) : les arguments et résultats
     * Kotlin et KSP traversent le canal — un aller-retour exact (chemins
     * exotiques compris : espaces, antislashs, tabulations) sinon le travailleur
     * compile autre chose que ce que la tâche a demandé.
     */
    @Test
    void documentsKotlinEtKspAllerRetour() throws Exception {
        Path exotique = Path.of(temporaireDocs(), "un chemin avec espace"
                + File.separator + "tab\tet" + File.separator + "anti\\slash");
        // Kotlin : arguments.
        String documentKotlin = KotlinCompiler.documentArgsKotlin(
                List.of(exotique.resolve("A.kt")),
                List.of(exotique.resolve("B.java")),
                List.of(exotique.resolve("lib.jar")),
                List.of(exotique.resolve("android.jar")),
                exotique.resolve("kotlin-compiler.jar"),
                List.of(exotique.resolve("plugin.jar")),
                exotique.resolve("classes"), 17, Texts.FRENCH);
        KotlinCompiler.KotlinArgs argsKotlin =
                KotlinCompiler.parseArgsKotlin(documentKotlin);
        assertEquals(exotique.resolve("A.kt"), argsKotlin.sources().get(0));
        assertEquals(exotique.resolve("B.java"), argsKotlin.sourcesJava().get(0));
        assertEquals(exotique.resolve("lib.jar"), argsKotlin.classpath().get(0));
        assertEquals(exotique.resolve("android.jar"), argsKotlin.platform().get(0));
        assertEquals(exotique.resolve("kotlin-compiler.jar"),
                argsKotlin.jarCompiler());
        assertEquals(exotique.resolve("plugin.jar"), argsKotlin.plugins().get(0));
        assertEquals(exotique.resolve("classes"), argsKotlin.outputDir());
        assertEquals(17, argsKotlin.jvmTarget());
        assertEquals(Texts.FRENCH, argsKotlin.texts());

        // KSP : arguments (une option avec un '=' dans la VALEUR : elle doit
        // survivre au découpage clé=valeur). Le plan incrémental (chantier
        // 2.C) voyage avec : ic, modified, removed.
        String documentKsp = KspRunner.documentArgsKsp("app", Texts.ENGLISH,
                List.of(exotique.resolve("A.kt")), List.of(exotique.resolve("B.java")),
                List.of(exotique.resolve("src")),
                List.of(exotique.resolve("lib.jar")),
                List.of(exotique.resolve("processor.jar")),
                exotique.resolve("generated"), exotique.resolve("state"),
                exotique.resolve("projet"),
                Map.of("ksp.option", "valeur=avec=egal"), exotique,
                new KspRunner.Increment(true,
                        List.of(exotique.resolve("A.kt")),
                        List.of(exotique.resolve("C.kt"))));
        KspRunner.KspArgs argsKsp = KspRunner.parseArgsKsp(documentKsp);
        assertTrue(argsKsp.increment().enabled(),
                "le plan incrémental traverse le document");
        assertEquals(exotique.resolve("A.kt"),
                argsKsp.increment().modified().get(0));
        assertEquals(exotique.resolve("C.kt"),
                argsKsp.increment().removed().get(0));
        assertEquals("app", argsKsp.module());
        assertEquals(Texts.ENGLISH, argsKsp.texts());
        assertEquals(exotique.resolve("src"), argsKsp.sourcesRoots().get(0));
        assertEquals(exotique.resolve("processor.jar"),
                argsKsp.jarsProcessors().get(0));
        assertEquals(exotique.resolve("generated"), argsKsp.outputDir());
        assertEquals(exotique.resolve("state"), argsKsp.stateDir());
        assertEquals(exotique.resolve("projet"), argsKsp.projectDir());
        assertEquals(exotique, argsKsp.engineHome());
        assertEquals("valeur=avec=egal", argsKsp.options().get("ksp.option"));

        // KSP : résultat (document du fourche + ligne K des compteurs +
        // ligne I du chemin incrémental).
        List<Diagnostic> diagnosticsKsp = List.of(new Diagnostic(
                jo.forge.api.BuildEvent.Severity.ERROR, "A.kt", 3, 5,
                "kapt", "erreur de montage", "ksp"));
        String resultDocument = KspRunner.documentResultKsp(new KspRunner.Result(
                false, 2, 7, 11, 13, 17, List.of("console"), true,
                "frontal sans setIncremental"), diagnosticsKsp);
        KspRunner.KspPass pass = KspRunner.parseResultKsp(resultDocument);
        assertFalse(pass.base().success());
        assertEquals(2, pass.base().errors());
        assertEquals(7, pass.warnings());
        assertEquals(11, pass.generatedKotlin());
        assertEquals(13, pass.generatedJava());
        assertEquals(17, pass.generatedResources());
        assertTrue(pass.incrementalUsed(),
                "la ligne I dit le chemin incrémental");
        assertEquals("frontal sans setIncremental", pass.fallbackDetail());
        assertEquals(1, pass.base().diagnostics().size());
        assertEquals("erreur de montage",
                pass.base().diagnostics().get(0).message());

        // Sans repli : la ligne I porte un tiret, le détail reste nul.
        KspRunner.KspPass clean = KspRunner.parseResultKsp(
                KspRunner.documentResultKsp(new KspRunner.Result(
                        true, 0, 0, 0, 0, 0, List.of(), true, null),
                        List.of()));
        assertTrue(clean.incrementalUsed());
        assertNull(clean.fallbackDetail(),
                "sans repli, le détail est nul (le tiret du document)");
    }

    /** Un répertoire temporaire pour les chemins exotiques du round-trip. */
    private static String temporaireDocs() throws IOException {
        return Files.createTempDirectory("forge-docs").toString();
    }

    // ---- Les montages -------------------------------------------------------

    /** Écrit N sources interdépendantes (A référence A-1… la chaîne force la liaison). */
    private static Path writeSources(Path root, int count) throws IOException {
        Files.createDirectories(root.resolve("exemple"));
        for (int i = 0; i < count; i++) {
            String body = i == 0
                    ? ("package exemple; public class A%d "
                            + "{ public int valeur() { return %d; } }")
                            .formatted(i, i)
                    : ("package exemple; public class A%d extends A%d {"
                            + " public int valeur() { return super.valeur() + %d; } }")
                            .formatted(i, i - 1, i);
            Files.writeString(root.resolve("exemple").resolve("A" + i + ".java"),
                    body, StandardCharsets.UTF_8);
        }
        return root;
    }

    private static List<Path> listeJava(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> files = new ArrayList<>(walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java")).toList());
            files.sort(Path::compareTo);
            return files;
        }
    }

    /**
     * Monte un jar portant {@code com.exemple.Salut} avec la méthode donnée :
     * la classe est compilée par le moteur (vrai bytecode), le jar est un
     * vrai zip — le cache du travailleur voit un vrai jar immuable.
     */
    private Path jar(Path temp, String name, String method) throws IOException {
        Path sources = temp.resolve("jar-" + name).resolve("src");
        Files.createDirectories(sources.resolve("com/exemple"));
        Files.writeString(sources.resolve("com/exemple").resolve("Salut.java"),
                "package com.exemple; public class Salut { public static "
                        + method + " { return 1; } }",
                StandardCharsets.UTF_8);
        Path classes = temp.resolve("jar-" + name).resolve("classes");
        EcjCompiler.CompileResult result = HeadlessCompiler.compiler(
                List.of(sources.resolve("com/exemple/Salut.java")),
                List.of(plateforme),
                classes, 17, diagnostics::add, Texts.FRENCH, List.of(), null);
        assertTrue(result.success(),
                "la classe du jar " + name + " compile : "
                        + result.consoleLines());
        Path file = temp.resolve("salut-" + name + ".jar");
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(file))) {
            try (Stream<Path> walk = Files.walk(classes)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".class"))
                        .forEach(classFile -> {
                            try {
                                zip.putNextEntry(new ZipEntry(
                                        classes.relativize(classFile)
                                                .toString().replace('\\', '/')));
                                zip.write(Files.readAllBytes(classFile));
                                zip.closeEntry();
                            } catch (IOException impossible) {
                                throw new IllegalStateException(impossible);
                            }
                        });
            }
        }
        return file;
    }

    /** Compile une classe qui appelle la méthode donnée de Salut, contre le jar. */
    private EcjCompiler.CompileResult compileContre(Path temp, String name,
                                                    Path jar, String method,
                                                    List<Diagnostic> puits)
            throws IOException {
        Path source = temp.resolve(name + ".java");
        Files.writeString(source,
                "public class " + name + " { public static void main(String[] a) {"
                        + " System.out.println(com.exemple.Salut." + method
                        + "()); } }",
                StandardCharsets.UTF_8);
        return HeadlessCompiler.compiler(List.of(source),
                List.of(plateforme, jar),
                temp.resolve("classes-" + name), 17, puits::add, Texts.FRENCH,
                List.of(), null);
    }
}

package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
 *   <li>l'échappatoire {@code forge.travailleur=off} revient au passage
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
    void avant() throws IOException {
        CompilerWorker.reinitialiser();
        diagnostics.clear();
        plateforme = AndroidTestTools.androidJar();
        Assumptions.assumeTrue(plateforme != null,
                "android.jar indisponible — le test du travailleur exige une"
                        + " bibliothèque de plate-forme");
    }

    @AfterEach
    void apres() {
        // Jamais d'orphelin : le travailleur d'un test ne survit pas au test.
        CompilerWorker.reinitialiser();
    }

    /**
     * La compilation passe par le travailleur : succès, classes écrites, et
     * le MÊME processus sert la compilation suivante (c'est le sens de
     * « persistant » — pas une VM relancée par build).
     */
    @Test
    void compileParLeTravailleurEtResteVivant(@TempDir Path temp) throws Exception {
        Path sources = ecrireSources(temp.resolve("src"), 3);
        Path sorties = temp.resolve("sortie");
        EcjCompiler.CompileResult resultat = HeadlessCompiler.compiler(
                List.copyOf(listeJava(sources)), List.of(plateforme),
                sorties, 17, diagnostics::add, Texts.FRENCH,
                List.of(), null);
        assertTrue(resultat.success(),
                "la première compilation réussit : " + resultat.consoleLines());
        assertTrue(Files.isRegularFile(sorties.resolve("exemple/A0.class"))
                        && Files.isRegularFile(sorties.resolve("exemple/A2.class")),
                "les classes sont écrites");
        Process premier = CompilerWorker.processusVivant();
        assertTrue(premier != null && premier.isAlive(),
                "le travailleur vit après la compilation (persistant)");
        assertTrue(diagnostics.stream().anyMatch(d ->
                        d.message().contains("travailleur chaud")),
                "la ligne d'INFO du travailleur chaud se dit une fois : "
                        + diagnostics);

        // La deuxième compilation sur le MÊME travailleur (le cache y gagne).
        Path autres = ecrireSources(temp.resolve("src2"), 2);
        EcjCompiler.CompileResult deuxieme = HeadlessCompiler.compiler(
                List.copyOf(listeJava(autres)), List.of(plateforme),
                temp.resolve("sortie2"), 17, diagnostics::add, Texts.FRENCH,
                List.of(), null);
        assertTrue(deuxieme.success(),
                "la deuxième compilation réussit : "
                        + deuxieme.consoleLines());
        Process second = CompilerWorker.processusVivant();
        assertTrue(second == premier && second.isAlive(),
                "le MÊME travailleur sert la deuxième compilation "
                        + "(pas de relance) : " + second + " contre " + premier);
    }

    /**
     * Deux classpaths différents, un même travailleur : chaque requête voit
     * SES jars — le cache partagé ne fait JAMAIS fuir une classe d'un build
     * dans l'autre. Deux jars portent la MÊME classe avec des méthodes
     * différentes : compiler contre l'un puis l'autre doit résoudre chacun
     * la sienne, et une classe de l'un ne compile PAS contre l'autre.
     */
    @Test
    void deuxClasspathsSansContamination(@TempDir Path temp) throws Exception {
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
        Path petits = ecrireSources(temp.resolve("chaud"), 3);
        assertTrue(HeadlessCompiler.compiler(List.copyOf(listeJava(petits)),
                List.of(plateforme), temp.resolve("s1"), 17, diagnostics::add,
                Texts.FRENCH, List.of(), null).success(),
                "le premier passage réchauffe le travailleur");
        Process travailleur = CompilerWorker.processusVivant();
        assertTrue(travailleur != null && travailleur.isAlive(),
                "le travailleur est vivant avant l'attaque");

        // L'attaque : un gros lot part dans le travailleur, un tueur le
        // détruit EN PLEINE REQUÊTE (le moment exact importe peu : mort
        // pendant la compilation ou juste après, la reprise doit couvrir).
        Path gros = ecrireSources(temp.resolve("gros"), 400);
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
            travailleur.destroyForcibly();
        }, "forge-test-tueur");
        tueur.setDaemon(true);
        tueur.start();
        compilatrice.join(120_000);
        tueur.join(5_000);
        assertFalse(compilatrice.isAlive(), "la compilation s'est conclue");

        // Le build d'après : un travailleur sain sert — la mort n'a laissé
        // NI orphelin NI panne durable.
        EcjCompiler.CompileResult apres = HeadlessCompiler.compiler(
                List.copyOf(listeJava(petits)), List.of(plateforme),
                temp.resolve("s3"), 17, diagnostics::add, Texts.FRENCH,
                List.of(), null);
        assertTrue(apres.success(),
                "la compilation d'après la mort réussit (reprise transparente) : "
                        + apres.consoleLines());
        Process suivant = CompilerWorker.processusVivant();
        assertTrue(suivant != null && suivant.isAlive()
                        && suivant != travailleur,
                "un travailleur NEUF et vivant sert la suite");
        assertTrue(diagnostics.stream().anyMatch(d -> d.message().contains(
                        "travailleur") && (d.message().contains("reprise")
                        || d.message().contains("repli"))),
                "la panne s'est dite (reprise ou repli) : " + diagnostics);
    }

    /**
     * L'échappatoire de diagnostic : {@code forge.travailleur=off} coupe le
     * travailleur — la compilation suit le passage interne, résultat juste.
     */
    @Test
    void echappatoireOffCompileEnInterne(@TempDir Path temp) throws Exception {
        System.setProperty(CompilerWorker.PROPRIETE_OFF, "off");
        try {
            Path sources = ecrireSources(temp.resolve("src"), 3);
            EcjCompiler.CompileResult resultat = HeadlessCompiler.compiler(
                    List.copyOf(listeJava(sources)), List.of(plateforme),
                    temp.resolve("sortie"), 17, diagnostics::add, Texts.FRENCH,
                    List.of(), null);
            assertTrue(resultat.success(),
                    "la compilation sans travailleur réussit (passage interne)");
            assertNull(CompilerWorker.processusVivant(),
                    "aucun travailleur n'a été lancé (échappatoire)");
        } finally {
            System.clearProperty(CompilerWorker.PROPRIETE_OFF);
        }
    }

    // ---- Les montages -------------------------------------------------------

    /** Écrit N sources interdépendantes (A référence A-1… la chaîne force la liaison). */
    private static Path ecrireSources(Path racine, int nombre) throws IOException {
        Files.createDirectories(racine.resolve("exemple"));
        for (int i = 0; i < nombre; i++) {
            String corps = i == 0
                    ? ("package exemple; public class A%d "
                            + "{ public int valeur() { return %d; } }")
                            .formatted(i, i)
                    : ("package exemple; public class A%d extends A%d {"
                            + " public int valeur() { return super.valeur() + %d; } }")
                            .formatted(i, i - 1, i);
            Files.writeString(racine.resolve("exemple").resolve("A" + i + ".java"),
                    corps, StandardCharsets.UTF_8);
        }
        return racine;
    }

    private static List<Path> listeJava(Path racine) throws IOException {
        try (Stream<Path> walk = Files.walk(racine)) {
            List<Path> fichiers = new ArrayList<>(walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java")).toList());
            fichiers.sort(Path::compareTo);
            return fichiers;
        }
    }

    /**
     * Monte un jar portant {@code com.exemple.Salut} avec la méthode donnée :
     * la classe est compilée par le moteur (vrai bytecode), le jar est un
     * vrai zip — le cache du travailleur voit un vrai jar immuable.
     */
    private Path jar(Path temp, String nom, String methode) throws IOException {
        Path sources = temp.resolve("jar-" + nom).resolve("src");
        Files.createDirectories(sources.resolve("com/exemple"));
        Files.writeString(sources.resolve("com/exemple").resolve("Salut.java"),
                "package com.exemple; public class Salut { public static "
                        + methode + " { return 1; } }",
                StandardCharsets.UTF_8);
        Path classes = temp.resolve("jar-" + nom).resolve("classes");
        EcjCompiler.CompileResult resultat = HeadlessCompiler.compiler(
                List.of(sources.resolve("com/exemple/Salut.java")),
                List.of(plateforme),
                classes, 17, diagnostics::add, Texts.FRENCH, List.of(), null);
        assertTrue(resultat.success(),
                "la classe du jar " + nom + " compile : "
                        + resultat.consoleLines());
        Path fichier = temp.resolve("salut-" + nom + ".jar");
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(fichier))) {
            try (Stream<Path> walk = Files.walk(classes)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".class"))
                        .forEach(fichierClasse -> {
                            try {
                                zip.putNextEntry(new ZipEntry(
                                        classes.relativize(fichierClasse)
                                                .toString().replace('\\', '/')));
                                zip.write(Files.readAllBytes(fichierClasse));
                                zip.closeEntry();
                            } catch (IOException impossible) {
                                throw new IllegalStateException(impossible);
                            }
                        });
            }
        }
        return fichier;
    }

    /** Compile une classe qui appelle la méthode donnée de Salut, contre le jar. */
    private EcjCompiler.CompileResult compileContre(Path temp, String nom,
                                                    Path jar, String methode,
                                                    List<Diagnostic> puits)
            throws IOException {
        Path source = temp.resolve(nom + ".java");
        Files.writeString(source,
                "public class " + nom + " { public static void main(String[] a) {"
                        + " System.out.println(com.exemple.Salut." + methode
                        + "()); } }",
                StandardCharsets.UTF_8);
        return HeadlessCompiler.compiler(List.of(source),
                List.of(plateforme, jar),
                temp.resolve("classes-" + nom), 17, puits::add, Texts.FRENCH,
                List.of(), null);
    }
}

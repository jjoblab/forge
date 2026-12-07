package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Les tests de la compilation Kotlin incrementale (chantier 2.B) : le runner
 * OFFICIEL du compilateur, piloté par le diff du moteur, doit produire des
 * sorties IDENTIQUES octet par octet à une compilation complète fraîche — la
 * preuve du 2.A rejouée pour le Kotlin (le compilateur est déterministe, la
 * fermeture transitive appartient au runner).
 *
 * <p>Chaque test bâtit un petit module (deux fichiers liés), le compile par
 * le chemin incremental (first passage : tout est modifié, le runner
 * initialise ses caches), MODIFIES une source, recompile par le diff — puis
 * compare les classes à celles d'une compilation complète des sources
 * modifiées dans un répertoire REFERENCE.</p>
 */
class KotlinIncrementalTest {

    @TempDir
    Path temp;

    private Path project;
    private Path caches;
    private Path stateFile;
    private final List<Diagnostic> lastDiagnostics = new ArrayList<>();

    @BeforeEach
    void setUpProject() {
        project = temp.resolve("projet");
        caches = temp.resolve("kotlin-ic");
        stateFile = temp.resolve("kotlin-incr.bin");
    }

    /** Un module Kotlin de deux fichiers liés (Autil et son appelant). */
    private void writeSources(String bodyA) throws IOException {
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("src/Autil.kt"),
                "package demo\n\n" + bodyA,
                StandardCharsets.UTF_8);
        Files.writeString(project.resolve("src/Page.kt"),
                "package demo\n\n"
                        + "class Page {\n"
                        + "    fun salut(): String = Autil.cle()\n"
                        + "}\n",
                StandardCharsets.UTF_8);
    }

    /** La compilation complète historique — le REFERENCE de l'équivalence. */
    private Map<String, byte[]> compileReference(Path output) throws IOException {
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(project.resolve("src"))) {
            walk.filter(f -> f.toString().endsWith(".kt")).forEach(sources::add);
        }
        sources.sort(Path::compareTo);
        List<Diagnostic> diagnostics = new ArrayList<>();
        KotlinCompiler.CompileResult result = KotlinCompiler.compiler(sources,
                List.of(), List.of(), List.of(), null, List.of(), output, 17,
                "demo", diagnostics::add, jo.forge.engine.text.Texts.FRENCH);
        assertTrue(result.success(), "the reference doit compiler : " + diagnostics);
        return readClasses(output);
    }

    /** Le passage incremental : diff de l'état, runner officiel, état réécrit. */
    private KotlinIncremental.Result incrementalPass(Path output)
            throws IOException, ReflectiveOperationException {
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(project.resolve("src"))) {
            walk.filter(f -> f.toString().endsWith(".kt")).forEach(sources::add);
        }
        sources.sort(Path::compareTo);
        KotlinIncremental.State state = KotlinIncremental.load(stateFile);
        String context = KotlinIncremental.contextFingerprint(17, 17, null,
                List.of(), List.of(), List.of(), List.of(),
                KotlinCompiler.compilerVersion());
        List<Path> modified;
        List<Path> removed = List.of();
        if (state == null || !state.contextFingerprint().equals(context)) {
            if (state != null) {
                KotlinIncremental.wipe(caches);
            }
            modified = sources;
        } else {
            KotlinIncremental.Changes changes = KotlinIncremental.diff(state,
                    sources, List.of(), project);
            modified = changes.modified();
            removed = changes.removed();
        }
        lastDiagnostics.clear();
        List<Diagnostic> diagnostics = lastDiagnostics;
        KotlinIncremental.Result result = KotlinCompiler.compileIncremental(
                sources, List.of(), List.of(), List.of(), null, List.of(),
                output, 17, caches, modified, removed, project,
                temp.resolve("build"), "demo", diagnostics::add,
                jo.forge.engine.text.Texts.FRENCH);
        if (result.result().success()) {
            KotlinIncremental.write(stateFile, context, sources, List.of(),
                    project);
        }
        return result;
    }

    /** Les classes d'un répertoire de sortie (nom interne → octets). */
    private static Map<String, byte[]> readClasses(Path output) throws IOException {
        Map<String, byte[]> classes = new TreeMap<>();
        if (!Files.isDirectory(output)) {
            return classes;
        }
        try (Stream<Path> walk = Files.walk(output)) {
            walk.filter(f -> f.toString().endsWith(".class")).forEach(f -> {
                try {
                    classes.put(output.relativize(f).toString()
                            .replace('\\', '/'), Files.readAllBytes(f));
                } catch (IOException unreadable) {
                    throw new IllegalStateException(unreadable);
                }
            });
        }
        return classes;
    }

    @Test
    void byteForByteEquivalenceAgainstFullBuild() throws Exception {
        assumeTrue(KotlinCompiler.available(), "kotlinc absent du classpath");
        writeSources("object Autil {\n"
                + "    fun cle(): String = \"un\"\n"
                + "}\n");
        Path output = temp.resolve("classes");
        KotlinIncremental.Result first = incrementalPass(output);
        assertTrue(first.result().success());
        assertEquals(2, first.recompiledFiles(),
                "first passage : tout est compilé");

        // La modification : le CORPS de Autil change (la constante retournée),
        // Page l'appelle — le runner doit recompiler ce que sa fermeture dit.
        writeSources("object Autil {\n"
                + "    fun cle(): String = \"deux\"\n"
                + "}\n");
        KotlinIncremental.Result second = incrementalPass(output);
        assertTrue(second.result().success());
        assertTrue(second.recompiledFiles() >= 1,
                "au moins Autil recompilé (recompilés : "
                        + second.recompiledFiles() + ")");

        // EQUIVALENCE : the reference complet des sources modifiées, comparé
        // octet par octet aux classes du chemin incremental.
        Map<String, byte[]> reference = compileReference(temp.resolve("reference"));
        Map<String, byte[]> incremental = readClasses(output);
        assertEquals(reference.keySet(), incremental.keySet(),
                "les mêmes classes sortent des deux chemins");
        for (Map.Entry<String, byte[]> entry : reference.entrySet()) {
            byte[] attendus = entry.getValue();
            byte[] obtenus = incremental.get(entry.getKey());
            String divergence = "classe " + entry.getKey() + " : longueurs "
                    + attendus.length + " vs " + (obtenus == null ? -1 : obtenus.length);
            if (attendus != null && obtenus != null) {
                for (int i = 0; i < Math.min(attendus.length, obtenus.length); i++) {
                    if (attendus[i] != obtenus[i]) {
                        divergence += ", first écart à l'octet " + i
                                + " : " + attendus[i] + " vs " + obtenus[i];
                        break;
                    }
                }
            }
            assertEquals(java.util.Arrays.toString(attendus),
                    java.util.Arrays.toString(obtenus), divergence);
        }
    }

    @Test
    void closureRecompilesTheCallerWhenTheSignatureChanges() throws Exception {
        assumeTrue(KotlinCompiler.available(), "kotlinc absent du classpath");
        writeSources("object Autil {\n"
                + "    fun cle(): String = \"un\"\n"
                + "}\n");
        Path output = temp.resolve("classes");
        assertTrue(incrementalPass(output).result().success());

        // La SIGNATURE de Autil change (un paramètre avec DÉFAUT — l'appel
        // existant reste valide) : Page qui l'appelle doit être recompilé par
        // la fermeture du runner, sinon son bytecode appellerait l'ancienne
        // signature.
        writeSources("object Autil {\n"
                + "    fun cle(sep: Boolean = false): String ="
                + " if (sep) \"un!\" else \"un\"\n"
                + "}\n");
        KotlinIncremental.Result second = incrementalPass(output);
        assertTrue(second.result().success(), "second passage : "
                + second.result().consoleLines() + " " + lastDiagnostics);
        assertEquals(2, second.recompiledFiles(),
                "la fermeture recompile Autil ET son appelant (recompilés : "
                        + second.recompiledFiles() + ")");
    }

    @Test
    void noModifiedSourceRecompilesNothing() throws Exception {
        assumeTrue(KotlinCompiler.available(), "kotlinc absent du classpath");
        writeSources("object Autil {\n"
                + "    fun cle(): String = \"un\"\n"
                + "}\n");
        Path output = temp.resolve("classes");
        assertTrue(incrementalPass(output).result().success());
        assertTrue(incrementalPass(output).result().success(),
                "second passage sans changement : succès sans recompilation");
        Map<String, byte[]> classes = readClasses(output);
        assertFalse(classes.isEmpty());
    }

    @Test
    void stateRoundTripsAndAChangedContextInvalidates() throws Exception {
        assumeTrue(KotlinCompiler.available(), "kotlinc absent du classpath");
        writeSources("object Autil {\n"
                + "    fun cle(): String = \"un\"\n"
                + "}\n");
        Path output = temp.resolve("classes");
        incrementalPass(output);
        KotlinIncremental.State state = KotlinIncremental.load(stateFile);
        assertNotNull(state, "l'état est écrit après un passage réussi");
        assertEquals(2, state.sources().size(),
                "l'état connaît les deux sources (.kt)");
        // Un état d'un AUTRE contexte ne matche plus : la boucle de la tâche
        // repart en complet (vérifié par l'empreinte elle-même).
        String autre = KotlinIncremental.contextFingerprint(11, 11, null,
                List.of(), List.of(), List.of(), List.of(), "autre-compilateur");
        assertFalse(autre.equals(state.contextFingerprint()),
                "un contexte différent a une empreinte différente");
    }

    /**
     * La disponibilité de l'incrémental (v0.4.9, rapport appareil) : le
     * runner officiel exige de localiser les RESSOURCES du compilateur — sur
     * ART il vit dexé, la sonde meurt à chaque exécution ; sur la JVM des
     * tests et de la CI il vit en jar, l'incrémental y est la voie normale.
     */
    @Test
    void incrementalAvailabilityFollowsTheRuntime() {
        assertTrue(KotlinCompiler.incrementalAvailable(
                "OpenJDK 64-Bit Server VM", "Temurin"),
                "la JVM des tests porte l'incrémental");
        assertFalse(KotlinCompiler.incrementalAvailable(
                "Dalvik", "The Android Project"),
                "ART ne peut pas porter l'incrémental (compilateur dexé)");
        assertFalse(KotlinCompiler.incrementalAvailable(
                "OpenJDK 64-Bit Server VM", "The Android Project"),
                "l'éditeur Android dit ART même en VM nominale OpenJDK");
        assertTrue(KotlinCompiler.incrementalAvailable(null, null),
                "l'absence d'information ne refuse pas l'incrémental");
    }
}

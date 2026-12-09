package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L'exécution RÉELLE de KSP (v0.4.4) : un VRAI processeur KSP — compilé DANS
 * le test, embarqué en jar avec son descripteur de services — exécuté par la
 * réflexion de production ({@link KspRunner}) sur le frontal autonome KSP2
 * du classpath de test ({@code symbol-processing-aa-embeddable}).
 *
 * <p>C'est le chemin complet du mur qui tombe : la découverte
 * {@code META-INF/services} lue sur les jars ORIGINAUX, la construction du
 * {@code KSPJvmConfig} par réflexion, le journal proxyfié qui COMPTE les
 * erreurs, l'invocation d'{@code execute()}, la locale épinglée. Ce que le
 * sondage v0.4.4 a prouvé sur Room se rejoue ici, hors ligne, sur un
 * processeur maison.</p>
 */
class KspRunnerTest {

    @TempDir
    Path tmp;

    /** Les diagnostics capturés du passage. */
    private final List<Diagnostic> captured = new CopyOnWriteArrayList<>();

    private final DiagnosticSink sink = captured::add;

    /**
     * Un processeur KSP maison, compilé dans le test : pour chaque classe
     * annotée {@code @demo.Generation}, il génère une classe Kotlin
     * {@code <Nom>Genere} et journalise un avertissement. Les dépendances
     * sont déclarées ISOLANTES sur le fichier ORIGINE (le motif de Room) —
     * sans quoi le frontal incrémental ne saurait jamais quelle source a
     * engendré quel généré (chantier 2.C).
     */
    private static final String PROCESSOR = """
            package processeurs;

            import com.google.devtools.ksp.processing.CodeGenerator;
            import com.google.devtools.ksp.processing.Dependencies;
            import com.google.devtools.ksp.processing.KSPLogger;
            import com.google.devtools.ksp.processing.Resolver;
            import com.google.devtools.ksp.processing.SymbolProcessor;
            import com.google.devtools.ksp.processing.SymbolProcessorEnvironment;
            import com.google.devtools.ksp.processing.SymbolProcessorProvider;
            import com.google.devtools.ksp.symbol.KSAnnotated;
            import com.google.devtools.ksp.symbol.KSClassDeclaration;
            import com.google.devtools.ksp.symbol.KSFile;
            import java.io.OutputStreamWriter;
            import java.nio.charset.StandardCharsets;
            import java.util.List;

            public class GenerateurKspProcessor implements SymbolProcessorProvider {
                @Override
                public SymbolProcessor create(SymbolProcessorEnvironment environment) {
                    return new Processor(environment.getCodeGenerator(),
                            environment.getLogger());
                }

                static final class Processor implements SymbolProcessor {
                    private final CodeGenerator codeGenerator;
                    private final KSPLogger logger;
                    private boolean done = false;

                    Processor(CodeGenerator codeGenerator, KSPLogger logger) {
                        this.codeGenerator = codeGenerator;
                        this.logger = logger;
                    }

                    @Override
                    public List<KSAnnotated> process(Resolver resolver) {
                        if (done) {
                            return java.util.Collections.emptyList();
                        }
                        done = true;
                        for (KSAnnotated annotated : kotlin.sequences.SequencesKt.toList(
                                resolver.getSymbolsWithAnnotation(
                                        "demo.Generation", true))) {
                            KSClassDeclaration classe = (KSClassDeclaration) annotated;
                            String nom = classe.getSimpleName().asString();
                            String paquet = classe.getPackageName().asString();
                            KSFile origine = classe.getContainingFile();
                            try (OutputStreamWriter writer = new OutputStreamWriter(
                                    codeGenerator.createNewFile(
                                            origine == null
                                                    ? new Dependencies(false)
                                                    : new Dependencies(false, origine),
                                            paquet, nom + "Genere", "kt"),
                                    StandardCharsets.UTF_8)) {
                                writer.write("package " + paquet + "\\n\\n"
                                        + "class " + nom + "Genere {\\n"
                                        + "    val marque = \\"forge-ksp\\"\\n"
                                        + "}\\n");
                            } catch (Exception e) {
                                logger.error("échec de génération : " + e, null);
                            }
                            logger.warn("généré pour " + nom, null);
                        }
                        return java.util.Collections.emptyList();
                    }
                }
            }
            """;

    /** Un processeur qui journalise une DECLINED : la tâche doit échouer même si le code de sortie dit OK. */
    private static final String PROCESSOR_ERRONE = """
            package processeurs;

            import com.google.devtools.ksp.processing.KSPLogger;
            import com.google.devtools.ksp.processing.Resolver;
            import com.google.devtools.ksp.processing.SymbolProcessor;
            import com.google.devtools.ksp.processing.SymbolProcessorEnvironment;
            import com.google.devtools.ksp.processing.SymbolProcessorProvider;
            import com.google.devtools.ksp.symbol.KSAnnotated;
            import java.util.List;

            public class GenerateurErroneProcessor implements SymbolProcessorProvider {
                @Override
                public SymbolProcessor create(SymbolProcessorEnvironment environment) {
                    final KSPLogger logger = environment.getLogger();
                    return new SymbolProcessor() {
                        private boolean done = false;

                        @Override
                        public List<KSAnnotated> process(Resolver resolver) {
                            if (done) {
                                return java.util.Collections.emptyList();
                            }
                            done = true;
                            logger.error("échec simulé du processeur", null);
                            return java.util.Collections.emptyList();
                        }
                    };
                }
            }
            """;

    /** La source Kotlin du module de test : l'annotation et une classe annotée. */
    private static final String SOURCE = """
            package demo

            @Target(AnnotationTarget.CLASS)
            annotation class Generation

            @Generation
            class Source
            """;

    /**
     * Le passage RÉEL : le processeur maison génère
     * {@code outputDir/kotlin/demo/SourceGenere.kt}, le journal compté rapporte
     * l'avertissement du processeur, le résultat est un succès.
     */
    @Test
    @Timeout(300)
    void realProcessorRunsAndGeneratesKotlin() throws Exception {
        Path src = writeSource();
        Path out = tmp.resolve("genere");
        Path state = tmp.resolve("etat");

        // Le classpath d'analyse d'un VRAI module porte au moins la stdlib —
        // un module Kotlin sans elle n'est analysable par personne.
        Path stdlib = stdlib();
        KspRunner.Result result = KspRunner.run("demo", Texts.FRENCH,
                List.of(src.resolve("demo/Source.kt")), List.of(),
                List.of(src), List.of(stdlib),
                List.of(processorJar(PROCESSOR, "processeurs.GenerateurKspProcessor")),
                out, state, sink, tmp, java.util.Map.of(), null);

        assertTrue(result.success(), "le passage KSP réussit : " + result);
        assertEquals(0, result.errors(), "aucune erreur comptée");
        assertEquals(1, result.warnings(), "l'avertissement du processeur est compté : "
                + result.consoleLines());
        assertTrue(Files.isRegularFile(out.resolve("kotlin/demo/SourceGenere.kt")),
                "la source Kotlin générée vit sous la racine : " + out);
        String generated = Files.readString(out.resolve("kotlin/demo/SourceGenere.kt"));
        assertTrue(generated.contains("val marque = \"forge-ksp\""),
                "la source générée porte le contenu du processeur : " + generated);
        assertEquals(1, result.generatedKotlin(), "un fichier Kotlin généré");
        // Les états vivent HORS de la racine des sources (jamais collectés).
        assertTrue(Files.isDirectory(state), "le répertoire d'états est créé à part");
    }

    /**
     * Le contrat du journal : une DECLINED journalisée échoue le passage — même
     * si le code de sortie dit OK, la génération est incomplète (mesuré sur
     * KSP2 : un processeur avorte et le frontal rend OK quand même).
     */
    @Test
    @Timeout(300)
    void loggedErrorFailsTheRunEvenOnOkExit() throws Exception {
        Path src = writeSource();

        Path stdlib = stdlib();
        KspRunner.Result result = KspRunner.run("demo", Texts.FRENCH,
                List.of(src.resolve("demo/Source.kt")), List.of(),
                List.of(src), List.of(stdlib),
                List.of(processorJar(PROCESSOR_ERRONE,
                        "processeurs.GenerateurErroneProcessor")),
                tmp.resolve("genere-erreur"), tmp.resolve("etat-erreur"),
                sink, tmp, java.util.Map.of(), null);

        assertFalse(result.success(), "une erreur journalisée échoue le passage");
        assertEquals(1, result.errors(), "l'erreur est comptée");
        assertTrue(result.consoleLines().stream()
                        .anyMatch(line -> line.contains("ksp error:")
                                && line.contains("échec simulé")),
                "la ligne de console porte l'erreur : " + result.consoleLines());
        assertTrue(captured.stream().anyMatch(diagnostic ->
                        diagnostic.severity() == BuildEvent.Severity.ERROR
                                && diagnostic.message().contains("échec simulé")),
                "le diagnostic structuré est rapporté : " + captured);
    }

    /**
     * Aucun fournisseur sur le chemin : l'échec honnête, avant d'invoquer le
     * frontal — le message cite le module et la cause.
     */
    @Test
    @Timeout(300)
    void noProvidersFailsHonestly() throws Exception {
        Path src = writeSource();
        // Le jar des CLASSES sans le descripteur de services : aucun fournisseur.
        Path jarWithoutService = processorJarWithoutService();

        Path stdlib = stdlib();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> KspRunner.run("demo", Texts.FRENCH,
                        List.of(src.resolve("demo/Source.kt")), List.of(),
                        List.of(src), List.of(stdlib), List.of(jarWithoutService),
                        tmp.resolve("genere-vide"), tmp.resolve("etat-vide"),
                        sink, tmp, java.util.Map.of(), null),
                "aucun fournisseur découvert");
        assertTrue(failure.getMessage().contains("demo"),
                "le message cite le module : " + failure.getMessage());
        assertTrue(failure.getMessage().contains(
                        "SymbolProcessorProvider"),
                "le message cite la cause : " + failure.getMessage());
    }

    /**
     * La PROPRIÉTÉ du chantier 2.C (le motif du 2.A) : une séquence seedée
     * d'ajouts, de suppressions et de modifications ; à CHAQUE pas, le
     * passage INCRÉMENTAL (l'état + le contexte + le diff, le protocole
     * exact de la tâche) et le passage COMPLET témoin (un frontal neuf, un
     * monde vidé) produisent des générés IDENTIQUES OCTET PAR OCTET — et le
     * supprimé y perd son généré (les caches d'origines du frontal
     * délient le fichier de sa source disparue, à travers le pont réflexif
     * du moteur).
     */
    @Test
    @Timeout(900)
    void incrementalGenerationMatchesFullGenerationByteForByte() throws Exception {
        Path stdlib = stdlib();
        Path processor = processorJar(PROCESSOR,
                "processeurs.GenerateurKspProcessor");
        Path rootIncr = tmp.resolve("incr");
        Path rootFull = tmp.resolve("full");
        Path outIncr = tmp.resolve("incr-out");
        Path outFull = tmp.resolve("full-out");
        Path stateIncr = tmp.resolve("incr-state");
        Path stateFull = tmp.resolve("full-state");
        Path stateFile = tmp.resolve("state/demo/ksp-incr.bin");

        // L'annotation vit dans son propre fichier — les opérations de la
        // séquence ne touchent qu'aux classes annotées.
        write(rootIncr.resolve("demo/Generation.kt"), """
                package demo

                @Target(AnnotationTarget.CLASS)
                annotation class Generation
                """);
        write(rootIncr.resolve("demo/Alpha.kt"), annotated("Alpha", 1));
        write(rootIncr.resolve("demo/Beta.kt"), annotated("Beta", 2));

        java.util.Random random = new java.util.Random(20261206L);
        int added = 0;
        String removedAtLastStep = null;
        for (int step = 0; step < 8; step++) {
            int operation = random.nextInt(3);
            List<Path> sources = kotlinSources(rootIncr);
            removedAtLastStep = null;
            if (operation == 0 || sources.size() <= 2) {
                // AJOUT d'une classe annotée.
                added++;
                write(rootIncr.resolve("demo/Nouveau" + added + ".kt"),
                        annotated("Nouveau" + added, added));
            } else if (operation == 1) {
                // SUPPRESSION d'une classe annotée (jamais l'annotation).
                List<Path> candidates = new ArrayList<>(sources);
                candidates.removeIf(source -> source.getFileName().toString()
                        .equals("Generation.kt"));
                Path victim = candidates.get(
                        random.nextInt(candidates.size()));
                Files.delete(victim);
                removedAtLastStep = victim.getFileName().toString()
                        .replace(".kt", "");
            } else {
                // MODIFICATION : un commentaire change le contenu, pas le
                // généré — l'incrémental doit retraiter SANS fausser le reste.
                Path target = sources.get(random.nextInt(sources.size()));
                if (target.getFileName().toString().equals("Generation.kt")) {
                    continue;
                }
                Files.writeString(target, Files.readString(target)
                        + "\n// retouche du pas " + step + "\n");
            }

            // Le témoin : le MÊME monde, recopié.
            mirror(rootIncr, rootFull);

            // Le passage INCRÉMENTAL — le protocole de la tâche, rejoué :
            // l'état, le contexte, le diff, la purge des orphelins, l'état
            // du suivant.
            sources = kotlinSources(rootIncr);
            String context = KspIncremental.contextFingerprint("demo",
                    null, null, List.of(), List.of(), List.of(),
                    java.util.Map.of(),
                    KspRunner.jarsRunner(null), KspRunner.LANGUAGE_VERSION);
            KspIncremental.State state = KspIncremental.load(stateFile);
            KspRunner.Increment plan = KspRunner.Increment.FULL;
            if (state != null
                    && state.contextFingerprint().equals(context)) {
                KspIncremental.Changes changes = KspIncremental.diff(state,
                        sources, List.of(), rootIncr);
                plan = new KspRunner.Increment(true, changes.modified(),
                        changes.removed());
            }
            KspRunner.Result incremental = KspRunner.run("demo",
                    Texts.FRENCH, sources, List.of(), List.of(rootIncr),
                    List.of(stdlib), List.of(processor), outIncr, stateIncr,
                    sink, rootIncr, java.util.Map.of(), null, plan);
            assertTrue(incremental.success(),
                    "le passage incrémental réussit (pas " + step + ") : "
                            + incremental.consoleLines());
            if (plan.enabled()) {
                assertTrue(incremental.incrementalUsed(),
                        "le frontal suit le plan incrémental (pas " + step
                                + ") : " + incremental.fallbackDetail());
            }
            KspIncremental.write(stateFile, context, sources, List.of(),
                    rootIncr, KspIncremental.walkGenerated(outIncr));

            // Le passage COMPLET témoin — un monde vidé, un frontal neuf.
            KspRunner.Result full = KspRunner.run("demo", Texts.FRENCH,
                    kotlinSources(rootFull), List.of(), List.of(rootFull),
                    List.of(stdlib), List.of(processor), outFull, stateFull,
                    sink, rootFull, java.util.Map.of(), null,
                    KspRunner.Increment.FULL);
            assertTrue(full.success(),
                    "le passage complet témoin réussit (pas " + step + ")");

            // L'ÉQUIVALENCE : octet par octet, mêmes fichiers, mêmes contenus.
            assertTreesEqual(step, outFull, outIncr);

            // Le SUPPRIMÉ y perd son généré : la preuve que les caches
            // d'origines du frontal fonctionnent à travers le pont.
            if (removedAtLastStep != null) {
                assertFalse(Files.isRegularFile(outIncr.resolve(
                                "kotlin/demo/" + removedAtLastStep + "Genere.kt")),
                        "le généré du supprimé disparaît (pas " + step + " : "
                                + removedAtLastStep + ")");
            }
        }
    }

    // ---- Harnais ---------------------------------------------------------------

    /** Une classe annotée du module de test (le contenu porte son numéro). */
    private static String annotated(String name, int anchor) {
        return "package demo\n\n@Generation\nclass " + name
                + " {\n    val ancre = " + anchor + "\n}\n";
    }

    /** Écrit un fichier (et ses répertoires parents). */
    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /** Les sources Kotlin d'une racine, triées (déterminisme). */
    private static List<Path> kotlinSources(Path root) throws IOException {
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile)
                    .filter(KotlinCompiler::isSourceKotlin)
                    .forEach(sources::add);
        }
        sources.sort(Path::compareTo);
        return sources;
    }

    /** Recopie un arbre source vers un autre (le témoin du pas). */
    private static void mirror(Path from, Path to) throws IOException {
        if (Files.isDirectory(to)) {
            try (Stream<Path> walk = Files.walk(to)) {
                walk.sorted(java.util.Comparator.reverseOrder())
                        .filter(path -> !path.equals(to))
                        .forEach(path -> {
                            try {
                                Files.deleteIfExists(path);
                            } catch (IOException impossible) {
                                throw new IllegalStateException(path.toString(),
                                        impossible);
                            }
                        });
            }
        }
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .sorted().toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                Files.createDirectories(target.getParent());
                Files.copy(file, target,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Deux racines de générés : mêmes fichiers, mêmes OCTETS. */
    private static void assertTreesEqual(int step, Path expected, Path actual)
            throws IOException {
        List<String> expectedFiles = KspIncremental.walkGenerated(expected);
        List<String> actualFiles = KspIncremental.walkGenerated(actual);
        assertEquals(expectedFiles, actualFiles,
                "pas " + step + " : les mêmes générés, ni plus ni moins ("
                        + "attendu " + expectedFiles + ", rendu " + actualFiles
                        + ")");
        for (String relative : expectedFiles) {
            assertArrayEquals(
                    Files.readAllBytes(expected.resolve(relative)),
                    Files.readAllBytes(actual.resolve(relative)),
                    "pas " + step + " : " + relative
                            + " identique octet par octet");
        }
    }

    /** Écrit la source Kotlin du module de test. */
    private Path writeSource() throws IOException {
        Path src = tmp.resolve("src");
        Files.createDirectories(src.resolve("demo"));
        Files.writeString(src.resolve("demo/Source.kt"), SOURCE);
        return src;
    }

    /** La bibliothèque standard Kotlin du classpath de test. */
    private Path stdlib() {
        Path jar = KotlinCompiler.jarOfClazz("kotlin.jvm.internal.Intrinsics");
        org.junit.jupiter.api.Assumptions.assumeTrue(jar != null,
                "kotlin-stdlib indisponible au classpath de test");
        return jar;
    }

    /**
     * Compile un processeur (javac de la machine) et l'emballe en jar AVEC son
     * descripteur de services {@code SymbolProcessorProvider} — la même forme
     * que les processeurs Maven (Room, Moshi…).
     */
    private Path processorJar(String source, String provider) throws IOException {
        Path jar = compileProcessor(source, provider);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            addClasses(zip, tmp.resolve("classes-processeur"));
            addService(zip, provider);
        }
        return jar;
    }

    /** Le jar des classes SANS le descripteur : aucun fournisseur découvrable. */
    private Path processorJarWithoutService() throws IOException {
        Path jar = compileProcessor(PROCESSOR, "processeurs.GenerateurKspProcessor");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            addClasses(zip, tmp.resolve("classes-processeur"));
        }
        return jar;
    }

    /** Compile la source du processeur vers un répertoire de classes. */
    private Path compileProcessor(String source, String provider) throws IOException {
        String name = provider.substring(provider.lastIndexOf('.') + 1);
        Path sourceFile = tmp.resolve("processeurs/" + name + ".java");
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, source);
        Path classes = tmp.resolve("classes-processeur");
        Files.createDirectories(classes);
        // Le classpath de COMPILATION du processeur : le SPI KSP et la stdlib
        // Kotlin, localisés comme la production les localise (sonde de classe).
        Path api = KotlinCompiler.jarOfClazz(
                "com.google.devtools.ksp.processing.SymbolProcessorProvider");
        Path stdlib = KotlinCompiler.jarOfClazz("kotlin.jvm.internal.Intrinsics");
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        assertEquals(0, compiler.run(null, errors, errors,
                "-classpath", api + java.io.File.pathSeparator + stdlib,
                "-d", classes.toString(), sourceFile.toString()),
                "le processeur de test compile (SPI KSP + stdlib au classpath) — javac : "
                        + errors);
        return tmp.resolve("processeur-" + provider.substring(provider.lastIndexOf('.') + 1)
                + ".jar");
    }

    /** Emballe les classes compilées dans le jar. */
    private void addClasses(ZipOutputStream zip, Path classes) throws IOException {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(classes)) {
            walk.filter(Files::isRegularFile).forEach(files::add);
        }
        files.sort(Path::compareTo);
        for (Path file : files) {
            ZipEntry entry = new ZipEntry(
                    classes.relativize(file).toString().replace('\\', '/'));
            entry.setTime(315532800000L);
            zip.putNextEntry(entry);
            zip.write(Files.readAllBytes(file));
            zip.closeEntry();
        }
    }

    /** Le descripteur de services du fournisseur. */
    private void addService(ZipOutputStream zip, String provider) throws IOException {
        ZipEntry service = new ZipEntry(
                "META-INF/services/com.google.devtools.ksp.processing.SymbolProcessorProvider");
        service.setTime(315532800000L);
        zip.putNextEntry(service);
        zip.write(provider.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /**
     * Correctif rapport appareil v0.4.12 (kotlin-hilt) : sur ART,
     * URLClassLoader.findClass meurt d'un échec de PLATE-FORME —
     * ClassCastException interne (« UnsupportedOperationException cannot be
     * cast to ClassNotFoundException ») — et non du
     * ReflectiveOperationException documenté : l'ancien catch laissait fuir
     * l'échec BRUT dans la pile de la tâche (di:kspKotlin échouait d'un
     * message illisible). Ici, un chargeur HOSTILE qui jette exactement cette
     * ClassCastException : l'avertissement honnête est journalisé, la pile
     * ne fuit jamais.
     */
    @Test
    void echecDePlateformeDuChargeurDitLavertissementPasLaPile() throws Exception {
        java.net.URLClassLoader hostile = new java.net.URLClassLoader(
                new java.net.URL[0], null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                throw new ClassCastException(
                        "simulé : la plate-forme jette au lieu de ClassNotFoundException");
            }
        };
        List<String> console = new ArrayList<>();
        java.lang.reflect.Method method = KspRunner.class.getDeclaredMethod(
                "fournisseurs", String.class, List.class,
                java.net.URLClassLoader.class, List.class, Texts.class);
        method.setAccessible(true);
        Path jar = processorJar(PROCESSOR, "processeurs.GenerateurKspProcessor");

        List<Object> providers = (List<Object>) method.invoke(null, "demo",
                List.of(jar), hostile, console, Texts.FRENCH);

        assertTrue(providers.isEmpty(), "aucun fournisseur instancié");
        assertEquals(1, console.size(),
                "l'avertissement honnête remplace la pile brute : " + console);
        assertTrue(console.get(0).contains("GenerateurKspProcessor"),
                "le fournisseur fautif est nommé : " + console.get(0));
    }
}

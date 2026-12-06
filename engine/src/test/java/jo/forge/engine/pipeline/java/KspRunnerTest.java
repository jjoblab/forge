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
     * {@code <Nom>Genere} et journalise un avertissement.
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
                            try (OutputStreamWriter writer = new OutputStreamWriter(
                                    codeGenerator.createNewFile(
                                            new Dependencies(false),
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

    // ---- Harnais ---------------------------------------------------------------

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
}

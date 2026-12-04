package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleType;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.CancellationFlag;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import jo.forge.engine.testutil.AndroidTestTools;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests des processeurs d'annotations (v0.4.3) : la LECTURE à l'import
 * ({@code annotationProcessor} exécuté, {@code kapt}/{@code ksp} portés au
 * modèle avec le mur honnête), le MUR (un module kapt échoue d'un message
 * qui dit la cause, jamais d'un mur de références non résolues) et
 * l'EXÉCUTION RÉELLE ({@code javax.annotation.processing}) sur les DEUX
 * chemins du compilateur : frontal (JVM) et interne (android.jar) — hors
 * ligne, avec un processeur compilé DANS le test.
 */
class AnnotationProcessorsTest {

    @TempDir
    Path tmp;

    // ---- Import ---------------------------------------------------------------

    /**
     * annotationProcessor se LIT et s'exécute : la coordonnée rejoint le
     * modèle (Groovy, KTS et group/name/version), et le rapport le dit (INFO,
     * pas un avertissement — c'est une fonctionnalité).
     */
    @Test
    void importReadsAnnotationProcessors() throws IOException {
        write("settings.gradle", """
                rootProject.name = 'demo'
                include ':core', ':kts'
                """);
        write("core/build.gradle", """
                plugins { id 'java-library' }
                dependencies {
                    implementation 'com.exemple:outils:1.0'
                    annotationProcessor 'com.exemple:generateur:2.2'
                }
                """);
        write("kts/build.gradle.kts", """
                plugins { id("java-library") }
                dependencies {
                    implementation("com.exemple:outils:1.0")
                    annotationProcessor(group = "com.autre",
                            name = "generateur", version = "3.1")
                }
                """);
        jo.forge.engine.gradle.GradleModelBuilder builder =
                jo.forge.engine.gradle.GradleModelBuilder.on(tmp);
        ForgeModel model = builder.build();

        ForgeModule core = model.module("core").orElseThrow();
        assertEquals(List.of("com.exemple:generateur:2.2"),
                core.annotationProcessors(), "annotationProcessor (Groovy) lu");
        assertTrue(core.kaptProcessors().isEmpty(), "aucun processeur Kotlin");
        ForgeModule kts = model.module("kts").orElseThrow();
        assertEquals(List.of("com.autre:generateur:3.1"),
                kts.annotationProcessors(), "annotationProcessor (KTS nommé) lu");

        assertTrue(builder.report().entries().stream().anyMatch(entry ->
                        entry.severity() == jo.forge.engine.gradle.ImportReport
                                .Severity.INFO
                                && entry.message().contains("com.exemple:generateur:2.2")
                                && entry.message().contains("exécuté")),
                "le rapport annonce le processeur exécuté (INFO) : "
                        + builder.report().entries());
    }

    /**
     * kapt et ksp se lisent et se portent au modèle SÉPARÉMENT (v0.4.4) :
     * kapt reste l'AVERTISSEMENT du mur (jamais exécuté, le build échouera
     * honnêtement), ksp est lu en INFO — il S'EXÉCUTE à la tâche kspKotlin.
     */
    @Test
    void importReadsKaptAsDocumentedWall() throws IOException {
        write("settings.gradle", """
                rootProject.name = 'demo'
                include ':app'
                """);
        write("app/build.gradle", """
                plugins {
                    id 'com.android.application'
                    id 'org.jetbrains.kotlin.android'
                }
                android {
                    namespace 'demo.app'
                    compileSdk 34
                }
                dependencies {
                    kapt 'com.google.dagger:hilt-android-compiler:2.52'
                    ksp 'androidx.room:room-compiler:2.6.1'
                }
                """);
        jo.forge.engine.gradle.GradleModelBuilder builder =
                jo.forge.engine.gradle.GradleModelBuilder.on(tmp);
        ForgeModule app = builder.build().module("app").orElseThrow();

        assertEquals(List.of("com.google.dagger:hilt-android-compiler:2.52"),
                app.kaptProcessors(), "kapt lu seul dans kaptProcessors (le mur)");
        assertEquals(List.of("androidx.room:room-compiler:2.6.1"),
                app.kspProcessors(), "ksp lu dans kspProcessors (exécuté)");
        assertTrue(app.annotationProcessors().isEmpty(),
                "jamais confondus avec annotationProcessor");
        assertTrue(builder.report().entries().stream()
                        .filter(entry -> entry.severity()
                                == jo.forge.engine.gradle.ImportReport.Severity.WARN)
                        .anyMatch(entry -> entry.message().contains("kapt")
                                && entry.message().contains("jamais exécuté")),
                "l'avertissement du mur kapt est localisé et dit la vérité : "
                        + builder.report().entries());
        assertTrue(builder.report().entries().stream()
                        .filter(entry -> entry.severity()
                                == jo.forge.engine.gradle.ImportReport.Severity.INFO)
                        .anyMatch(entry -> entry.message().contains("processeur KSP lu")
                                && entry.message().contains("kspKotlin")),
                "ksp est annoncé en INFO comme exécuté : "
                        + builder.report().entries());
    }

    // ---- Le mur ----------------------------------------------------------------

    /**
     * Un module kapt échoue À LA COMPILATION, d'un message qui cite les
     * processeurs et la sortie honnête — sur les DEUX compilateurs du module.
     */
    @Test
    void kaptWallFailsCompilationHonestly() {
        ForgeModule module = new ForgeModule("app", ModuleType.JAVA_LIBRARY, 17,
                List.of("src/main/java"), List.of(), List.of(), Optional.empty(),
                "kotlin", List.of("src/test/kotlin", "src/test/java"),
                List.of("src/test/resources"), List.of(),
                List.of(), List.of("com.google.dagger:hilt-android-compiler:2.52"));
        ProjectLayout layout = new ProjectLayout(tmp);
        Context context = new Context();

        IllegalStateException kotlin = assertThrows(IllegalStateException.class,
                () -> new KotlinCompilerTask(module, layout, List.of(), List.of(),
                        List.of(), null, List.of(), null, null)
                        .execute(context),
                "compileKotlin échoue sur le mur kapt");
        assertTrue(kotlin.getMessage().contains("hilt-android-compiler"),
                "le message cite le processeur : " + kotlin.getMessage());
        assertTrue(kotlin.getMessage().contains("limites-et-suite"),
                "le message pointe la limite documentée : " + kotlin.getMessage());

        IllegalStateException java = assertThrows(IllegalStateException.class,
                () -> new CompileJavaTask(module, layout, List.of(), List.of(),
                        List.of(), List.of(), null)
                        .execute(context),
                "compileJava échoue aussi sur le mur kapt");
        assertTrue(java.getMessage().contains("kapt"),
                "le message dit bien la cause : " + java.getMessage());

        assertTrue(context.diagnostics.stream().anyMatch(diagnostic ->
                        diagnostic.severity() == jo.forge.api.BuildEvent.Severity.ERROR
                              && diagnostic.message().contains("hilt-android-compiler")),
                "un diagnostic structuré accompagne l'échec : "
                        + context.diagnostics);
    }

    // ---- Exécution réelle, hors ligne ------------------------------------------

    /** Un processeur minimal, compilé dans le test, qui génère une classe. */
    private static final String PROCESSOR = """
            package processeurs;

            import javax.annotation.processing.AbstractProcessor;
            import javax.annotation.processing.RoundEnvironment;
            import javax.annotation.processing.SupportedAnnotationTypes;
            import javax.annotation.processing.SupportedSourceVersion;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.TypeElement;
            import javax.tools.JavaFileObject;
            import java.util.Set;

            @SupportedAnnotationTypes("*")
            @SupportedSourceVersion(SourceVersion.RELEASE_17)
            public class GenerateurProcessor extends AbstractProcessor {
                private boolean genere = false;

                @Override
                public boolean process(Set<? extends TypeElement> annotations,
                                        RoundEnvironment roundEnv) {
                    if (roundEnv.processingOver() || genere) {
                        return false;
                    }
                    genere = true;
                    try {
                        JavaFileObject file = processingEnv.getFiler()
                                .createSourceFile("demo.Genere");
                        try (java.io.Writer writer = file.openWriter()) {
                            writer.write("package demo;\\n"
                                    + "public class Genere {\\n"
                                    + "  public static final String MARQUE = \\"forge\\";\\n"
                                    + "}\\n");
                        }
                        processingEnv.getMessager().printMessage(
                                javax.tools.Diagnostic.Kind.NOTE,
                                "classe générée : demo.Genere");
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    return false;
                }
            }
            """;

    /**
     * L'exécution RÉELLE sur le chemin du FRONTAL (plate-forme vide, JVM de
     * développement) : le processeur est découvert par ServiceLoader, la
     * source est générée sous {@code -s}, recompilée en processus, et le
     * message du messager devient une ligne de console.
     */
    @Test
    void processorsRunOnTheFrontendPath() throws Exception {
        runApt(List.of(), "frontal");
    }

    /**
     * L'exécution RÉELLE sur le chemin du compilateur INTERNE (android.jar en
     * bibliothèque de plate-forme — le chemin des modules Android et de
     * l'appareil) : le gestionnaire maison d'annotations y est posé.
     */
    @Test
    void processorsRunOnTheHeadlessPath() throws Exception {
        Path androidJar = AndroidTestTools.androidJar();
        Assumptions.assumeTrue(androidJar != null,
                "android.jar indisponible — chemin interne ignoré");
        runApt(List.of(androidJar), "interne");
    }

    /** Le cœur : compile App.java avec le processeur, sur le chemin donné. */
    private void runApt(List<Path> platform, String way) throws Exception {
        Path processorJar = processorJar();
        Path source = tmp.resolve("src/demo/App.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package demo;

                public class App {
                }
                """);
        Path classes = tmp.resolve("classes-" + way);
        Path generated = tmp.resolve("genere-" + way);

        jo.forge.engine.diag.DiagnosticSink sink =
                new jo.forge.engine.diag.DiagnosticSink() {
                    @Override
                    public void report(Diagnostic diagnostic) {
                    }
                };
        EcjCompiler.CompileResult result = EcjCompiler.compile(
                List.of(source), List.of(), platform, classes, 17, sink,
                jo.forge.engine.text.Texts.FRENCH,
                List.of(processorJar), generated);

        assertTrue(result.success(), way + " : la compilation avec processeur"
                + " réussit — console : " + result.consoleLines());
        assertTrue(Files.isRegularFile(generated.resolve("demo/Genere.java")),
                way + " : la source générée vit sous -s : " + generated);
        assertTrue(Files.isRegularFile(classes.resolve("demo/Genere.class")),
                way + " : la classe générée est compilée en processus");
        assertTrue(Files.isRegularFile(classes.resolve("demo/App.class")),
                way + " : la source du module est compilée");
        assertTrue(result.consoleLines().stream().noneMatch(line ->
                        line.toLowerCase().contains("sanity")),
                way + " : aucune erreur de table de pile : "
                        + result.consoleLines());
    }

    /** Compile le processeur (javac de la machine) et l'emballe en jar avec son service. */
    private Path processorJar() throws IOException {
        Path source = tmp.resolve("processeurs/GenerateurProcessor.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, PROCESSOR);
        Path classes = tmp.resolve("classes-processeur");
        Files.createDirectories(classes);
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertEquals(0, compiler.run(null, new ByteArrayOutputStream(),
                new ByteArrayOutputStream(),
                "-d", classes.toString(), source.toString()),
                "le processeur de test compile");
        Path jar = tmp.resolve("processeur.jar");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(jar))) {
            List<Path> files = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(classes)) {
                walk.filter(Files::isRegularFile).forEach(files::add);
            }
            files.sort(Path::compareTo);
            for (Path file : files) {
                java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(
                        classes.relativize(file).toString().replace('\\', '/'));
                entry.setTime(315532800000L);
                zip.putNextEntry(entry);
                zip.write(Files.readAllBytes(file));
                zip.closeEntry();
            }
            java.util.zip.ZipEntry service = new java.util.zip.ZipEntry(
                    "META-INF/services/javax.annotation.processing.Processor");
            service.setTime(315532800000L);
            zip.putNextEntry(service);
            zip.write("processeurs.GenerateurProcessor".getBytes(
                    java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return jar;
    }

    // ---- Harnais ---------------------------------------------------------------

    private void write(String relative, String content) throws IOException {
        Path file = tmp.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /** Contexte minimal : journal muet, puits de diagnostics capturé. */
    private static final class Context implements TaskContext {
        private final List<Diagnostic> diagnostics = new ArrayList<>();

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
        public DiagnosticSink diagnostics() {
            return diagnostics::add;
        }

        @Override
        public CancellationFlag cancellation() {
            return new CancellationFlag();
        }
    }
}

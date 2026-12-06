package jo.forge.engine.pipeline.java;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.tasks.TaskContext;
import org.eclipse.jdt.internal.compiler.Compiler;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * Exécution des processeurs d'annotations JAVA ({@code annotationProcessor}) par
 * le compilateur INTERNE d'ECJ — le chemin sans frontal, celui d'une compilation
 * avec bibliothèque de plate-forme ({@code android.jar}) et celui de l'appareil
 * (v0.4.3).
 *
 * <p><b>Le passeur est un JAR-RESSOURCE</b> ({@code /apt-runner.jar}) que le
 * moteur n'atteint que PAR RÉFLEXION — le motif du composant compilateur
 * Kotlin (D-24). Son code référence {@code javax.annotation.processing},
 * {@code javax.lang.model} et {@code javax.tools} — l'API {@code java.compiler}
 * du JDK, ABSENTE du runtime Android : dans les classes du moteur, elles
 * tueraient un build appareil au premier chargement (l'audit de surface ART,
 * SurfaceArtTest, le refuse — avec raison). Deux conséquences assumées :</p>
 * <ul>
 *   <li><b>Sur l'appareil</b>, le PRÉCONTRÔLE échoue le premier : le build
 *       s'arrête d'un message qui dit la limite (l'apt s'exécute sur la JVM de
 *       développement), jamais d'une classe introuvable ;</li>
 *   <li><b>Sur la JVM de développement</b>, le jar se charge et l'apt
 *       s'exécute pour de vrai : découverte {@code ServiceLoader}, tours,
 *       sources générées recompilées, messages en diagnostics.</li>
 * </ul>
 *
 * <p><b>Le drapeau décisif</b> (mesuré sur un projet Room complet) :
 * {@code CompilerOptions.storeAnnotations} doit être posé AVANT la création du
 * compilateur — il bascule {@code LookupEnvironment} sur
 * {@code AnnotatableTypeSystem} ; sans lui, les tours voient des racines vides
 * et AUCUN processeur n'est jamais invoqué. C'est posé par
 * {@link HeadlessCompiler}, juste avant l'appel du passeur.</p>
 *
 * <p><b>Limites assumées</b> : KAPT ne passe pas ici — voir
 * {@link #checkKaptWall} (KSP, lui, vit dans {@link KspTask}). Le compilateur
 * est sûr sur ART : lecture par tampons, aucune API au-delà de l'API 28.</p>
 */
final class AnnotationProcessing {

    private AnnotationProcessing() {
    }

    /** L'outil émetteur des diagnostics des processeurs. */
    static final String TOOL = "annotation-processor";

    /**
     * Le mur honnête de KAPT : un module qui en déclare ne peut PAS se
     * compiler sans la génération de code qu'il porte (KSP, lui, S'EXÉCUTE
     * depuis v0.4.4 — tâche {@code <module>:kspKotlin}) — la tâche échoue
     * ICI, d'un message qui dit la cause et le remède, pas trois tâches plus
     * tard d'un mur de « référence non résolue ». Appelé au début de chaque
     * tâche de compilation du module.
     *
     * @param module  le module compilé.
     * @param context le contexte de la tâche (diagnostics, catalogue).
     */
    static void checkKaptWall(ForgeModule module, TaskContext context) {
        if (module.kaptProcessors().isEmpty()) {
            return;
        }
        // Constat F6 : quand le processeur existe AUSSI en KSP (Room, Moshi,
        // Dagger/Hilt, Glide), la ligne EXACTE de migration accompagne le mur —
        // la coordonnée ne change pas, seul le mot-clé change.
        StringBuilder migration = new StringBuilder();
        for (String processor : module.kaptProcessors()) {
            if (processorExistsInKsp(processor)) {
                migration.append(" ; migration : kapt '").append(processor)
                        .append("' → ksp '").append(processor).append("'");
            }
        }
        String message = context.texts().kaptProcessorsNotSupported(
                module.name(), String.join(", ", module.kaptProcessors()),
                migration.toString());
        context.diagnostics().report(
                jo.forge.engine.diag.Diagnostic.error(TOOL, message));
        throw new IllegalStateException(message);
    }

    /**
     * Un processeur kapt existe-t-il aussi en KSP ? (constat F6 — les
     * publications connues : Room, Moshi, Dagger/Hilt, Glide publient le MÊME
     * artefact pour les deux frontaux.)
     */
    private static boolean processorExistsInKsp(String coordinate) {
        String[] parts = coordinate.split(":");
        if (parts.length < 2) {
            return false;
        }
        return switch (parts[1]) {
            case "room-compiler", "room-compiler-android", "moshi-kotlin-codegen",
                    "hilt-compiler", "dagger-compiler", "dagger-spi",
                    "glide-compiler", "glide-annotation-processor" -> true;
            default -> parts[0].equals("com.google.dagger")
                    && parts[1].startsWith("hilt-");
        };
    }

    /**
     * Pose le gestionnaire d'annotations sur le compilateur interne : à
     * appeler AVANT {@code compile()}, quand le module déclare des
     * processeurs (le précontrôle précède, l'isolement suit — tout vit dans
     * le passeur).
     *
     * @param compiler      le compilateur interne (celui qui va compiler).
     * @param processorPath jars du chemin de processeurs (résolus par Maven).
     * @param generatedDir  répertoire des sources générées ({@code -s}).
     * @param classesDir    répertoire des classes ({@code -d}).
     * @param console       lignes de console du build (découvertes, messages).
     * @param sink          puits des diagnostics structurés.
     */
    static void mount(Compiler compiler, List<Path> processorPath, Path generatedDir,
                      Path classesDir, List<String> console,
                      jo.forge.engine.diag.DiagnosticSink sink) {
        // Le précontrôle honnête : l'API de traitement des annotations
        // (java.compiler : Processor, RoundEnvironment, javax.lang.model) est
        // absente du runtime Android — sans ce contrôle, l'échec serait un
        // NoClassDefFoundError nu. La JVM de développement, elle, l'exécute.
        try {
            Class.forName("javax.annotation.processing.Processor");
        } catch (ClassNotFoundException absent) {
            throw new IllegalStateException(
                    "processeurs d'annotations : l'API java.compiler est absente"
                            + " du runtime — le traitement des annotations"
                            + " s'exécute sur la JVM de développement, pas encore"
                            + " sur l'appareil (voir docs/limites-et-suite.md)");
        }
        try {
            Path runner = extractRunnerJar();
            try (URLClassLoader loader = new URLClassLoader(
                    new URL[]{runner.toUri().toURL()},
                    AnnotationProcessing.class.getClassLoader())) {
                Class<?> pass = Class.forName("jo.forge.engine.apt.AptRunner",
                        true, loader);
                pass.getMethod("run", Compiler.class, List.class, Path.class,
                                Path.class, List.class,
                                jo.forge.engine.diag.DiagnosticSink.class)
                        .invoke(null, compiler, processorPath, generatedDir,
                                classesDir, console, sink);
            }
        } catch (java.lang.reflect.InvocationTargetException failure) {
            // L'échec DU PASSEUR est l'échec du build : la cause traverse.
            Throwable cause = failure.getCause();
            throw cause instanceof RuntimeException runtime ? runtime
                    : new IllegalStateException(cause);
        } catch (ReflectiveOperationException | IOException impossible) {
            throw new IllegalStateException("processeurs d'annotations : le"
                    + " passeur d'apt est introuvable ou cassé (/apt-runner.jar)"
                    + " — ressource du jar du moteur", impossible);
        }
    }

    /**
     * Extrait le jar-ressource du passeur vers un fichier temporaire (le
     * chargeur d'URL veut un fichier ; le jar fait quelques dizaines de Ko).
     */
    private static Path extractRunnerJar() throws IOException {
        try (InputStream resource = AnnotationProcessing.class
                .getResourceAsStream("/apt-runner.jar")) {
            if (resource == null) {
                throw new IllegalStateException("processeurs d'annotations :"
                        + " /apt-runner.jar absent du jar du moteur");
            }
            Path temporary = Files.createTempFile("forge-apt-runner", ".jar");
            Files.copy(resource, temporary, StandardCopyOption.REPLACE_EXISTING);
            return temporary;
        }
    }

    /**
     * Compte les sources générées d'un répertoire (le journal du build le dit —
     * « ce que la tâche a fait »). Le répertoire peut être absent : aucun
     * processeur n'a rien généré.
     */
    static int countGenerated(Path generatedDir) throws IOException {
        if (!Files.isDirectory(generatedDir)) {
            return 0;
        }
        try (var walk = Files.walk(generatedDir)) {
            return (int) walk.filter(Files::isRegularFile).count();
        }
    }

    /**
     * Les processeurs actifs déclarent-ils tous leur ISOLATION (chantier 2,
     * la règle de Gradle) : {@code META-INF/gradle/incremental.annotation
     * .processors} porte « {@code fully.qualified.Name,isolating} » par
     * processeur. Seul un jeu ENTIÈREMENT isolant permet la recompilation
     * partielle — un processeur {@code aggregating} voit toutes les sources
     * à chaque tour, un processeur SANS déclaration peut générer de tout de
     * tout : la compilation complète est la réponse honnête pour eux.
     *
     * <p>La déclaration manquante d'UN seul jar du chemin condamne le
     * whole : le moindre doute vaut une recompilation.</p>
     */
    static boolean isolesDeclaration(List<Path> processorPath) {
        for (Path jar : processorPath) {
            if (!Files.isRegularFile(jar)) {
                continue;
            }
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(
                    jar.toFile())) {
                var entree = zip.getEntry(
                        "META-INF/gradle/incremental.annotation.processors");
                if (entree == null) {
                    return false; // Aucune déclaration : conservateur.
                }
                try (var in = zip.getInputStream(entree)) {
                    for (String ligne : new String(in.readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8)
                            .split("\\R")) {
                        String declaration = ligne.split("#", 2)[0].trim();
                        if (declaration.isEmpty()) {
                            continue;
                        }
                        String[] parties = declaration.split(",", 2);
                        String comportement = parties.length > 1
                                ? parties[1].trim() : "";
                        if (!"isolating".equals(comportement)) {
                            return false; // Aggregating, dynamic, inconnu.
                        }
                    }
                }
            } catch (IOException illisible) {
                return false; // Jar illisible : conservateur.
            }
        }
        return true;
    }
}

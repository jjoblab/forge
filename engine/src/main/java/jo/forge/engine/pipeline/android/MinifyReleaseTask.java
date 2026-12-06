package jo.forge.engine.pipeline.android;

import com.android.tools.r8.CompilationFailedException;
import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.OutputMode;
import com.android.tools.r8.R8;
import com.android.tools.r8.R8Command;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.ClasspathFile;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Tâche {@code <module>:minifyReleaseWithR8} (chantier 7, décision D-37) : la
 * minification de la variante RELEASE par R8 (le MÊME jar que d8, déjà
 * embarqué) — réduction, optimisation et obfuscation de TOUT le programme
 * (le module, ses frères, les bibliothèques Maven du classpath d'exécution).
 *
 * <p>Les règles, dans l'ordre d'AGP :</p>
 * <ol>
 *   <li>celles du MANIFESTE, générées par {@code aapt2 link --proguard} (les
 *       composants déclarés — activités, services… — restent adressables,
 *       le geste d'AGP : sans elles, R8 les effacerait comme du code mort) ;</li>
 *   <li>celules PAR DÉFAUT d'AGP ({@code proguard-android-optimize.txt}) —
 *       EMBARQUÉES dans le moteur, l'équivalent du fichier qu'AGP livre ;</li>
 *   <li>celules du PROJET ({@code proguardFiles} du bloc
 *       {@code buildTypes.release}) ;</li>
 *   <li>celules CONSOMMATEUR des AAR ({@code proguard.txt} extrait par
 *       {@link ExplodedAar} depuis la v3 du format d'explosion).</li>
 * </ol>
 *
 * <p>Sorties : les dex minifiés ({@code classes*.dex}, d8 y découpe seul
 * au-delà de 64 k références) dans les intermédiaires release, et le trio
 * d'AGP sous {@code outputs/mapping/release/} : {@code mapping.txt} (le
 * retracement des traces), {@code seeds.txt} (les règles qui gardent),
 * {@code usage.txt} (ce que R8 a retiré).</p>
 *
 * <p>La chaîne release RÉUTILISE les classes compilées de la variante debug
 * (mêmes sources, même classpath — limite documentée : les
 * {@code buildConfigField} de la variante release n'y entrent pas).</p>
 */
public final class MinifyReleaseTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "1";

    /** Les règles par défaut d'AGP (l'équivalent de proguard-android-optimize). */
    private static final String[] DEFAULT_RULES = {
            "-dontusemixedcaseclassnames",
            "-dontskipnonpubliclibraryclasses",
            "-verbose",
            // Optimisations sûres (la liste d'exclusion d'AGP).
            "-optimizations !code/simplification/arithmetic,"
                    + "!code/simplification/cast,!field/*,!class/merging/*",
            "-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod",
            "-keep public class * extends android.app.Activity",
            "-keep public class * extends android.app.Application",
            "-keep public class * extends android.app.Service",
            "-keep public class * extends android.content.BroadcastReceiver",
            "-keep public class * extends android.content.ContentProvider",
            "-keep public class * extends android.view.View "
                    + "{ public <init>(android.content.Context); "
                    + "public <init>(android.content.Context, android.util.AttributeSet); "
                    + "public <init>(android.content.Context, android.util.AttributeSet, int); }",
            "-keep public class * extends android.app.Fragment",
            "-keepclasseswithmembernames class * { native <methods>; }",
            "-keepclassmembers class * extends android.app.Activity { "
                    + "public void *(android.view.View); }",
            "-keepclassmembers enum * { "
                    + "public static **[] values(); public static ** valueOf(java.lang.String); }",
            "-keep class * implements android.os.Parcelable { "
                    + "public static final ** CREATOR; }",
    };

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final ProcessResourcesTask resourcesRelease;
    /** Les classes du module (la COPIE Hilt quand la transformation est active). */
    private final List<Path> classesModule;
    /** Les répertoires de classes des frères (la fermeture). */
    private final List<Path> classesDependencies;
    private final Path classpathFile;
    private final Path androidJar;
    /** Les dépendances dures (compileJava, rewriteHilt). */
    private final List<String> dependencies;

    /**
     * Crée la tâche de minification.
     *
     * @param module      module application.
     * @param layout      disposition du projet.
     * @param resourcesRelease la liaison de ressources RELEASE (ses règles
     *                        de manifeste nourrissent R8).
     * @param classesModule  les classes effectives du module.
     * @param classesDependencies les classes des frères.
     * @param classpathFile  le fichier de classpath Maven résolu.
     * @param androidJar   jar de la plate-forme.
     * @param dependencies dépendances dures de la chaîne.
     */
    public MinifyReleaseTask(ForgeModule module, ProjectLayout layout,
                             ProcessResourcesTask resourcesRelease,
                             List<Path> classesModule,
                             List<Path> classesDependencies, Path classpathFile,
                             Path androidJar, List<String> dependencies) {
        this.module = module;
        this.layout = layout;
        this.resourcesRelease = resourcesRelease;
        this.classesModule = List.copyOf(classesModule);
        this.classesDependencies = List.copyOf(classesDependencies);
        this.classpathFile = classpathFile;
        this.androidJar = androidJar;
        this.dependencies = List.copyOf(dependencies);
    }

    @Override
    public String name() {
        return module.name() + ":minifyReleaseWithR8";
    }

    @Override
    public List<String> dependencies() {
        return dependencies;
    }

    @Override
    public TaskIO io() {
        List<Path> entries = new ArrayList<>(classesModule);
        entries.addAll(classesDependencies);
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        return new TaskIO(List.of(classpathFile), entries,
                java.util.Map.ofEntries(
                        Map.entry("minSdk", Integer.toString(facet.minSdk())),
                        Map.entry("rules", rulesSerialized()),
                        Map.entry("variant", ProjectLayout.VARIANT_RELEASE)),
                List.of(directoryDex(), mapping(), seeds(), usage()),
                TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        int minSdk = facet.minSdk();

        // Le programme ENTIER : le module et ses frères en jars déterministes,
        // puis les bibliothèques Maven du classpath d'exécution.
        List<Path> programs = new ArrayList<>();
        programs.add(jarOfClasses("module", classesModule, context));
        int index = 0;
        for (Path directory : classesDependencies) {
            if (Files.isDirectory(directory)) {
                programs.add(jarOfClasses("frere-" + index++, List.of(directory),
                        context));
            }
        }
        if (Files.isRegularFile(classpathFile)) {
            programs.addAll(ClasspathFile.readJarsExecution(classpathFile));
        }

        // Les règles : le manifeste (aapt2), les défauts AGP embarqués, le
        // projet, les AAR consommateurs — et le trio de sorties d'AGP.
        Path config = layout.intermediatesDir(module.name())
                .resolve("minify-release").resolve(ProjectLayout.VARIANT_RELEASE)
                .resolve("forge-rules.pro");
        writeRules(config);
        List<Path> rules = new ArrayList<>();
        rules.add(config);
        if (Files.isRegularFile(rulesOfManifest())) {
            rules.add(rulesOfManifest());
        }
        for (String file : facet.release().proguardFiles()) {
            Path rule = layout.moduleDir(module.name()).resolve(file);
            if (Files.isRegularFile(rule)) {
                rules.add(rule);
            } else {
                context.logger().warn(context.texts()
                        .releaseRuleMissing(module.name(), file));
            }
        }
        for (Path consumer : consumerRules()) {
            rules.add(consumer);
        }

        context.progress(context.texts().r8MinifyProgress(programs.size(),
                rules.size()));
        R8Command.Builder command = R8Command.builder(
                        new LibraryDexTask.DiagnosticsToSink(context))
                .addProgramFiles(programs)
                .addLibraryFiles(androidJar)
                .setMinApiLevel(minSdk)
                .setMode(CompilationMode.RELEASE)
                .setOutput(directoryDex(), OutputMode.DexIndexed)
                .setProguardMapOutputPath(mapping())
                .addProguardConfigurationFiles(rules);
        Files.createDirectories(directoryDex());
        Files.createDirectories(mapping().getParent());
        try {
            R8.run(command.build());
        } catch (CompilationFailedException failure) {
            throw new IOException(context.texts().r8MinifyFailed(module.name()),
                    failure);
        }
        context.logger().info(context.texts().r8Minified(module.name(),
                Files.exists(usage()) ? Files.size(usage()) : 0L));
    }

    /** Le répertoire des dex minifiés (l'entrée de l'empaquetage release). */
    Path directoryDex() {
        return layout.intermediatesDir(module.name()).resolve("dex")
                .resolve(ProjectLayout.VARIANT_RELEASE).resolve("minified");
    }

    /** Les règles de conservation du manifeste (sortie de la liaison release). */
    Path rulesOfManifest() {
        return layout.intermediatesDir(module.name())
                .resolve("linked-resources").resolve(ProjectLayout.VARIANT_RELEASE)
                .resolve("keep-rules.pro");
    }

    /** Le retracement des traces (outputs/mapping/release/mapping.txt). */
    Path mapping() {
        return layout.outputsDir(module.name()).resolve("mapping")
                .resolve(ProjectLayout.VARIANT_RELEASE).resolve("mapping.txt");
    }

    /** Les règles qui gardent (seeds.txt). */
    Path seeds() {
        return mapping().resolveSibling("seeds.txt");
    }

    /** Ce que R8 a retiré (usage.txt). */
    Path usage() {
        return mapping().resolveSibling("usage.txt");
    }

    /** Écrit la configuration du moteur : les défauts AGP + le trio de sorties. */
    private void writeRules(Path config) throws IOException {
        Files.createDirectories(config.getParent());
        StringBuilder text = new StringBuilder();
        text.append("# Forge — configuration R8 générée (chantier 7, D-37)\n");
        text.append("# Les sorties d'AGP : le retracement, les règles qui gardent,")
                .append(" le retraité.\n");
        text.append("-printmapping ").append(mapping()).append('\n');
        text.append("-printseeds ").append(seeds()).append('\n');
        text.append("-printusage ").append(usage()).append('\n');
        text.append("# Les défauts d'AGP (proguard-android-optimize) : l'équivalent")
                .append(" embarqué du moteur.\n");
        for (String rule : DEFAULT_RULES) {
            text.append(rule).append('\n');
        }
        Files.writeString(config, text.toString());
    }

    /** Les règles CONSOMMATEUR des AAR du classpath (proguard.txt extrait). */
    private List<Path> consumerRules() throws IOException {
        List<Path> rules = new ArrayList<>();
        if (!Files.isRegularFile(classpathFile)) {
            return rules;
        }
        for (ClasspathFile.Entered entered : ClasspathFile.readEntriesExecution(
                classpathFile)) {
            Path proguard = entered.exploded() == null ? null
                    : entered.exploded().resolve("proguard.txt");
            if (proguard != null && Files.isRegularFile(proguard)) {
                rules.add(proguard);
            }
        }
        return rules;
    }

    /** Les règles sérialisées pour l'empreinte de l'oracle. */
    private String rulesSerialized() {
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        return String.join(";", facet.release().proguardFiles());
    }

    /** Emballe des répertoires de classes en jar déterministe (R8 n'accepte que des fichiers). */
    private Path jarOfClasses(String label, List<Path> directories,
                              TaskContext context) throws IOException {
        Path jar = layout.intermediatesDir(module.name())
                .resolve("minify-release").resolve(ProjectLayout.VARIANT_RELEASE)
                .resolve("programs").resolve(label + ".jar");
        Files.createDirectories(jar.getParent());
        Path temporary = jar.resolveSibling(jar.getFileName() + ".part");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(temporary))) {
            List<Path> files = new ArrayList<>();
            for (Path directory : directories) {
                if (Files.isDirectory(directory)) {
                    try (var walk = Files.walk(directory)) {
                        walk.filter(Files::isRegularFile).forEach(files::add);
                    }
                }
            }
            files.sort(Path::compareTo);
            for (Path file : files) {
                String relative = null;
                for (Path directory : directories) {
                    if (file.startsWith(directory)) {
                        relative = directory.relativize(file).toString()
                                .replace('\\', '/');
                        break;
                    }
                }
                java.util.zip.ZipEntry entered = new java.util.zip.ZipEntry(
                        relative == null ? file.getFileName().toString() : relative);
                entered.setTime(315532800000L);
                zip.putNextEntry(entered);
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
        try {
            Files.move(temporary, jar, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, jar,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        context.logger().debug(context.texts().classesPackagedForD8(
                jar.getFileName().toString()));
        return jar;
    }
}

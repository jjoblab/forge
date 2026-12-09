package jo.forge.engine.pipeline.android;

import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.pipeline.java.ModuleAbi;
import jo.forge.engine.pipeline.java.SuperclassSwap;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Tâche {@code <module>:hiltJavaCompileDebug} (le nom du plugin Hilt, D-44) : la transformation POST-COMPILATION de
 * Hilt (décision D-29) — le rôle du plugin Gradle de Hilt, réécrit pour le
 * moteur : les superclasses des classes {@code @AndroidEntryPoint} et
 * {@code @HiltAndroidApp} sont permutées vers les bases {@code Hilt_} que le
 * processeur a GÉNÉRÉES en source (compilées par les tâches de compilation
 * dans le répertoire de classes du module).
 *
 * <p><b>Pourquoi la tâche existe</b> : le processeur hilt (chemin
 * {@code ksp}) génère les classes {@code Hilt_} mais NE TOUCHE PAS aux
 * classes annotées — c'est le plugin Gradle qui, chez la référence, permute
 * la superclasse PAR BYTECODE. Sans cette permutation, l'application compile
 * et l'injection n'arrive JAMAIS ({@code @Inject} à null) — un échec
 * silencieux ; poser l'option
 * {@code disableAndroidSuperclassValidation} sans la réécrire échangerait un
 * échec de build contre ce silence (l'écriture de D-28, tenue ici).</p>
 *
 * <p><b>Une COPIE, jamais en place</b> : la sortie de compilation
 * ({@code <module>/build/classes}) reste INTACTE — c'est l'oracle
 * d'empreinte des tâches de compilation. La tâche copie l'arbre vers
 * {@code build/<module>/classes-hilt} ({@link ProjectLayout#classesHiltDir})
 * et ne réécrit QUE dans la copie : la permutation ({@link SuperclassSwap})
 * ajoute au pool de constantes l'entrée {@code CONSTANT_Class} de la base
 * Hilt_ et redirige, dans les constructeurs, les
 * {@code invokespecial AncienneBase.<init>} vers
 * {@code Hilt_Base.<init>} — le vérificateur de la JVMS refuse le seul
 * échange d'attribut {@code super_class} (constat mesuré : {@code
 * VerifyError: Bad <init> method call}).</p>
 *
 * <p><b>L'activation est une sonde</b> (motif du plugin Compose) : la tâche
 * n'existe que si un artefact hilt est sur le chemin de processeurs KSP du
 * module ({@code ksp 'com.google.dagger:hilt-compiler:…'} —
 * {@link #onPath(ForgeModule)}) — AUCUNE configuration à exiger de
 * l'utilisateur. Le dexeur, le jar et les consommateurs aval collectent la
 * COPIE ({@link #classesEffective(ProjectLayout, ForgeModule)}) quand la
 * sonde dit oui.</p>
 *
 * <p><b>Entrées de l'oracle</b> : le répertoire de classes du module
 * (contenu haché — annotées et bases générées comprises), la liste des
 * processeurs KSP (retirer hilt retire la tâche du graphe). Sortie : la
 * copie réécrite.</p>
 */
public final class RewriteHiltTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "1";

    private final ForgeModule module;
    private final ProjectLayout layout;

    /**
     * Crée la tâche.
     *
     * @param module module concerné.
     * @param layout disposition du projet.
     */
    public RewriteHiltTask(ForgeModule module, ProjectLayout layout) {
        this.module = module;
        this.layout = layout;
    }

    /**
     * Le nom de la tâche d'un module.
     *
     * @param moduleName nom du module.
     * @return {@code <module>:hiltJavaCompileDebug}.
     */
    public static String taskName(String moduleName) {
        return moduleName + ":hiltJavaCompileDebug";
    }

    /**
     * La sonde d'activation : un artefact hilt est-il sur le chemin de
     * processeurs KSP du module ? ({@code hilt-compiler},
     * {@code hilt-android-compiler}…) — le motif du plugin Compose : aucune
     * configuration à exiger de l'utilisateur, la présence du processeur EST
     * la promesse de la réécriture.
     *
     * @param module le module.
     * @return vrai si la réécriture s'applique.
     */
    public static boolean onPath(ForgeModule module) {
        for (String coordinate : module.kspProcessors()) {
            // g:a:v — le nom d'artefact porte « hilt » (hilt-compiler,
            // hilt-android-compiler, hilt-compiler-…).
            String[] segments = coordinate.split(":");
            if (segments.length >= 2 && segments[1].contains("hilt")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Les répertoires de classes EFFECTIFS d'un module pour tout consommateur
     * aval (dexeur, jar, compilation des frères) : la COPIE réécrite quand
     * Hilt y est actif, les sorties de compilation SINON — Java et Kotlin,
     * répertoires distincts (D9), classpath commun.
     *
     * @param layout disposition du projet.
     * @param module module producteur des classes.
     * @return les répertoires que les consommateurs collectent.
     */
    public static List<Path> classesEffective(ProjectLayout layout, ForgeModule module) {
        return onPath(module)
                ? List.of(layout.classesHiltDir(module.name()))
                : layout.classesMainDirs(module.name());
    }

    @Override
    public String name() {
        return taskName(module.name());
    }

    @Override
    public List<String> dependencies() {
        // D-44 : le nom suit le TYPE du module (AGP pour un module Android).
        return List.of(module.compileTaskName());
    }

    @Override
    public TaskIO io() {
        return new TaskIO(List.of(), layout.classesMainDirs(module.name()),
                java.util.Map.of(
                        "processors", String.join("|", module.kspProcessors()),
                        "transform", "hilt-superclass"),
                List.of(layout.classesHiltDir(module.name())), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        Path copy = layout.classesHiltDir(module.name());
        // La copie est REFAITE à chaque passage : un arbre propre (un
        // processeur retiré ne laisse pas de classe réécrite orpheline).
        effacer(copy);
        Files.createDirectories(copy);
        // D9 : les DEUX langages du module — Java et Kotlin, répertoires
        // distincts — fusionnent dans la copie réécrite (un seul répertoire
        // pour le dexeur et le jar). La base Hilt_ générée peut vivre dans
        // l'AUTRE langage que sa classe d'entrée (un @AndroidEntryPoint
        // Kotlin, une base générée Java) : la garde cherche dans l'UNION.
        List<Path> classesAll = new ArrayList<>();
        for (Path source : layout.classesMainDirs(module.name())) {
            if (!Files.isDirectory(source)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(source)) {
                walk.filter(Files::isRegularFile)
                        .filter(file -> file.toString().endsWith(".class"))
                        .forEach(classesAll::add);
            }
        }
        classesAll.sort(Comparator.comparing(Path::toString));
        List<Entry> entries = new ArrayList<>();
        for (Path file : classesAll) {
            Path source = holderOf(file);
            SuperclassSwap.ClassInfo info = SuperclassSwap.read(file);
            Path target = copy.resolve(source.relativize(file));
            Files.createDirectories(target.getParent());
            if (!info.entryHilt()) {
                Files.copy(file, target);
                continue;
            }
            String base = baseHilt(info.thisClass());
            // La base générée DOIT être dans la sortie compilée : le
            // processeur l'a écrite en source, les compilations l'ont
            // compilée — dans l'un OU l'autre langage. Son absence est un
            // échec HONNÊTE (le processeur n'est pas passé, ou l'annotation
            // n'est pas un point d'entrée supporté) — jamais un
            // NoClassDefFoundError nu à l'exécution.
            String suffix = base + ".class";
            if (classesAll.stream().noneMatch(c -> c.toString().endsWith(suffix))) {
                throw new IllegalStateException(context.texts()
                        .hiltBaseMissing(module.name(),
                                info.thisClass().replace('/', '.'), base));
            }
            entries.add(new Entry(file, target, base));
        }
        if (entries.isEmpty()) {
            // Chantier 3 : même sans réécriture, la COPIE est le monde
            // EFFECTIF des consommateurs — son ABI est celle qu'ils voient.
            ModuleAbi.writeIfChanged(layout.moduleAbiFile(module.name()),
                    List.of(copy));
            return;
        }
        context.logger().info(context.texts()
                .hiltRewriteDetail(module.name(), entries.size()));
        context.progress(context.texts()
                .hiltRewriteDetail(module.name(), entries.size()));
        for (Entry entry : entries) {
            context.checkCancelled();
            SuperclassSwap.rewrite(entry.source(), entry.target(), entry.base());
        }
        // Chantier 3 : l'ABI du monde EFFECTIF (la copie réécrite) — c'est
        // ELLE que les consommateurs hashent (le pacte du chantier 3) ; elle
        // remplace celle que les compilations ont écrite sur les classes
        // brutes, SI elle change seulement (la date du fichier est l'entrée
        // de leurs oracles).
        ModuleAbi.writeIfChanged(layout.moduleAbiFile(module.name()),
                List.of(copy));
    }

    /**
     * Le répertoire PORTEUR d'une classe (D9) : Java ou Kotlin, selon celui
     * qui la contient — le nom d'entrée dans la copie s'y relativise.
     */
    private Path holderOf(Path file) {
        for (Path source : layout.classesMainDirs(module.name())) {
            if (file.startsWith(source)) {
                return source;
            }
        }
        return layout.classesJavaDir(module.name());
    }

    /** Une classe annotée à réécrire : son original, sa copie, sa base Hilt_. */
    private record Entry(Path source, Path target, String base) {
    }

    /**
     * Le nom interne de la base Hilt_ d'une classe : même paquet, préfixe
     * {@code Hilt_} du nom simple ({@code demo/MyActivity} →
     * {@code demo/Hilt_MyActivity} — la convention du processeur hilt).
     */
    private static String baseHilt(String internalName) {
        int slash = internalName.lastIndexOf('/');
        String pkg = slash < 0 ? "" : internalName.substring(0, slash + 1);
        String simple = slash < 0 ? internalName : internalName.substring(slash + 1);
        return pkg + "Hilt_" + simple;
    }

    /** Vide un répertoire s'il existe (une classe retirée ne laisse pas d'orphelin). */
    private static void effacer(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException impossible) {
                            throw new IllegalStateException(p.toString(), impossible);
                        }
                    });
        }
    }
}

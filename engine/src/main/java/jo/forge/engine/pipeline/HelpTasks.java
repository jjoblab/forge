package jo.forge.engine.pipeline;

import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.model.ModuleDependency;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.text.Texts;

import java.util.List;

/**
 * Les TÂCHES D'AIDE de Gradle (D-44, protocole 17) : {@code help},
 * {@code tasks}, {@code projects}, {@code properties}, {@code dependencies}
 * — des rapports, exécutés SEULS comme Gradle ({@code gradlew tasks} ne
 * construit rien). Le moteur est la source de vérité du répertoire et du
 * modèle (D-22, D-23) : c'est lui qui compose ces rapports, la coquille les
 * affiche comme ses autres sorties.
 *
 * <p>Chaque tâche vit UNE exécution : son journal LIFECYCLE porte le
 * rapport complet (la console les affiche sous sa ligne de tâche, comme
 * Gradle affiche {@code help} sous la sienne). {@code dependencyInsight}
 * n'est PAS livré : il exige un argument de requête
 * ({@code --dependency <nom>}) que le protocole ne porte pas encore —
 * l'écart est consigné dans limites-et-suite.md.</p>
 */
public final class HelpTasks {

    /** Le nom de la tâche d'aide ({@code gradlew help}). */
    public static final String HELP = "help";

    /** Le nom du répertoire des tâches ({@code gradlew tasks}). */
    public static final String TASKS = "tasks";

    /** Le nom de la liste des projets ({@code gradlew projects}). */
    public static final String PROJECTS = "projects";

    /** Le nom des propriétés ({@code gradlew properties}). */
    public static final String PROPERTIES = "properties";

    /** Le nom de l'arbre des dépendances ({@code gradlew dependencies}). */
    public static final String DEPENDENCIES = "dependencies";

    private HelpTasks() {
    }

    /**
     * Le nom demandé est-il une tâche d'aide ? (le chemin Gradle
     * {@code :tasks} est accepté, la casse est celle de Gradle.)
     *
     * @param asked le nom demandé (éventuellement préfixé du chemin).
     * @return vrai pour l'une des cinq tâches d'aide.
     */
    public static boolean isHelpTask(String asked) {
        String bare = asked.startsWith(":") ? asked.substring(1) : asked;
        return switch (bare) {
            case HELP, TASKS, PROJECTS, PROPERTIES, DEPENDENCIES -> true;
            default -> false;
        };
    }

    /**
     * La tâche d'aide demandée — elle s'exécute SEULE (le geste de Gradle :
     * {@code gradlew tasks} ne construit rien).
     *
     * @param asked    le nom demandé (une des cinq, chemin accepté).
     * @param model    le modèle du projet (rapports projects/properties/
     *                 dependencies).
     * @param concrete les tâches concrètes (le répertoire de {@code tasks}).
     * @param texts    la langue des entêtes.
     * @return la tâche d'aide, jamais nulle (l'appelant a vérifié
     *         {@link #isHelpTask}).
     */
    public static Task of(String asked, ForgeModel model, List<Task> concrete,
                          Texts texts) {
        String bare = asked.startsWith(":") ? asked.substring(1) : asked;
        return new Task() {
            @Override
            public String name() {
                return bare;
            }

            @Override
            public List<String> dependencies() {
                return List.of();
            }

            @Override
            public void execute(TaskContext context) {
                TaskLoggerOfHelp report = new TaskLoggerOfHelp(context);
                switch (bare) {
                    case HELP -> report.line(texts.helpWelcome());
                    case TASKS -> reportTasks(report, concrete, texts);
                    case PROJECTS -> reportProjects(report, model, texts);
                    case PROPERTIES -> reportProperties(report, model, texts);
                    case DEPENDENCIES -> reportDependencies(report, model, texts);
                    default -> throw new IllegalStateException(bare);
                }
            }
        };
    }

    /** Le puits de rapport : chaque ligne part au niveau LIFECYCLE. */
    private record TaskLoggerOfHelp(TaskContext context) {

        void line(String text) {
            context.logger().lifecycle(text);
        }
    }

    /** Le rapport {@code tasks} : le répertoire, groupé comme Gradle. */
    private static void reportTasks(TaskLoggerOfHelp report,
                                    List<Task> concrete, Texts texts) {
        report.line(texts.tasksHeader());
        List<jo.forge.api.TaskDescription> directory =
                LifecycleTasks.descriptors(concrete);
        String group = null;
        for (jo.forge.api.TaskDescription descriptor : directory) {
            if (!descriptor.group().equals(group)) {
                group = descriptor.group();
                report.line("");
                report.line(group);
                report.line("-".repeat(group.length()));
            }
            report.line(descriptor.name() + (descriptor.lifecycle()
                    ? " (lifecycle)" : "")
                    + (descriptor.description().isBlank()
                            ? "" : " - " + descriptor.description()));
        }
    }

    /** Le rapport {@code projects} : les modules, leur type. */
    private static void reportProjects(TaskLoggerOfHelp report,
                                        ForgeModel model, Texts texts) {
        report.line(texts.projectsHeader());
        for (ForgeModule module : model.modules()) {
            report.line(":" + module.name() + "  (" + module.type().wireName()
                    + (module.isKotlin() ? ", kotlin" : ", java") + ")");
        }
    }

    /** Le rapport {@code properties} : la racine, les dépôts, les modules. */
    private static void reportProperties(TaskLoggerOfHelp report,
                                          ForgeModel model, Texts texts) {
        report.line(texts.propertiesHeader());
        for (String repository : model.repositories()) {
            report.line("  repository: " + repository);
        }
        for (ForgeModule module : model.modules()) {
            report.line("  :" + module.name() + ":type = "
                    + module.type().wireName());
            report.line("  :" + module.name() + ":language = "
                    + (module.isKotlin() ? "kotlin" : "java"));
            report.line("  :" + module.name() + ":dependencies = "
                    + module.dependencies().size());
        }
    }

    /** Le rapport {@code dependencies} : les dépendances DÉCLARÉES par
     *  module (l'arbre RÉSOLU vit dans la tâche resolveDependencies —
     *  l'écart est dit dans l'entête). */
    private static void reportDependencies(TaskLoggerOfHelp report,
                                            ForgeModel model, Texts texts) {
        report.line(texts.dependenciesHeader());
        for (ForgeModule module : model.modules()) {
            report.line("");
            report.line(":" + module.name());
            for (ModuleDependency dependency : module.dependencies()) {
                if (dependency instanceof ModuleDependency.ProjectDependency project) {
                    report.line("  +--- project :" + project.module() + " ("
                            + project.scope().wireName() + ")");
                } else if (dependency instanceof
                        ModuleDependency.MavenDependency maven) {
                    report.line("  +--- " + maven.coordinate() + " ("
                            + maven.scope().wireName() + ")");
                }
            }
        }
    }
}

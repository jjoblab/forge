package jo.forge.api;

/**
 * Notification moteur → coquille (protocole 15, trame {@code WORKSPACE_CHANGED},
 * SANS réponse) : ce qui a changé dans un module à l'issue d'un build ou d'un
 * sync — le pont {@code :forge-bridge} reconfigure À CHAUD le seul module
 * touché, sans réinitialiser sa session LSP (sémantique « remplacer tout »
 * déjà verrouillée : configuration identique = aucun effet).
 *
 * <p>Les natures de changement suivent les tâches qui ont RÉELLEMENT tourné
 * (état autre qu'À JOUR) : la résolution → classpath, les générations →
 * sources générées, l'import → modèle, la chaîne android → android.</p>
 *
 * @param projectRoot la racine du projet concerné.
 * @param module      le module concerné.
 * @param what        la nature du changement : {@code classpath},
 *                    {@code generatedSources}, {@code model}, {@code android}.
 */
public record WorkspaceChanged(String projectRoot, String module, String what) {

    /** La résolution a tourné : le classpath du module a pu changer. */
    public static final String WHAT_CLASSPATH = "classpath";

    /** Une génération a tourné : les sources générées du module ont pu changer. */
    public static final String WHAT_GENERATED_SOURCES = "generatedSources";

    /** Le modèle a été relu : modules, racines, options ont pu changer. */
    public static final String WHAT_MODEL = "model";

    /** La chaîne android a tourné : ressources, manifeste, R ont pu changer. */
    public static final String WHAT_ANDROID = "android";

    public WorkspaceChanged {
        if (projectRoot == null) {
            projectRoot = "";
        }
        if (module == null || module.isBlank()) {
            throw new IllegalArgumentException("Module absent");
        }
        if (what == null || what.isBlank()) {
            throw new IllegalArgumentException("Nature du changement absente");
        }
    }
}

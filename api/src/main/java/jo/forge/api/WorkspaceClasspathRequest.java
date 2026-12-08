package jo.forge.api;

/**
 * Requête du classpath ordonné d'un module pour une portée (protocole 15, trame
 * {@code WORKSPACE_CLASSPATH}).
 *
 * <p>Les portées suivent les fichiers de résolution du moteur : {@code compile}
 * (le classpath de compilation), {@code test} (les tests), {@code ksp} (les
 * processeurs KSP et leurs dépendances) et {@code processors} (les processeurs
 * d'annotations Java). La réponse porte les entrées DANS L'ORDRE, leur sha256
 * (l'empreinte de contenu du résolveur Kotlin, lot 1 du plan d'espace de travail (code-lsp historique)) et le
 * répertoire d'explosion des AAR.</p>
 *
 * @param projectRoot la racine du projet.
 * @param module      le nom du module.
 * @param scope       la portée : {@code compile}, {@code test}, {@code ksp} ou
 *                    {@code processors}.
 */
public record WorkspaceClasspathRequest(String projectRoot, String module,
                                        String scope) {

    /** La portée de compilation (classpath.json). */
    public static final String SCOPE_COMPILE = "compile";

    /** La portée de test (classpath-test.json). */
    public static final String SCOPE_TEST = "test";

    /** La portée KSP (classpath-ksp.json). */
    public static final String SCOPE_KSP = "ksp";

    /** La portée des processeurs d'annotations (classpath-processors.json). */
    public static final String SCOPE_PROCESSORS = "processors";

    public WorkspaceClasspathRequest {
        if (projectRoot == null || projectRoot.isBlank()) {
            throw new IllegalArgumentException("Racine du projet absente");
        }
        if (module == null || module.isBlank()) {
            throw new IllegalArgumentException("Module absent");
        }
        scope = scope == null ? SCOPE_COMPILE : scope;
    }
}

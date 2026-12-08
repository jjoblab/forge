package jo.forge.api;

/**
 * Requête de préparation de l'espace de travail (protocole 15, trame
 * {@code WORKSPACE_PREPARE}) : exécuter UNIQUEMENT les générations utiles à
 * l'éditeur — résolution des dépendances (AAR explosés, R.txt compris),
 * BuildConfig, ViewBinding, KSP, réécriture Hilt — SANS compilation ni dex.
 *
 * <p>C'est la demande d'OUVERTURE d'un projet côté éditeur (lot 2 du plan
 * d'espace de travail — code-lsp historique : « demander workspace/prepare pour que R, BuildConfig, ViewBinding
 * et les sources KSP existent dès l'ouverture »). La réponse liste les racines
 * générées, par module.</p>
 *
 * @param projectRoot la racine du projet.
 * @param module      le SEUL module à préparer ; vide ou null : TOUS les
 *                    modules (l'ouverture d'un projet prépare tout).
 */
public record WorkspacePrepareRequest(String projectRoot, String module) {

    public WorkspacePrepareRequest {
        if (projectRoot == null || projectRoot.isBlank()) {
            throw new IllegalArgumentException("Racine du projet absente");
        }
        module = module == null ? "" : module;
    }

    /** La préparation porte-t-elle sur TOUS les modules ? */
    public boolean allModules() {
        return module == null || module.isBlank();
    }
}

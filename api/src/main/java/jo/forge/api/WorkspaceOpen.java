package jo.forge.api;

/**
 * Requête d'ouverture de l'espace de travail d'un projet (protocole 15, trame
 * {@code WORKSPACE_OPEN}) : la LECTURE du modèle VU PAR L'ÉDITEUR — jamais un
 * build.
 *
 * <p>Le destinataire premier est le consommateur d'espace de travail (pont :forge-bridge, code-lsp historique)
 * (chantier 8 de la feuille de route, lot 2 du plan jumeau) : il nourrit le
 * routeur fichier → module de lspjava, les sessions de lspkotlin et les racines
 * de lspxml. La réponse ({@code WORKSPACE_MODEL}) porte les modules, leurs
 * racines de sources — GÉNÉRÉES comprises — le niveau Java, la présence de
 * Compose et les écarts d'import.</p>
 *
 * @param projectRoot la racine du projet (chemin absolu).
 */
public record WorkspaceOpen(String projectRoot) {

    public WorkspaceOpen {
        if (projectRoot == null || projectRoot.isBlank()) {
            throw new IllegalArgumentException("Racine du projet absente");
        }
    }
}

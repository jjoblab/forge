package jo.forge.api;

import java.util.List;

/**
 * Notification moteur → coquille (protocole 15, trame {@code WORKSPACE_DIAGNOSTICS},
 * SANS réponse) : les diagnostics d'un build GROUPÉS PAR FICHIER.
 *
 * <p>À l'issue d'un build, le moteur regroupe les diagnostics émis par fichier
 * — le pont relaie chaque groupe au serveur LSP du langage concerné comme
 * diagnostics de build (l'éditeur les affiche dans ses onglets de problèmes).</p>
 *
 * @param projectRoot la racine du projet.
 * @param file        le fichier (chemin absolu) ; vide pour un diagnostic sans
 *                    fichier (l'outil même, ex. un échec réseau).
 * @param diagnostics les diagnostics du fichier ; jamais nul.
 */
public record WorkspaceDiagnosticsBuild(String projectRoot, String file,
                                        List<WorkspaceDiagnostic> diagnostics) {

    public WorkspaceDiagnosticsBuild {
        if (projectRoot == null) {
            projectRoot = "";
        }
        file = file == null ? "" : file;
        diagnostics = diagnostics == null ? List.of()
                : List.copyOf(diagnostics);
    }
}

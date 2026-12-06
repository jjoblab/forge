package jo.forge.api;

import java.util.List;

/**
 * Réponse du moteur à une analyse Kotlin (protocole 15, trame
 * {@code WORKSPACE_KOTLIN_ANALYSIS}) : les diagnostics K2, la version du
 * document ANALYSÉ (un document qui a bougé côté éditeur rend la réponse
 * périmée) et la mesure de la voie.
 *
 * @param projectRoot     la racine demandée (renvoyée telle quelle).
 * @param module          le module analysé.
 * @param documentVersion la version du document ANALYSÉ (celle de la requête).
 * @param diagnostics     les diagnostics K2 ; vide pour une compilation sans
 *                        erreur ni avertissement.
 * @param durationMs      la durée de l'analyse côté moteur.
 * @param recompiledFiles les fichiers réellement recompilés (l'incrément).
 * @param warm            vrai si le TRAVAILLEUR CHAUD a servi l'analyse ;
 *                        faux : repli complet (dit, jamais caché).
 * @param available       le chemin d'analyse est-il disponible (compilateur
 *                        Kotlin livré) ; faux : {@code diagnostics} porte un
 *                        diagnostic honnête qui le dit.
 */
public record WorkspaceKotlinAnalysis(String projectRoot, String module,
                                      long documentVersion,
                                      List<WorkspaceDiagnostic> diagnostics,
                                      long durationMs, int recompiledFiles,
                                      boolean warm, boolean available) {

    public WorkspaceKotlinAnalysis {
        if (projectRoot == null) {
            projectRoot = "";
        }
        module = module == null ? "" : module;
        diagnostics = diagnostics == null ? List.of()
                : List.copyOf(diagnostics);
    }
}

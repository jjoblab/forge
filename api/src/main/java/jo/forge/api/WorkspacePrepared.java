package jo.forge.api;

import java.util.List;

/**
 * Réponse du moteur à une préparation d'espace de travail (protocole 15, trame
 * {@code WORKSPACE_PREPARED}) : les racines générées par module, une fois les
 * générations SEULES exécutées (jamais de compilation, jamais de dex).
 *
 * @param projectRoot la racine demandée (renvoyée telle quelle).
 * @param prepared    les modules préparés (un par module demandé) ; jamais nul.
 * @param durationMs  la durée de la préparation (mesurée côté moteur).
 * @param success     la préparation a-t-elle réussi (toutes les tâches de
 *                    génération) ; faux : {@code failures} dit lesquelles.
 * @param failures    les tâches de génération en échec (noms) ; vide si
 *                    succès.
 */
public record WorkspacePrepared(String projectRoot,
                                List<WorkspacePreparedModule> prepared,
                                long durationMs, boolean success,
                                List<String> failures) {

    public WorkspacePrepared {
        if (projectRoot == null) {
            projectRoot = "";
        }
        prepared = prepared == null ? List.of() : List.copyOf(prepared);
        failures = failures == null ? List.of() : List.copyOf(failures);
    }
}

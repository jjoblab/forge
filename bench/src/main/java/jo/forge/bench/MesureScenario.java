package jo.forge.bench;

import java.util.Map;

/**
 * La mesure d'UN scénario sur UN projet — l'atome des rapports du banc
 * (chantier 0).
 *
 * @param projet    le projet d'exemple construit.
 * @param scenario  le scénario exécuté.
 * @param succes    le build a-t-il réussi.
 * @param durationMs   la durée totale du build.
 * @param taches    les tâches vues (état, durée, compteurs), par nom.
 * @param downloadedBytes les octets reçus du réseau pendant le build.
 * @param enginePeakMb le pic mémoire échantillonné du moteur (Mo, -1 si /proc muet).
 * @param childPeaksSumMb la somme des pics des enfants (Mo, -1 si /proc muet).
 * @param failureDetail le message d'échec (vide si réussite).
 */
public record MesureScenario(String project, CodeScenario scenario, boolean success,
                             long durationMs, Map<String, MeasuredTask> tasks,
                             long downloadedBytes, long enginePeakMb,
                             long childPeaksSumMb, String failureDetail) {

    /** Une tâche mesurée : état, durée, compteurs. */
    public record MeasuredTask(String state, long durationMs, Map<String, Long> counters) {
    }

    /** Le rapport complet d'une exécution du banc. */
    public record Report(String device, String dateIso, String engineVersion,
                          java.util.List<MesureScenario> measurements) {
    }
}

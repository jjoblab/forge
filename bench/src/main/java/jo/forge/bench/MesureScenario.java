package jo.forge.bench;

import java.util.Map;

/**
 * La mesure d'UN scénario sur UN projet — l'atome des rapports du banc
 * (chantier 0).
 *
 * @param projet    le projet d'exemple construit.
 * @param scenario  le scénario exécuté.
 * @param succes    le build a-t-il réussi.
 * @param dureeMs   la durée totale du build.
 * @param taches    les tâches vues (état, durée, compteurs), par nom.
 * @param octetsTelecharges les octets reçus du réseau pendant le build.
 * @param picMoteurMo le pic mémoire échantillonné du moteur (Mo, -1 si /proc muet).
 * @param sommePicsEnfantsMo la somme des pics des enfants (Mo, -1 si /proc muet).
 * @param detailEchec le message d'échec (vide si réussite).
 */
public record MesureScenario(String projet, CodeScenario scenario, boolean succes,
                             long dureeMs, Map<String, TacheMesuree> taches,
                             long octetsTelecharges, long picMoteurMo,
                             long sommePicsEnfantsMo, String detailEchec) {

    /** Une tâche mesurée : état, durée, compteurs. */
    public record TacheMesuree(String etat, long dureeMs, Map<String, Long> compteurs) {
    }

    /** Le rapport complet d'une exécution du banc. */
    public record Rapport(String appareil, String dateIso, String versionMoteur,
                          java.util.List<MesureScenario> mesures) {
    }
}

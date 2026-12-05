package jo.forge.bench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * La comparaison CI du banc (chantier 0) : chaque scénario mesuré contre la
 * RÉFÉRENENCE commise dans {@code bench/resultats/reference-ci.json} — une
 * régression de plus de {@value #TOLERANCE_POURCENT} % de la durée échoue le
 * job (l'alerte demandée par la feuille de route : une amélioration passe
 * sans bruit, une régression ne passe jamais inaperçue).
 *
 * <p>La référence se régénère sur le MATÉRIEL DE LA CI (job manuel
 * {@code bench-baseline} de {@code ci.yml}) : une référence mesurée ailleurs
 * comparerait des machines, pas des builds. Sans référence, le job compare
 * rien et le dit — il ne devine pas.</p>
 */
public final class Comparaison {

    /** La tolérance de régression sur la durée d'un scénario (%). */
    public static final int TOLERANCE_POURCENT = 20;

    /**
     * Le plancher d'écart ABSOLU sous lequel un écart relatif ne fait pas
     * échouer le job (mesuré sur la CI de GitHub, exécutants partagés :
     * multi-modules-java S3 a rendu 60, 141, 154 puis 246 ms d'un run à
     * l'autre SUR LE MÊME CODE — et kotlin-hilt S4 5,2 à 10,3 s selon
     * l'heure du run). Sous quelques centaines de millisecondes, un seuil
     * relatif de 20 % mesure la charge de la machine, pas le build :
     * l'écart se VOIT (verdict « bruit ») mais n'alerte pas.
     */
    public static final long PLANCHER_ECART_MS = 400;

    private Comparaison() {
    }

    /** Le résultat de la comparaison : lignes à afficher, régressions trouvées. */
    public record Verdict(List<String> lignes, List<String> regressions,
                          int comparees, int ignorees) {

        /** Vrai si au moins une régression dépasse la tolérance. */
        public boolean enEchec() {
            return !regressions.isEmpty();
        }
    }

    /**
     * Compare les mesures d'une exécution à la référence.
     *
     * @param reference la référence (rapport relu de reference-ci.json).
     * @param mesures   les mesures de l'exécution courante.
     * @return le verdict (jamais null).
     */
    public static Verdict comparer(MesureScenario.Rapport reference,
                                   List<MesureScenario> mesures) {
        // La référence indexe par « projet Scode » : lecture rapide, doublons interdits.
        Map<String, Long> dureesReference = new LinkedHashMap<>();
        for (MesureScenario mesure : reference.mesures()) {
            if (mesure.succes()) {
                dureesReference.put(cle(mesure), mesure.dureeMs());
            }
        }
        List<String> lignes = new ArrayList<>();
        List<String> regressions = new ArrayList<>();
        int comparees = 0;
        int ignorees = 0;
        lignes.add("| Projet | Scénario | Référence | Mesuré | Écart | Verdict |");
        lignes.add("|---|---|---|---|---|---|");
        for (MesureScenario mesure : mesures) {
            String cle = cle(mesure);
            Long dureeReference = dureesReference.get(cle);
            if (dureeReference == null) {
                ignorees++;
                lignes.add("| " + mesure.projet() + " | " + mesure.scenario().name()
                        + " | — (absente de la référence) | " + mesure.dureeMs()
                        + " ms | — | ignoré |");
                continue;
            }
            if (!mesure.succes()) {
                // Un scénario qui ÉCHOUE est déjà un échec du job (code 2) :
                // la comparaison ne le compte pas comme « régression ».
                ignorees++;
                lignes.add("| " + mesure.projet() + " | " + mesure.scenario().name()
                        + " | " + dureeReference + " ms | ÉCHEC | — | échec |");
                continue;
            }
            comparees++;
            long ecart = mesure.dureeMs() - dureeReference;
            double pourcent = dureeReference == 0 ? 0
                    : ecart * 100.0 / dureeReference;
            boolean auDelaTolerance = pourcent > TOLERANCE_POURCENT;
            boolean sousPlancher = ecart <= PLANCHER_ECART_MS;
            boolean regression = auDelaTolerance && !sousPlancher;
            String verdict;
            if (regression) {
                verdict = "RÉGRESSION (+" + String.format("%.0f", pourcent) + " %)";
                regressions.add(mesure.projet() + " " + mesure.scenario().name()
                        + " : " + dureeReference + " ms → " + mesure.dureeMs()
                        + " ms (+" + String.format("%.0f", pourcent) + " %, tolérance "
                        + TOLERANCE_POURCENT + " %)");
            } else if (auDelaTolerance && sousPlancher) {
                // L'écart dépasse la tolérance RELATIVE mais reste sous le
                // plancher ABSOLU : la variance d'un exécutant partagé, pas
                // une régression du build — il se voit, il n'alerte pas.
                verdict = "bruit (+" + String.format("%.0f", pourcent)
                        + " %, sous le plancher de " + PLANCHER_ECART_MS + " ms)";
            } else {
                verdict = String.format("%+.0f %%", pourcent);
            }
            lignes.add("| " + mesure.projet() + " | " + mesure.scenario().name() + " | "
                    + dureeReference + " ms | " + mesure.dureeMs() + " ms | "
                    + String.format("%+.0f %%", pourcent) + " | " + verdict + " |");
        }
        return new Verdict(lignes, regressions, comparees, ignorees);
    }

    private static String cle(MesureScenario mesure) {
        return mesure.projet() + " " + mesure.scenario().name();
    }
}

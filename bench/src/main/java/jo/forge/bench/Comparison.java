package jo.forge.bench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * La comparaison CI du banc (chantier 0) : chaque scénario mesuré contre la
 * RÉFÉRENENCE commise dans {@code bench/results/reference-ci.json} — une
 * régression de plus de {@value #TOLERANCE_POURCENT} % de la durée échoue le
 * job (l'alerte demandée par la feuille de route : une amélioration passe
 * sans bruit, une régression ne passe jamais inaperçue).
 *
 * <p>La référence se régénère sur le MATÉRIEL DE LA CI (job manuel
 * {@code bench-baseline} de {@code ci.yml}) : une référence mesurée ailleurs
 * comparerait des machines, pas des builds. Sans référence, le job compare
 * rien et le dit — il ne devine pas.</p>
 */
public final class Comparison {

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
    public static final long DEVIATION_FLOOR_MS = 400;

    private Comparison() {
    }

    /** Le résultat de la comparaison : lignes à afficher, régressions trouvées. */
    public record Verdict(List<String> lines, List<String> regressions,
                          int compared, int ignored) {

        /** Vrai si au moins une régression dépasse la tolérance. */
        public boolean failed() {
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
    public static Verdict compare(MesureScenario.Report reference,
                                   List<MesureScenario> measurements) {
        // La référence indexe par « projet Scode » : lecture rapide, doublons interdits.
        Map<String, Long> referenceDurations = new LinkedHashMap<>();
        for (MesureScenario measurement : reference.measurements()) {
            if (measurement.success()) {
                referenceDurations.put(key(measurement), measurement.durationMs());
            }
        }
        List<String> lines = new ArrayList<>();
        List<String> regressions = new ArrayList<>();
        int compared = 0;
        int ignored = 0;
        lines.add("| Projet | Scénario | Référence | Mesuré | Écart | Verdict |");
        lines.add("|---|---|---|---|---|---|");
        for (MesureScenario measurement : measurements) {
            String key = key(measurement);
            Long referenceDuration = referenceDurations.get(key);
            if (referenceDuration == null) {
                ignored++;
                lines.add("| " + measurement.project() + " | " + measurement.scenario().name()
                        + " | — (absente de la référence) | " + measurement.durationMs()
                        + " ms | — | ignoré |");
                continue;
            }
            if (!measurement.success()) {
                // Un scénario qui ÉCHOUE est déjà un échec du job (code 2) :
                // la comparaison ne le compte pas comme « régression ».
                ignored++;
                lines.add("| " + measurement.project() + " | " + measurement.scenario().name()
                        + " | " + referenceDuration + " ms | ÉCHEC | — | échec |");
                continue;
            }
            compared++;
            long deviation = measurement.durationMs() - referenceDuration;
            double percent = referenceDuration == 0 ? 0
                    : deviation * 100.0 / referenceDuration;
            boolean beyondTolerance = percent > TOLERANCE_POURCENT;
            boolean belowFloor = deviation <= DEVIATION_FLOOR_MS;
            boolean regression = beyondTolerance && !belowFloor;
            String verdict;
            if (regression) {
                verdict = "RÉGRESSION (+" + String.format("%.0f", percent) + " %)";
                regressions.add(measurement.project() + " " + measurement.scenario().name()
                        + " : " + referenceDuration + " ms → " + measurement.durationMs()
                        + " ms (+" + String.format("%.0f", percent) + " %, tolérance "
                        + TOLERANCE_POURCENT + " %)");
            } else if (beyondTolerance && belowFloor) {
                // L'écart dépasse la tolérance RELATIVE mais reste sous le
                // plancher ABSOLU : la variance d'un exécutant partagé, pas
                // une régression du build — il se voit, il n'alerte pas.
                verdict = "bruit (+" + String.format("%.0f", percent)
                        + " %, sous le plancher de " + DEVIATION_FLOOR_MS + " ms)";
            } else {
                verdict = String.format("%+.0f %%", percent);
            }
            lines.add("| " + measurement.project() + " | " + measurement.scenario().name() + " | "
                    + referenceDuration + " ms | " + measurement.durationMs() + " ms | "
                    + String.format("%+.0f %%", percent) + " | " + verdict + " |");
        }
        return new Verdict(lines, regressions, compared, ignored);
    }

    private static String key(MesureScenario measurement) {
        return measurement.project() + " " + measurement.scenario().name();
    }
}

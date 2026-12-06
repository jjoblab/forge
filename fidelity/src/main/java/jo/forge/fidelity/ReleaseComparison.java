package jo.forge.fidelity;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * La comparaison de la VARIANTE RELEASE (chantier 7) : la liste des classes
 * CONSERVÉES par R8 des deux côtés — Gradle (l'AGP du projet) et Forge (le
 * R8 embarqué) — avec une TOLÉRANCE DOCUMENTÉE.
 *
 * <p>Pourquoi une tolérance, et pourquoi sur l'EFFECTIF : R8 est
 * déterministe À VERSION ÉGALE — mêmes règles, mêmes entrées, mêmes octets.
 * Mais les deux côtés ne tournent PAS à version égale : l'AGP du projet
 * emporte SON R8, le moteur embarque le sien (8.5.35), et chaque version
 * affine ses règles intégrées (profilage, desugaring, garder des
 * androidx…). La LISTE EXACTE n'est donc comparable qu'à version égale ;
 * l'EFFECTIF des classes conservées, lui, détecte ce qui compte : une règle
 * consommateur d'AAR oubliée retire des classes entières (des dizaines),
 * une minification manquante en laisse des milliers.</p>
 *
 * <p>La tolérance publiée : l'écart relatif d'effectif reste sous
 * {@link #TOLERANCE_RELATIVE} (5 %). Les classes au même NOM des deux côtés
 * — celles que les règles gardent NOMMÉES (composants du manifeste, enums,
 * Parcelable.CREATOR, vues, sérialiseurs…) — sont comptées et les manquantes
 * LISTÉES dans le détail (l'évidence pour l'analyse humaine, le verdict ne
 * dépend que de l'effectif).</p>
 */
final class ReleaseComparison {

    private ReleaseComparison() {
    }

    /** La tolérance relative d'effectif (5 %) — documentée dans
     *  docs/fidelite.md et docs/limites-et-suite.md. */
    static final double TOLERANCE_RELATIVE = 0.05;

    /** Le verdict quand l'effectif dérive au-delà de la tolérance. */
    static final String ECART = "ÉCART_RELEASE";

    /** Le verdict quand l'effectif tient dans la tolérance. */
    static final String EQUIVALENT = "ÉQUIVALENT_RELEASE";

    /** Le résultat de la comparaison release. */
    record Result(String verdict, int referenceCount, int forgeCount,
                  int commonCount, List<String> missingNamed, String detail) {

        /** La vue JSON (le bloc « release » du projet). */
        java.util.Map<String, Object> json() {
            java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
            map.put("classement", verdict);
            map.put("classesRéférence", referenceCount);
            map.put("classesForge", forgeCount);
            map.put("classesCommunes", commonCount);
            map.put("nomméesManquantes", missingNamed);
            map.put("detail", detail);
            return map;
        }
    }

    /**
     * Compare les listes de classes conservées.
     *
     * @param reference les noms de classes du dex de la référence Gradle.
     * @param forge     les noms de classes du dex de Forge.
     * @return le verdict et le détail.
     */
    static Result compare(Set<String> reference, Set<String> forge) {
        int referenceCount = reference.size();
        int forgeCount = forge.size();
        Set<String> common = new TreeSet<>(reference);
        common.retainAll(forge);
        // Les classes NOMMÉES de la référence absentes de Forge : celles que
        // les règles gardent nommées et que Forge n'a pas gardées —
        // l'évidence première d'une règle manquante (plafonnée au détail).
        Set<String> missing = new TreeSet<>(reference);
        missing.removeAll(forge);
        List<String> missingNamed = new ArrayList<>();
        for (String name : missing) {
            if (missingNamed.size() >= 10) {
                missingNamed.add("…");
                break;
            }
            missingNamed.add(name);
        }
        double relative = referenceCount == 0 ? 1.0
                : Math.abs(forgeCount - referenceCount) / (double) referenceCount;
        boolean within = relative <= TOLERANCE_RELATIVE;
        String detail = referenceCount + " classes conservées (référence) / "
                + forgeCount + " (Forge) — écart relatif "
                + String.format("%.1f", relative * 100) + " % (tolérance "
                + Math.round(TOLERANCE_RELATIVE * 100) + " %, R8 déterministe"
                + " à version égale — les listes exactes diffèrent par"
                + " version, l'effectif est le détecteur)"
                + (missing.isEmpty() ? "" : " ; nommées manquantes : "
                        + String.join(", ", missingNamed));
        return new Result(within ? EQUIVALENT : ECART, referenceCount,
                forgeCount, common.size(), missingNamed, detail);
    }
}

package jo.forge.fidelity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Le classement d'un projet du corpus (chantier 5) — la grille de la feuille
 * de route, plus une classe opérationnelle pour la référence elle-même :
 *
 * <ul>
 *   <li>{@code IDENTIQUE} — aucun écart ;</li>
 *   <li>{@code ÉQUIVALENT} — écarts connus et ACCEPTÉS (fidelity/accepted-deviations.yml) ;</li>
 *   <li>{@code ÉCART} — écart non expliqué (le bug bloquant de l'objectif
 *       « zéro échec silencieux » : Forge a produit un APK différent sans le
 *       dire) ;</li>
 *   <li>{@code NON_PRIS_EN_CHARGE_SIGNALÉ} — Forge a refusé avec un message clair ;</li>
 *   <li>{@code ÉCHEC} — Forge a échoué (build rompu, APK absent) ;</li>
 *   <li>{@code RÉFÉRENCE_EN_ÉCHEC} — GRADLE lui-même n'a pas construit le
 *       projet (projet cassé au commit figé, outil manquant) : Forge ne peut
 *       pas être comparé, la ligne ne compte ni pour ni contre lui.</li>
 * </ul>
 */
public final class Verdicts {

    private Verdicts() {
    }

    /** Une règle d'écart accepté : l'axe et un motif (regex) sur le détail. */
    public record AcceptedDeviation(String axis, String pattern, String reason) {

        /** Vrai si l'écart correspond à cette règle. */
        boolean covers(ApkComparison.Deviation deviation) {
            boolean axisMatches = axis == null || axis.isEmpty()
                    || axis.equals(deviation.axis());
            return axisMatches && (pattern == null || pattern.isEmpty()
                    || Pattern.compile(pattern).matcher(deviation.detail()).find());
        }
    }

    /**
     * Lit {@code fidelity/accepted-deviations.yml} — les écarts CONNUS et acceptés
     * (un motif par ligne d'écart, avec sa raison). Format :
     * {@code - axis: classes} / {@code   pattern: "…"} / {@code   reason: "…"}.
     */
    public static List<AcceptedDeviation> acceptedDeviations(Path file) throws IOException {
        List<AcceptedDeviation> rules = new ArrayList<>();
        if (!Files.isRegularFile(file)) {
            return rules;
        }
        PendingDeviation current = null;
        for (String rawLine : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String line = rawLine.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("- axis:")) {
                if (current != null) {
                    rules.add(current.build());
                }
                current = new PendingDeviation();
                current.axis = value(line);
            } else if (line.startsWith("pattern:")) {
                if (current == null) {
                    throw new IllegalArgumentException("accepted-deviations.yml — motif"
                            + " hors règle : " + line);
                }
                current.pattern = value(line);
            } else if (line.startsWith("reason:")) {
                if (current == null) {
                    throw new IllegalArgumentException("accepted-deviations.yml — raison"
                            + " hors règle : " + line);
                }
                current.reason = value(line);
            }
        }
        if (current != null) {
            rules.add(current.build());
        }
        return rules;
    }

    private static String value(String line) {
        String value = line.substring(line.indexOf(':') + 1).strip();
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static final class PendingDeviation {
        private String axis = "";
        private String pattern = "";
        private String reason = "";

        AcceptedDeviation build() {
            return new AcceptedDeviation(axis, pattern, reason);
        }
    }

    /**
     * Le classement d'un projet à partir de ses états de build et de ses
     * écarts : la grille complète, appliquée dans l'ordre.
     *
     * @param gradleSucceeded Gradle a produit l'APK de référence.
     * @param forgeRefused  Forge a refusé le projet (message clair du mur d'import).
     * @param forgeSucceeded  Forge a produit un APK.
     * @param ecarts       les écarts constatés par la comparaison (vide si non comparé).
     * @param acceptes     les règles d'écarts acceptés.
     * @return le classement (jamais null).
     */
    public static String classify(boolean gradleSucceeded, boolean forgeRefused,
                                 boolean forgeSucceeded,
                                 List<ApkComparison.Deviation> deviations,
                                 List<AcceptedDeviation> accepted) {
        if (!gradleSucceeded) {
            return "RÉFÉRENCE_EN_ÉCHEC";
        }
        if (forgeRefused) {
            return "NON_PRIS_EN_CHARGE_SIGNALÉ";
        }
        if (!forgeSucceeded) {
            return "ÉCHEC";
        }
        boolean allAccepted = deviations.stream().allMatch(deviation ->
                accepted.stream().anyMatch(rule -> rule.covers(deviation)));
        if (deviations.isEmpty()) {
            return "IDENTIQUE";
        }
        return allAccepted ? "ÉQUIVALENT" : "ÉCART";
    }
}

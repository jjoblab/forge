package jo.forge.fidelite;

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
 *   <li>{@code ÉQUIVALENT} — écarts connus et ACCEPTÉS (fidelity/ecarts-acceptes.yml) ;</li>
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
public final class Classement {

    private Classement() {
    }

    /** Une règle d'écart accepté : l'axe et un motif (regex) sur le détail. */
    public record EcartAccepte(String axe, String motif, String raison) {

        /** Vrai si l'écart correspond à cette règle. */
        boolean couvre(CompareApk.Ecart ecart) {
            boolean axeCorrespond = axe == null || axe.isEmpty()
                    || axe.equals(ecart.axe());
            return axeCorrespond && (motif == null || motif.isEmpty()
                    || Pattern.compile(motif).matcher(ecart.detail()).find());
        }
    }

    /**
     * Lit {@code fidelity/ecarts-acceptes.yml} — les écarts CONNUS et acceptés
     * (un motif par ligne d'écart, avec sa raison). Format :
     * {@code - axe: classes} / {@code   motif: "…"} / {@code   raison: "…"}.
     */
    public static List<EcartAccepte> ecartsAcceptes(Path fichier) throws IOException {
        List<EcartAccepte> regles = new ArrayList<>();
        if (!Files.isRegularFile(fichier)) {
            return regles;
        }
        EcartEnCours enCours = null;
        for (String ligneBrute : Files.readAllLines(fichier, StandardCharsets.UTF_8)) {
            String ligne = ligneBrute.strip();
            if (ligne.isEmpty() || ligne.startsWith("#")) {
                continue;
            }
            if (ligne.startsWith("- axe:")) {
                if (enCours != null) {
                    regles.add(enCours.figer());
                }
                enCours = new EcartEnCours();
                enCours.axe = valeur(ligne);
            } else if (ligne.startsWith("motif:")) {
                if (enCours == null) {
                    throw new IllegalArgumentException("ecarts-acceptes.yml — motif"
                            + " hors règle : " + ligne);
                }
                enCours.motif = valeur(ligne);
            } else if (ligne.startsWith("raison:")) {
                if (enCours == null) {
                    throw new IllegalArgumentException("ecarts-acceptes.yml — raison"
                            + " hors règle : " + ligne);
                }
                enCours.raison = valeur(ligne);
            }
        }
        if (enCours != null) {
            regles.add(enCours.figer());
        }
        return regles;
    }

    private static String valeur(String ligne) {
        String valeur = ligne.substring(ligne.indexOf(':') + 1).strip();
        if (valeur.startsWith("\"") && valeur.endsWith("\"") && valeur.length() >= 2) {
            valeur = valeur.substring(1, valeur.length() - 1);
        }
        return valeur;
    }

    private static final class EcartEnCours {
        private String axe = "";
        private String motif = "";
        private String raison = "";

        EcartAccepte figer() {
            return new EcartAccepte(axe, motif, raison);
        }
    }

    /**
     * Le classement d'un projet à partir de ses états de build et de ses
     * écarts : la grille complète, appliquée dans l'ordre.
     *
     * @param gradleReussi Gradle a produit l'APK de référence.
     * @param forgeRefuse  Forge a refusé le projet (message clair du mur d'import).
     * @param forgeReussi  Forge a produit un APK.
     * @param ecarts       les écarts constatés par la comparaison (vide si non comparé).
     * @param acceptes     les règles d'écarts acceptés.
     * @return le classement (jamais null).
     */
    public static String classer(boolean gradleReussi, boolean forgeRefuse,
                                 boolean forgeReussi,
                                 List<CompareApk.Ecart> ecarts,
                                 List<EcartAccepte> acceptes) {
        if (!gradleReussi) {
            return "RÉFÉRENCE_EN_ÉCHEC";
        }
        if (forgeRefuse) {
            return "NON_PRIS_EN_CHARGE_SIGNALÉ";
        }
        if (!forgeReussi) {
            return "ÉCHEC";
        }
        boolean toutAccepte = ecarts.stream().allMatch(ecart ->
                acceptes.stream().anyMatch(regle -> regle.couvre(ecart)));
        if (ecarts.isEmpty()) {
            return "IDENTIQUE";
        }
        return toutAccepte ? "ÉQUIVALENT" : "ÉCART";
    }
}

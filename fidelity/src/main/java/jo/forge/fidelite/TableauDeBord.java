package jo.forge.fidelite;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Le tableau de bord de fidélité (chantier 5) : le rendu Markdown de
 * {@code docs/fidelite.md} — GÉNÉRÉ, jamais écrit à la main (la page est le
 * miroir des résultats, pas un document de conception). Taux par classe, par
 * catégorie, projet par projet — l'objectif « zéro écart non expliqué »
 * s'y lit d'un coup d'œil.
 */
public final class TableauDeBord {

    private TableauDeBord() {
    }

    /** Le résultat d'un projet, tel que relu du JSON de résultats. */
    public record LigneProjet(String nom, List<String> categories, String classement,
                              String detail, int nbEcarts, int nbClassesReference,
                              int nbClassesForge) {
    }

    /** Les résultats d'une exécution du corpus. */
    public record Execution(String date, List<LigneProjet> projets) {
    }

    /**
     * Rend le tableau de bord Markdown.
     *
     * @param execution les résultats.
     * @param cible     la cible de compatibilité publiée (ex. 70 %).
     * @return le texte Markdown complet de docs/fidelite.md.
     */
    public static String rendre(Execution execution, int ciblePourcent) {
        StringBuilder texte = new StringBuilder();
        texte.append("# Fidélité de Forge face à Gradle\n\n");
        texte.append("Page GÉNÉRÉE par le banc de fidélité (chantier 5) — le")
                .append(" corpus, la méthode et les résultats d'exécution. Le")
                .append(" taux de compatibilité publié ici est MESURÉ, jamais")
                .append(" déclaré.\n\n");
        texte.append("## Méthode\n\n");
        texte.append("- Chaque projet du corpus ([fidelity/corpus.yml](../fidelity/corpus.yml),")
                .append(" commit figé) est construit par **Gradle** (`assembleDebug`,")
                .append(" son propre wrapper — la référence) et par **Forge** (le moteur")
                .append(" en VM séparée, comme la coquille).\n");
        texte.append("- Les APK sont comparés sur cinq axes ([fidelity/compare](../fidelity/),")
                .append(" module `:fidelity`) : **classes** (champs et méthodes,")
                .append(" signatures — les corps diffèrent forcément entre ECJ et javac),")
                .append(" **manifeste** fusionné (dump aapt2 normalisé), **ressources**")
                .append(" (table arsc + liste des res/), **contenus** (empreintes des")
                .append(" assets et ressources Java), **natif** (lib/&lt;abi&gt;/*.so).\n");
        texte.append("- Les signatures d'APK sont exclues : chaque côté signe avec sa")
                .append(" clé de débogage.\n");
        texte.append("- Classement : `IDENTIQUE` (aucun écart), `ÉQUIVALENT` (écarts")
                .append(" acceptés, listés dans")
                .append(" [fidelity/ecarts-acceptes.yml](../fidelity/ecarts-acceptes.yml)),")
                .append(" `ÉCART` (écart non expliqué — l'objectif zéro en fait un bug")
                .append(" bloquant : Forge a produit un APK différent sans le dire),")
                .append(" `NON_PRIS_EN_CHARGE_SIGNALÉ` (refus franc, message clair),")
                .append(" `ÉCHEC` (build Forge rompu), `RÉFÉRENCE_EN_ÉCHEC` (Gradle")
                .append(" lui-même n'a pas construit — hors décompte).\n\n");

        if (execution.projets().isEmpty()) {
            texte.append("_(aucune exécution consignée — la première exécution du")
                    .append(" corpus est celle de la CI, voir")
                    .append(" .github/workflows/fidelite.yml)_\n");
            return texte.toString();
        }

        // --- Les comptes ---
        Map<String, Integer> comptes = new LinkedHashMap<>();
        List<String> ordre = List.of("IDENTIQUE", "ÉQUIVALENT", "ÉCART",
                "NON_PRIS_EN_CHARGE_SIGNALÉ", "ÉCHEC", "RÉFÉRENCE_EN_ÉCHEC");
        for (String classe : ordre) {
            comptes.put(classe, 0);
        }
        int comparables = 0;
        for (LigneProjet projet : execution.projets()) {
            comptes.merge(projet.classement(), 1, Integer::sum);
            if (!projet.classement().equals("RÉFÉRENCE_EN_ÉCHEC")) {
                comparables++;
            }
        }
        int identiqueEquivalent = comptes.get("IDENTIQUE") + comptes.get("ÉQUIVALENT");
        int taux = comparables == 0 ? 0
                : (int) Math.round(identiqueEquivalent * 100.0 / comparables);

        texte.append("## Exécution du ").append(execution.date()).append("\n\n");
        texte.append("| Classement | Projets |\n|---|---|\n");
        for (String classe : ordre) {
            texte.append("| ").append(classe).append(" | ").append(comptes.get(classe))
                    .append(" |\n");
        }
        texte.append("\n**Taux `IDENTIQUE` + `ÉQUIVALENT` : ").append(taux)
                .append(" %** (cible ").append(ciblePourcent)
                .append(" %) — **écarts non expliqués : ")
                .append(comptes.get("ÉCART"))
                .append("** (cible 0 : tout APK différent sans signal est un bug")
                .append(" bloquant).\n\n");

        texte.append("## Projets\n\n");
        texte.append("| Projet | Catégories | Classement | Classes (réf./Forge) | Détail |\n");
        texte.append("|---|---|---|---|---|\n");
        for (LigneProjet projet : execution.projets()) {
            texte.append("| ").append(projet.nom()).append(" | ")
                    .append(String.join(", ", projet.categories())).append(" | ")
                    .append(projet.classement()).append(" | ")
                    .append(projet.nbClassesReference()).append(" / ")
                    .append(projet.nbClassesForge()).append(" | ")
                    .append(couper(projet.detail(), 90)).append(" |\n");
        }

        // --- Par catégorie ---
        texte.append("\n## Par catégorie\n\n");
        Map<String, List<LigneProjet>> parCategorie = new LinkedHashMap<>();
        for (LigneProjet projet : execution.projets()) {
            for (String categorie : projet.categories()) {
                parCategorie.computeIfAbsent(categorie, c -> new ArrayList<>())
                        .add(projet);
            }
        }
        texte.append("| Catégorie | Projets | Identique+Équivalent | Signalés | Écart | Échec |\n");
        texte.append("|---|---|---|---|---|---|\n");
        for (Map.Entry<String, List<LigneProjet>> categorie : parCategorie.entrySet()) {
            int ok = 0;
            int signales = 0;
            int ecarts = 0;
            int echecs = 0;
            for (LigneProjet projet : categorie.getValue()) {
                switch (projet.classement()) {
                    case "IDENTIQUE", "ÉQUIVALENT" -> ok++;
                    case "NON_PRIS_EN_CHARGE_SIGNALÉ" -> signales++;
                    case "ÉCART" -> ecarts++;
                    case "ÉCHEC" -> echecs++;
                    default -> {
                    }
                }
            }
            texte.append("| ").append(categorie.getKey()).append(" | ")
                    .append(categorie.getValue().size()).append(" | ").append(ok)
                    .append(" | ").append(signales).append(" | ").append(ecarts)
                    .append(" | ").append(echecs).append(" |\n");
        }
        return texte.toString();
    }

    private static String couper(String texte, int largeur) {
        String nettoyee = texte.replace('|', '/');
        return nettoyee.length() <= largeur ? nettoyee
                : nettoyee.substring(0, largeur - 1) + "…";
    }
}

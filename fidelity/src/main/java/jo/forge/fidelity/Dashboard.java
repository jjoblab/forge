package jo.forge.fidelity;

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
public final class Dashboard {

    private Dashboard() {
    }

    /** Le résultat d'un projet, tel que relu du JSON de résultats. */
    public record ProjectRow(String name, List<String> categories, String verdict,
                              String detail, int deviationCount, int referenceClassCount,
                              int forgeClassCount, String releaseVerdict,
                              String releaseDetail, int releaseReferenceCount,
                              int releaseForgeCount, int releaseCommonCount) {

        /** La ligne historique (sans comparaison release — chantier 5). */
        public ProjectRow(String name, List<String> categories, String verdict,
                          String detail, int deviationCount, int referenceClassCount,
                          int forgeClassCount) {
            this(name, categories, verdict, detail, deviationCount,
                    referenceClassCount, forgeClassCount, null, null, 0, 0, 0);
        }
    }

    /** Les résultats d'une exécution du corpus. */
    public record Execution(String date, List<ProjectRow> projects) {
    }

    /**
     * Rend le tableau de bord Markdown.
     *
     * @param execution les résultats.
     * @param cible     la cible de compatibilité publiée (ex. 70 %).
     * @return le texte Markdown complet de docs/fidelite.md.
     */
    public static String render(Execution execution, int targetPercent) {
        StringBuilder text = new StringBuilder();
        text.append("# Fidélité de Forge face à Gradle\n\n");
        text.append("Page GÉNÉRÉE par le banc de fidélité (chantier 5) — le")
                .append(" corpus, la méthode et les résultats d'exécution. Le")
                .append(" taux de compatibilité publié ici est MESURÉ, jamais")
                .append(" déclaré.\n\n");
        text.append("## Méthode\n\n");
        text.append("- Chaque projet du corpus ([fidelity/corpus.yml](../fidelity/corpus.yml),")
                .append(" commit figé) est construit par **Gradle** (`assembleDebug`,")
                .append(" son propre wrapper — la référence) et par **Forge** (le moteur")
                .append(" en VM séparée, comme la coquille).\n");
        text.append("- Les APK sont comparés sur cinq axes ([fidelity/compare](../fidelity/),")
                .append(" module `:fidelity`) : **classes** (champs et méthodes,")
                .append(" signatures — les corps diffèrent forcément entre ECJ et javac),")
                .append(" **manifeste** fusionné (dump aapt2 normalisé), **ressources**")
                .append(" (table arsc + liste des res/), **contenus** (empreintes des")
                .append(" assets et ressources Java), **natif** (lib/&lt;abi&gt;/*.so).\n");
        text.append("- Les signatures d'APK sont exclues : chaque côté signe avec sa")
                .append(" clé de débogage.\n");
        text.append("- Variante RELEASE (chantier 7) : quand le banc tourne avec")
                .append(" `--release`, chaque projet est AUSSI construit en")
                .append(" `assembleRelease` des deux côtés et la LISTE DES CLASSES")
                .append(" CONSERVÉES par R8 est comparée à la TOLÉRANCE de 5 %")
                .append(" (l'effectif est le détecteur : une règle manquante")
                .append(" retire des classes ENTIÈRES ; la liste exacte n'est")
                .append(" comparable qu'à version R8 égale — l'AGP du projet et le")
                .append(" R8 embarqué du moteur ne le sont pas). Les classes")
                .append(" gardées NOMMÉES (composants du manifeste, enums…)")
                .append(" manquantes sont listées dans le détail. Les verdicts release")
                .append(" ne font PAS tomber le classement debug.\n");
        text.append("- Classement : `IDENTIQUE` (aucun écart), `ÉQUIVALENT` (écarts")
                .append(" acceptés, listés dans")
                .append(" [fidelity/accepted-deviations.yml](../fidelity/accepted-deviations.yml)),")
                .append(" `ÉCART` (écart non expliqué — l'objectif zéro en fait un bug")
                .append(" bloquant : Forge a produit un APK différent sans le dire),")
                .append(" `NON_PRIS_EN_CHARGE_SIGNALÉ` (refus franc, message clair),")
                .append(" `ÉCHEC` (build Forge rompu), `RÉFÉRENCE_EN_ÉCHEC` (Gradle")
                .append(" lui-même n'a pas construit — hors décompte).\n\n");

        if (execution.projects().isEmpty()) {
            text.append("_(aucune exécution consignée — la première exécution du")
                    .append(" corpus est celle de la CI, voir")
                    .append(" .github/workflows/fidelite.yml)_\n");
            return text.toString();
        }

        // --- Les comptes ---
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<String> order = List.of("IDENTIQUE", "ÉQUIVALENT", "ÉCART",
                "NON_PRIS_EN_CHARGE_SIGNALÉ", "ÉCHEC", "RÉFÉRENCE_EN_ÉCHEC");
        for (String className : order) {
            counts.put(className, 0);
        }
        int comparable = 0;
        for (ProjectRow project : execution.projects()) {
            counts.merge(project.verdict(), 1, Integer::sum);
            if (!project.verdict().equals("RÉFÉRENCE_EN_ÉCHEC")) {
                comparable++;
            }
        }
        int identicalOrEquivalent = counts.get("IDENTIQUE") + counts.get("ÉQUIVALENT");
        int rate = comparable == 0 ? 0
                : (int) Math.round(identicalOrEquivalent * 100.0 / comparable);

        text.append("## Exécution du ").append(execution.date()).append("\n\n");
        text.append("| Classement | Projets |\n|---|---|\n");
        for (String className : order) {
            text.append("| ").append(className).append(" | ").append(counts.get(className))
                    .append(" |\n");
        }
        text.append("\n**Taux `IDENTIQUE` + `ÉQUIVALENT` : ").append(rate)
                .append(" %** (cible ").append(targetPercent)
                .append(" %) — **écarts non expliqués : ")
                .append(counts.get("ÉCART"))
                .append("** (cible 0 : tout APK différent sans signal est un bug")
                .append(" bloquant).\n\n");

        text.append("## Projets\n\n");
        text.append("| Projet | Catégories | Classement | Classes (réf./Forge) | Release | Détail |\n");
        text.append("|---|---|---|---|---|---|\n");
        for (ProjectRow project : execution.projects()) {
            text.append("| ").append(project.name()).append(" | ")
                    .append(String.join(", ", project.categories())).append(" | ")
                    .append(project.verdict()).append(" | ")
                    .append(project.referenceClassCount()).append(" / ")
                    .append(project.forgeClassCount()).append(" | ")
                    .append(project.releaseVerdict() == null
                            ? "—" : project.releaseVerdict()).append(" | ")
                    .append(truncate(project.detail(), 90)).append(" |\n");
        }
        // Le détail release (effectifs et nommées manquantes) : une section à
        // part — la colonne cite le verdict, l'évidence vit ici (chantier 7).
        boolean anyRelease = execution.projects().stream()
                .anyMatch(p -> p.releaseDetail() != null);
        if (anyRelease) {
            text.append("\n## Détail de la comparaison release\n\n");
            text.append("| Projet | Classes conservées (réf./Forge/communes) | Détail |\n");
            text.append("|---|---|---|\n");
            for (ProjectRow project : execution.projects()) {
                if (project.releaseDetail() == null) {
                    continue;
                }
                text.append("| ").append(project.name()).append(" | ")
                        .append(project.releaseReferenceCount()).append(" / ")
                        .append(project.releaseForgeCount()).append(" / ")
                        .append(project.releaseCommonCount()).append(" | ")
                        .append(truncate(project.releaseDetail(), 120)).append(" |\n");
            }
        }

        // --- Par catégorie ---
        text.append("\n## Par catégorie\n\n");
        Map<String, List<ProjectRow>> byCategory = new LinkedHashMap<>();
        for (ProjectRow project : execution.projects()) {
            for (String category : project.categories()) {
                byCategory.computeIfAbsent(category, c -> new ArrayList<>())
                        .add(project);
            }
        }
        text.append("| Catégorie | Projets | Identique+Équivalent | Signalés | Écart | Échec |\n");
        text.append("|---|---|---|---|---|---|\n");
        for (Map.Entry<String, List<ProjectRow>> category : byCategory.entrySet()) {
            int ok = 0;
            int reported = 0;
            int deviations = 0;
            int failures = 0;
            for (ProjectRow project : category.getValue()) {
                switch (project.verdict()) {
                    case "IDENTIQUE", "ÉQUIVALENT" -> ok++;
                    case "NON_PRIS_EN_CHARGE_SIGNALÉ" -> reported++;
                    case "ÉCART" -> deviations++;
                    case "ÉCHEC" -> failures++;
                    default -> {
                    }
                }
            }
            text.append("| ").append(category.getKey()).append(" | ")
                    .append(category.getValue().size()).append(" | ").append(ok)
                    .append(" | ").append(reported).append(" | ").append(deviations)
                    .append(" | ").append(failures).append(" |\n");
        }
        return text.toString();
    }

    private static String truncate(String text, int width) {
        String cleaned = text.replace('|', '/');
        return cleaned.length() <= width ? cleaned
                : cleaned.substring(0, width - 1) + "…";
    }
}

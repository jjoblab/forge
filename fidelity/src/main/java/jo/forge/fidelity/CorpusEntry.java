package jo.forge.fidelity;

import java.util.List;

/**
 * Une entrée du corpus de fidélité (chantier 5) : un projet Android open
 * source, FIGÉ au commit — la reproductibilité d'une exécution à l'autre est
 * la raison d'être du banc.
 *
 * @param nom        l'identifiant dans les rapports.
 * @param url        le dépôt (clone https).
 * @param commit     le commit figé (jamais HEAD).
 * @param repertoire le sous-répertoire portant le settings.gradle (« . » si racine).
 * @param module     le module APPLICATION dont l'APK debug est comparé.
 * @param categories les étiquettes du tableau de bord.
 */
public record CorpusEntry(String name, String url, String commit, String directory,
                           String module, List<String> categories) {

    /** Le nom du dépôt GitHub (dernier segment de l'URL) — clé de cache du clone. */
    public String repoName() {
        String withoutSlash = url.endsWith("/") ? url.substring(0, url.length() - 1)
                : url;
        return withoutSlash.substring(withoutSlash.lastIndexOf('/') + 1);
    }

    /** Vrai si l'entrée porte l'étiquette donnée. */
    public boolean hasCategory(String category) {
        return categories.contains(category);
    }
}

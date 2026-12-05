package jo.forge.fidelite;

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
public record EntreeCorpus(String nom, String url, String commit, String repertoire,
                           String module, List<String> categories) {

    /** Le nom du dépôt GitHub (dernier segment de l'URL) — clé de cache du clone. */
    public String nomDepot() {
        String sansSlash = url.endsWith("/") ? url.substring(0, url.length() - 1)
                : url;
        return sansSlash.substring(sansSlash.lastIndexOf('/') + 1);
    }

    /** Vrai si l'entrée porte l'étiquette donnée. */
    public boolean est(String categorie) {
        return categories.contains(categorie);
    }
}

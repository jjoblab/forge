package jo.forge.fidelite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Le lecteur du {@code fidelity/corpus.yml} — un sous-ensemble STRICT du YAML
 * (celui que ce fichier utilise, et rien d'autre) : liste d'entrées à
 * attributs scalaires et liste en ligne. Le dépôt n'a pas de dépendance YAML
 * et n'en veut pas (le lecteur de catalogues TOML suit la même philosophie) :
 * un schéma figé, un parseur de soixante-dix lignes, une erreur claire dès
 * qu'une entrée sort du schéma.
 */
public final class Corpus {

    private Corpus() {
    }

    /**
     * Lit le corpus.
     *
     * @param fichier le chemin de corpus.yml.
     * @return les entrées, dans l'ordre du fichier.
     * @throws IOException si la lecture échoue.
     * @throws IllegalArgumentException si le schéma est violé (message citant
     *         la ligne — un corpus cassé doit se réparer, pas se deviner).
     */
    public static List<EntreeCorpus> lire(Path fichier) throws IOException {
        List<EntreeCorpus> entrees = new ArrayList<>();
        List<String> lignes = Files.readAllLines(fichier, StandardCharsets.UTF_8);
        boolean dansCorpus = false;
        EntreeEnCours enCours = null;
        for (int i = 0; i < lignes.size(); i++) {
            String ligne = lignes.get(i);
            String contenu = ligne.strip();
            if (contenu.isEmpty() || contenu.startsWith("#")) {
                continue;
            }
            if (!dansCorpus) {
                if (contenu.equals("corpus:")) {
                    dansCorpus = true;
                }
                continue;
            }
            if (contenu.startsWith("- nom:") || contenu.startsWith("- nom :")) {
                if (enCours != null) {
                    entrees.add(enCours.figer(i));
                }
                enCours = new EntreeEnCours();
                enCours.nom = scalaire(contenu.substring(apresMarqueur(contenu)), i + 1);
                continue;
            }
            if (enCours == null) {
                throw new IllegalArgumentException("corpus.yml:" + (i + 1)
                        + " — attendu « - nom: … » (une entrée par projet), lu : "
                        + contenu);
            }
            if (contenu.startsWith("nom:")) {
                enCours.nom = scalaire(apresDeuxPoints(contenu), i + 1);
            } else if (contenu.startsWith("url:")) {
                enCours.url = scalaire(apresDeuxPoints(contenu), i + 1);
            } else if (contenu.startsWith("commit:")) {
                enCours.commit = scalaire(apresDeuxPoints(contenu), i + 1);
            } else if (contenu.startsWith("repertoire:")) {
                enCours.repertoire = scalaire(apresDeuxPoints(contenu), i + 1);
            } else if (contenu.startsWith("module:")) {
                enCours.module = scalaire(apresDeuxPoints(contenu), i + 1);
            } else if (contenu.startsWith("categories:")) {
                enCours.categories = listeEnLigne(apresDeuxPoints(contenu), i + 1);
            } else {
                throw new IllegalArgumentException("corpus.yml:" + (i + 1)
                        + " — champ inconnu (nom, url, commit, repertoire, module,"
                        + " categories), lu : " + contenu);
            }
        }
        if (enCours != null) {
            entrees.add(enCours.figer(lignes.size()));
        }
        return entrees;
    }

    private static int apresMarqueur(String contenu) {
        int deuxPoints = contenu.indexOf(':');
        return deuxPoints + 1;
    }

    private static String apresDeuxPoints(String contenu) {
        int deuxPoints = contenu.indexOf(':');
        return contenu.substring(deuxPoints + 1).strip();
    }

    private static String scalaire(String valeur, int ligne) {
        String nettoyee = valeur.strip();
        if (nettoyee.isEmpty()) {
            throw new IllegalArgumentException("corpus.yml:" + ligne
                    + " — valeur vide");
        }
        return nettoyee;
    }

    private static List<String> listeEnLigne(String valeur, int ligne) {
        List<String> elements = new ArrayList<>();
        String corps = valeur.strip();
        if (corps.startsWith("[") && corps.endsWith("]")) {
            corps = corps.substring(1, corps.length() - 1);
        }
        for (String element : corps.split(",")) {
            String nettoyee = element.strip();
            if (!nettoyee.isEmpty()) {
                elements.add(nettoyee);
            }
        }
        return elements;
    }

    /** Le montage d'une entrée en cours de lecture. */
    private static final class EntreeEnCours {
        private String nom;
        private String url;
        private String commit;
        private String repertoire = ".";
        private String module = "app";
        private List<String> categories = List.of();

        EntreeCorpus figer(int ligne) {
            if (nom == null || url == null || commit == null) {
                throw new IllegalArgumentException("corpus.yml:" + ligne
                        + " — l'entrée « " + (nom == null ? "?" : nom)
                        + " » est incomplète (nom, url et commit obligatoires)");
            }
            return new EntreeCorpus(nom, url, commit, repertoire, module, categories);
        }
    }
}

package jo.forge.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Une édition de fichier appliquée par un scénario du banc — une modification
 * SCRIPTÉE, déterministe, vérifiable : le marqueur doit exister EXACTEMENT une
 * fois dans le fichier cible, sinon le scénario refuse de s'appliquer (un banc
 * qui éditerait le mauvais fichier mesurerait n'importe quoi).
 *
 * <p>Trois formes :</p>
 * <ul>
 *   <li>{@link Type#REMPLACER} : remplace l'unique occurrence du marqueur par
 *       le contenu (S3, S4 : corps de méthode) ;</li>
 *   <li>{@link Type#INSERER_AVANT} : insère le contenu avant la ligne portant
 *       l'unique marqueur (S5 : nouvelle méthode publique ; S6 : entrée de
 *       ressource) ;</li>
 *   <li>{@link Type#INSERER_APRES} : insère le contenu après l'unique ligne
 *       portant le marqueur (S7 : ligne de dépendance DANS le bloc
 *       {@code dependencies}).</li>
 * </ul>
 *
 * @param chemin   chemin relatif à la racine du projet (séparateurs « / »).
 * @param type     la forme de l'édition.
 * @param marqueur le texte recherché (REMPLACER : occurrence unique remplacée ;
 *                 INSERER_AVANT : ligne unique portant ce texte).
 * @param contenu  le texte de remplacement ou d'insertion.
 */
public record EditionScenario(String chemin, Type type, String marqueur, String contenu) {

    /** La forme de l'édition. */
    public enum Type {
        /** Remplace l'unique occurrence du marqueur par le contenu. */
        REMPLACER,
        /** Insère le contenu avant l'unique ligne portant le marqueur. */
        INSERER_AVANT,
        /** Insère le contenu après l'unique ligne portant le marqueur. */
        INSERER_APRES
    }

    /**
     * Applique l'édition à la copie de travail.
     *
     * @param racine la racine du projet (copie de travail du banc).
     * @throws IOException si le fichier est illisible ou introuvable.
     * @throws IllegalStateException si le marqueur est absent ou présent
     *         plusieurs fois (scénario désynchronisé de l'exemple — à corriger
     *         dans la définition, jamais silencieusement).
     */
    public void appliquer(Path racine) throws IOException {
        Path cible = racine.resolve(chemin);
        if (!Files.isRegularFile(cible)) {
            throw new IllegalStateException("cible du scénario introuvable : " + chemin);
        }
        String texte = Files.readString(cible, StandardCharsets.UTF_8);
        switch (type) {
            case REMPLACER -> {
                int occurrences = compterOccurrences(texte, marqueur);
                if (occurrences != 1) {
                    throw new IllegalStateException("marqueur présent " + occurrences
                            + " fois (1 attendu) dans " + chemin + " : " + marqueur);
                }
                Files.writeString(cible, texte.replace(marqueur, contenu),
                        StandardCharsets.UTF_8);
            }
            case INSERER_AVANT, INSERER_APRES -> {
                List<String> lignes = texte.lines().toList();
                List<String> lignesNouvelles = new ArrayList<>(lignes.size() + 4);
                int trouvees = 0;
                for (String ligne : lignes) {
                    if (ligne.contains(marqueur)) {
                        trouvees++;
                        if (type == Type.INSERER_AVANT) {
                            for (String inserted : contenu.split("\n", -1)) {
                                lignesNouvelles.add(inserted);
                            }
                        }
                        lignesNouvelles.add(ligne);
                        if (type == Type.INSERER_APRES) {
                            for (String inserted : contenu.split("\n", -1)) {
                                lignesNouvelles.add(inserted);
                            }
                        }
                    } else {
                        lignesNouvelles.add(ligne);
                    }
                }
                if (trouvees != 1) {
                    throw new IllegalStateException("marqueur présent " + trouvees
                            + " fois (1 attendu) dans " + chemin + " : " + marqueur);
                }
                Files.writeString(cible, String.join("\n", lignesNouvelles) + "\n",
                        StandardCharsets.UTF_8);
            }
        }
    }

    private static int compterOccurrences(String texte, String marqueur) {
        int count = 0;
        int index = 0;
        while ((index = texte.indexOf(marqueur, index)) >= 0) {
            count++;
            index += marqueur.length();
        }
        return count;
    }
}

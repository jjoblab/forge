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
 *   <li>{@link Type#INSERT_BEFORE} : insère le contenu avant la ligne portant
 *       l'unique marqueur (S5 : nouvelle méthode publique ; S6 : entrée de
 *       ressource) ;</li>
 *   <li>{@link Type#INSERT_AFTER} : insère le contenu après l'unique ligne
 *       portant le marqueur (S7 : ligne de dépendance DANS le bloc
 *       {@code dependencies}).</li>
 * </ul>
 *
 * @param chemin   chemin relatif à la racine du projet (séparateurs « / »).
 * @param type     la forme de l'édition.
 * @param marqueur le texte recherché (REMPLACER : occurrence unique remplacée ;
 *                 INSERT_BEFORE : ligne unique portant ce texte).
 * @param contenu  le texte de remplacement ou d'insertion.
 */
public record EditionScenario(String path, Type type, String marker, String content) {

    /** La forme de l'édition. */
    public enum Type {
        /** Remplace l'unique occurrence du marqueur par le contenu. */
        REMPLACER,
        /** Insère le contenu avant l'unique ligne portant le marqueur. */
        INSERT_BEFORE,
        /** Insère le contenu après l'unique ligne portant le marqueur. */
        INSERT_AFTER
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
    public void apply(Path root) throws IOException {
        Path target = root.resolve(path);
        if (!Files.isRegularFile(target)) {
            throw new IllegalStateException("cible du scénario introuvable : " + path);
        }
        String text = Files.readString(target, StandardCharsets.UTF_8);
        switch (type) {
            case REMPLACER -> {
                int occurrences = countOccurrences(text, marker);
                if (occurrences != 1) {
                    throw new IllegalStateException("marqueur présent " + occurrences
                            + " fois (1 attendu) dans " + path + " : " + marker);
                }
                Files.writeString(target, text.replace(marker, content),
                        StandardCharsets.UTF_8);
            }
            case INSERT_BEFORE, INSERT_AFTER -> {
                List<String> lines = text.lines().toList();
                List<String> newLines = new ArrayList<>(lines.size() + 4);
                int found = 0;
                for (String line : lines) {
                    if (line.contains(marker)) {
                        found++;
                        if (type == Type.INSERT_BEFORE) {
                            for (String inserted : content.split("\n", -1)) {
                                newLines.add(inserted);
                            }
                        }
                        newLines.add(line);
                        if (type == Type.INSERT_AFTER) {
                            for (String inserted : content.split("\n", -1)) {
                                newLines.add(inserted);
                            }
                        }
                    } else {
                        newLines.add(line);
                    }
                }
                if (found != 1) {
                    throw new IllegalStateException("marqueur présent " + found
                            + " fois (1 attendu) dans " + path + " : " + marker);
                }
                Files.writeString(target, String.join("\n", newLines) + "\n",
                        StandardCharsets.UTF_8);
            }
        }
    }

    private static int countOccurrences(String text, String marker) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(marker, index)) >= 0) {
            count++;
            index += marker.length();
        }
        return count;
    }
}

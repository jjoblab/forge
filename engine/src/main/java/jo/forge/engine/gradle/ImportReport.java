package jo.forge.engine.gradle;

import java.util.ArrayList;
import java.util.List;

/**
 * Rapport d'import localisé (lot L1) : chaque construction non comprise — ou
 * résolue imparfaitement — produit une entrée {@code {gravité, fichier,
 * ligne, colonne, message}} — plus jamais une perte silencieuse, et plus
 * jamais une chaîne libre sans position (constats F-2, F-8 : le bruit sans
 * position ne se corrige pas).
 *
 * <p>Le rendu d'une entrée cite le fichier RELATIF à la racine du projet et
 * sa position : {@code engine/build.gradle:42:9 — message}. Les entrées INFO
 * (constructions lues mais hors périmètre documenté) ne remontent PAS comme
 * avertissements : elles partent au niveau INFO du build et dans la trace
 * (constat F1 du rapport d'analyse — RIEN du rapport n'est jeté).</p>
 */
public final class ImportReport {

    /** Gravité d'une entrée. */
    public enum Severity {
        /** Lecture imparfaite, construction ignorée : à corriger dans le script. */
        WARN,
        /** L'import ne peut pas continuer honnêtement (déjà couvert par ModelException). */
        ERROR,
        /** Construction comprise mais volontairement hors périmètre (documentée). */
        INFO
    }

    /**
     * Une entrée du rapport.
     *
     * @param severity gravité.
     * @param file     fichier source, relatif à la racine du projet.
     * @param line     ligne (1-based, 0 si inconnue).
     * @param column   colonne (1-based, 0 si inconnue).
     * @param message  le message, sans position (le rendu l'ajoute).
     */
    public record Entry(Severity severity, String file, int line, int column,
                        String message) {

        /** Le rendu localisé : {@code fichier:ligne:colonne — message}. */
        public String render() {
            return file + ":" + Math.max(0, line) + ":" + Math.max(0, column)
                    + " — " + message;
        }
    }

    private final List<Entry> entries = new ArrayList<>();

    /** Crée un rapport vide. */
    public ImportReport() {
    }

    /**
     * Ajoute un avertissement localisé.
     *
     * @param file    fichier source (relatif à la racine).
     * @param line    ligne (0 si inconnue).
     * @param column  colonne (0 si inconnue).
     * @param message le message.
     */
    public void warn(String file, int line, int column, String message) {
        entries.add(new Entry(Severity.WARN, file, line, column, message));
    }

    /**
     * Ajoute une entrée d'information (hors périmètre documenté).
     *
     * @param file    fichier source (relatif à la racine).
     * @param line    ligne (0 si inconnue).
     * @param column  colonne (0 si inconnue).
     * @param message le message.
     */
    public void info(String file, int line, int column, String message) {
        entries.add(new Entry(Severity.INFO, file, line, column, message));
    }

    /**
     * Les entrées, dans l'ordre du script.
     *
     * @return la copie (jamais la liste interne).
     */
    public List<Entry> entries() {
        return List.copyOf(entries);
    }

    /**
     * Les entrées qui doivent remonter au build : avertissements et erreurs,
     * rendus avec leur position.
     *
     * @return les messages rendus, dans l'ordre.
     */
    public List<String> warnings() {
        return rendered(Severity.WARN);
    }

    /**
     * Les entrées d'information (constructions neutres hors périmètre), rendues
     * avec leur position — elles partent au niveau INFO du build et TOUJOURS
     * dans la trace (constat F1 : plus jamais une disparition silencieuse).
     *
     * @return les messages rendus, dans l'ordre.
     */
    public List<String> infos() {
        return rendered(Severity.INFO);
    }

    /** Les entrées d'une gravité, rendues, dans l'ordre du script. */
    private List<String> rendered(Severity severity) {
        List<String> rendered = new ArrayList<>();
        for (Entry entered : entries) {
            if (entered.severity() == severity) {
                rendered.add(entered.render());
            }
        }
        return rendered;
    }
}

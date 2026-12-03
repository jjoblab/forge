package jo.forge.app;

import java.util.ArrayList;
import java.util.List;

/**
 * Traduction des saisies de l'écran en ARGUMENTS du moteur.
 *
 * <p>La coquille de référence expose les paramètres d'exécution du moteur
 * ({@code BuildOptions}) comme une ligne de build expose les siens : les tâches
 * demandées, le niveau de console, le mode hors ligne, le parallélisme. Cette
 * classe ne fait QUE traduire du texte libre en valeurs typées — aucune
 * sémantique d'exécution ne vit ici : ce qui est incompréhensible retombe sur
 * le défaut, ce qui est lisible part tel quel, et le moteur décide (bornage,
 * clôture des tâches, tri des sorties — décision D-25).</p>
 *
 * <p>Classe volontairement sans dépendance Android : testable sur JVM, et
 * réutilisable par tout hébergeur qui préfère une saisie libre à des listes
 * déroulantes.</p>
 */
public final class EngineArguments {

    /**
     * Parallélisme par défaut : l'historique de la coquille (deux travailleuses
     * au pool du moteur), aussi la valeur raisonnable d'un appareil à bras.
     */
    public static final int DEFAULT_PARALLELISM = 2;

    /**
     * La langue des sorties du moteur par défaut (protocole 8) : le français,
     * la langue historique du moteur — une coquille installée ne voit JAMAIS
     * ses sorties changer sans demander l'anglais.
     */
    public static final String DEFAULT_LANGUAGE = "fr";

    /**
     * Le code filaire de la langue ANGLAISE (protocole 8) : la seconde langue
     * du moteur, la console du moteur de référence.
     */
    public static final String LANGUAGE_ENGLISH = "en";

    private EngineArguments() {
        // Fabriques statiques uniquement.
    }

    /**
     * Le code filaire de la langue SUIVANTE du cycle français → anglais →
     * français — le bouton de la coquille tourne en rond, jamais de surprise :
     * un appui change la langue des sorties du moteur, le suivant la rend.
     *
     * @param current le code courant (« fr » ou « en »).
     * @return le code suivant du cycle.
     */
    public static String nextLanguage(String current) {
        return LANGUAGE_ENGLISH.equals(current) ? DEFAULT_LANGUAGE : LANGUAGE_ENGLISH;
    }

    /**
     * Lit la langue demandée : « fr »/« français »/« french » et
     * « en »/« anglais »/« english » (insensibles à la casse) ; tout le reste —
     * absent, vide, inconnu — rend le DÉFAUT, exactement comme une option de
     * ligne de build ignorée : le moteur n'a pas à connaître les fautes de
     * frappe.
     *
     * @param rawText la saisie brute (null acceptée).
     * @return « fr » ou « en », jamais nul.
     */
    public static String parseLanguage(String rawText) {
        if (rawText == null) {
            return DEFAULT_LANGUAGE;
        }
        String trimmed = rawText.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (trimmed) {
            case "fr", "français", "francais", "french" -> DEFAULT_LANGUAGE;
            case "en", "english", "anglais" -> LANGUAGE_ENGLISH;
            default -> DEFAULT_LANGUAGE;
        };
    }

    /**
     * Découpe les tâches demandées : séparateurs libres (virgules, espaces,
     * points-virgules), morceaux vides ignorés — « assemble, core:assemble » et
     * « assemble core:assemble » se valent, comme deux arguments d'une même
     * ligne de build.
     *
     * <p>La liste vide est LÉGITIME : elle demande le graphe complet, la forme
     * historique d'avant le protocole 5 (le moteur seul connaît la clôture —
     * jamais la coquille, D-22).</p>
     *
     * @param rawText la saisie brute (null acceptée : rien de demandé).
     * @return les tâches demandées (jamais null, vide = tout le graphe).
     */
    public static List<String> parseTasks(String rawText) {
        List<String> tasks = new ArrayList<>();
        if (rawText == null) {
            return tasks;
        }
        for (String piece : rawText.split("[,;\\s]+")) {
            String task = piece.trim();
            if (!task.isEmpty()) {
                tasks.add(task);
            }
        }
        return tasks;
    }

    /**
     * Lit le parallélisme demandé. La sémantique reste au moteur : la valeur
     * lisible part TELLE QUELLE (c'est lui qui la plafonne selon son budget),
     * et une saisie absente, vide ou invalide — pas un chiffre, zéro, négatif —
     * rend le défaut, exactement comme une option de ligne de build ignorée.
     *
     * @param rawText  la saisie brute (null acceptée).
     * @param fallback le parallélisme par défaut (utilisé tel quel s'il est
     *                 invalide lui-même : au moins une travailleuse).
     * @return le parallélisme demandé (au moins 1).
     */
    public static int parseParallelism(String rawText, int fallback) {
        int value = Math.max(1, fallback);
        if (rawText == null) {
            return value;
        }
        try {
            int read = Integer.parseInt(rawText.trim());
            if (read >= 1) {
                value = read;
            }
        } catch (NumberFormatException ignored) {
            // Saisie libre : tout ce qui n'est pas un entier positif rend le
            // défaut — le moteur n'a pas à connaître les fautes de frappe.
        }
        return value;
    }
}

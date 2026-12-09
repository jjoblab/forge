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
     * Une ligne de build analysée : la CIBLE et ses OPTIONS à la Gradle
     * (protocole 17, D-44) — la saisie libre de la coquille parle comme une
     * ligne de {@code gradlew} : « :app:compileDebugKotlin --dry-run
     * -x :app:test --tests *Foyer ».
     *
     * @param tasks             les tâches demandées (les jetons non-option).
     * @param dryRun            {@code --dry-run}/{@code -m}.
     * @param rerunTasks        {@code --rerun-tasks}.
     * @param continueOnFailure {@code --continue}.
     * @param excluded          {@code -x <tâche>} (répétable).
     * @param testFilter        {@code --tests <filtre>}.
     * @param consoleMode       {@code --console=plain|rich}.
     * @param profile           {@code --profile}.
     */
    public record LigneDeBuild(List<String> tasks, boolean dryRun,
                               boolean rerunTasks, boolean continueOnFailure,
                               List<String> excluded, String testFilter,
                               String consoleMode, boolean profile) {

        /** Fige les listes. */
        public LigneDeBuild {
            tasks = tasks == null ? List.of() : List.copyOf(tasks);
            excluded = excluded == null ? List.of() : List.copyOf(excluded);
        }
    }

    /**
     * Analyse une saisie libre à la Gradle : les jetons d'option se
     * consomment (et leurs valeurs avec eux), le reste est la cible — dans
     * l'ordre, séparateurs libres (virgules, espaces, points-virgules).
     * Ce qui est incompréhensible est la cible telle quelle : le moteur
     * refuse un nom inconnu avec les candidats (l'option incomprise n'est
     * JAMAIS avalée en silence côté moteur — ici, une option inconnue reste
     * un jeton de cible et le refus honnête la cite).
     *
     * @param rawText la saisie brute (null acceptée : rien de demandé).
     * @return la ligne analysée, jamais nulle.
     */
    public static LigneDeBuild parseLigne(String rawText) {
        List<String> tasks = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        boolean dryRun = false;
        boolean rerunTasks = false;
        boolean continueOnFailure = false;
        boolean profile = false;
        String testFilter = null;
        String consoleMode = null;
        String[] tokens = rawText == null || rawText.isBlank()
                ? new String[0] : rawText.trim().split("[\s,;]+");
        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i];
            switch (token) {
                case "--dry-run", "-m" -> dryRun = true;
                case "--rerun-tasks" -> rerunTasks = true;
                case "--continue" -> continueOnFailure = true;
                case "--profile" -> profile = true;
                case "-x", "--exclude-task" -> {
                    if (i + 1 < tokens.length) {
                        excluded.add(tokens[++i]);
                    }
                }
                default -> {
                    if (token.startsWith("--tests=")) {
                        testFilter = token.substring("--tests=".length());
                    } else if ("--tests".equals(token)
                            && i + 1 < tokens.length) {
                        testFilter = tokens[++i];
                    } else if (token.startsWith("--console=")) {
                        consoleMode = token.substring("--console=".length());
                    } else if ("--console".equals(token)
                            && i + 1 < tokens.length) {
                        consoleMode = tokens[++i];
                    } else if (!token.isBlank()) {
                        tasks.add(token);
                    }
                }
            }
        }
        return new LigneDeBuild(tasks, dryRun, rerunTasks, continueOnFailure,
                excluded, testFilter, consoleMode, profile);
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

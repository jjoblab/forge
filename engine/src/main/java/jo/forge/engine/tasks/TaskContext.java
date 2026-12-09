package jo.forge.engine.tasks;

import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.nio.file.Path;

/**
 * Contexte d'exécution d'une tâche : journal, annulation, horloge et racines de
 * travail.
 *
 * <p>Le contexte est le seul canal autorisé vers l'extérieur de la tâche : pas
 * d'écriture console, pas d'accès direct aux événements. Les chemins sont résolus
 * contre la racine du projet fournie par la requête de build.</p>
 */
public interface TaskContext {

    /**
     * Le catalogue des messages de la tâche (protocole 8) : la langue des
     * sorties est un ARGUMENT du build ({@code BuildOptions.language}) — chaque
     * message émis par la tâche se compose PAR LUI, jamais par une constante
     * locale. Le défaut ({@code Texts.FRENCH}) sert les contextes de test hors
     * exécuteur.
     *
     * @return le catalogue de la langue du build (jamais nul).
     */
    default Texts texts() {
        return Texts.FRENCH;
    }

    /**
     * Racine du projet en construction.
     *
     * @return le chemin de la racine.
     */
    Path projectRoot();

    /**
     * Le filtre de tests du build ({@code --tests <filtre>}, protocole 17,
     * D-44) : {@code null} = tous les tests (le défaut). La correspondance
     * autorise les jokers {@code *} ({@code *Foyer}, {@code *.Foyer}).
     */
    default String testFilter() {
        return null;
    }

    /**
     * Résout un chemin contre la racine du projet (absolu s'il l'est déjà).
     *
     * @param chemin chemin relatif ou absolu.
     * @return le chemin résolu.
     */
    default Path resolve(String path) {
        Path pathPath = Path.of(path);
        return pathPath.isAbsolute() ? pathPath : projectRoot().resolve(pathPath);
    }

    /**
     * Journal de la tâche (entrées tamponnées au nom de la tâche).
     *
     * @return le journal.
     */
    TaskLogger logger();

    /**
     * Puits de diagnostics structurés de la tâche (erreurs localisées, avertissements) —
     * distinct du journal texte : ces diagnostics sont exploitables par l'éditeur.
     *
     * @return le puits (puits vide par défaut).
     */
    default DiagnosticSink diagnostics() {
        return DiagnosticSink.NOOP;
    }

    /**
     * Jeton d'annulation du build.
     *
     * @return le jeton (à vérifier aux points sûrs).
     */
    CancellationFlag cancellation();

    /**
     * Vérifie l'annulation : lève {@link TaskCancelledException} si demandée.
     */
    default void checkCancelled() {
        cancellation().check();
    }

    /**
     * Observateur des téléchargements de la tâche : chaque transfert réseau visible
     * devient un événement structuré vers la coquille (progression en direct, plus un
     * silence jamais long). L'implémentation par défaut ignore — les tâches sans
     * réseau n'ont rien à rapporter.
     *
     * @return le consommateur d'événements de téléchargement (jamais nul).
     */
    default java.util.function.Consumer<jo.forge.api.BuildEvent.DownloadEvent>
    downloads() {
        return event -> {
        };
    }

    /**
     * Puits des événements de l'ARBRE D'OPÉRATIONS (protocole 12, §10 du rapport
     * d'analyse) : une tâche y ouvre ses SOUS-OPÉRATIONS (résolution d'une
     * configuration, téléchargement d'un fichier) avec {@code context.operationId()}
     * pour parent — début, progression cadencée, issue garantie. L'implémentation
     * par défaut ignore (contextes de test hors exécuteur).
     *
     * @return le consommateur d'événements d'opération (jamais nul).
     */
    default java.util.function.Consumer<jo.forge.api.BuildEvent.OperationEvent>
    operations() {
        return operation -> {
        };
    }

    /**
     * L'identifiant de l'opération de LA TÂCHE dans l'arbre (protocole 12) : le
     * parent des sous-opérations qu'elle émet. 0 avant le démarrage ou hors
     * exécuteur (les sous-opérations deviennent alors des racines).
     *
     * @return l'identifiant, ou 0.
     */
    default long operationId() {
        return 0;
    }

    /**
     * Identifiant du build en cours (pour horodater les événements de la tâche).
     *
     * @return l'identifiant (chaîne vide par défaut — exécutions hors build).
     */
    default String buildId() {
        return "";
    }

    /**
     * Marque la tâche comme exécutée DEPUIS UN CACHE : elle a produit ses sorties en
     * relisant un résultat mémorisé, sans recalculer (l'état rapporté à la coquille
     * sera {@code FROM_CACHE} au lieu de {@code SUCCEEDED} — parité avec le décompte
     * « from-cache » du moteur de référence).
     */
    default void markSinceCache() {
    }

    /**
     * Marque la tâche comme SANS SOURCE : elle n'avait aucune source à
     * traiter (ex. compileJava d'un module Kotlin pur) — l'état rapporté à la
     * coquille sera {@code NO_SOURCE} au lieu de {@code SUCCEEDED} (protocole
     * 16 ; dégradé SUCCEEDED pour les coquilles anciennes). Implémentation
     * par défaut : ignorée (contextes de test hors exécuteur).
     */
    default void markNoSource() {
    }

    /**
     * Pose le dernier message de progression de la tâche — il nourrit la pulsation
     * de l'exécuteur (décision D-17) : une tâche longue qui progresse par étapes
     * mesurables (ex. « dexage : 12/41 bibliothèques ») ne laisse plus un silence
     * opaque entre deux lignes de journal. Dernier appel gagnant ; chaîne vide pour
     * effacer. Implémentation par défaut : ignoré (contextes de test hors exécuteur).
     *
     * @param message le message de progression (jamais null).
     */
    default void progress(String message) {
    }

    /**
     * Le dernier message de progression posé par la tâche (chaîne vide si aucun).
     *
     * @return le message (jamais null).
     */
    default String messageProgress() {
        return "";
    }

    /**
     * Pose un COMPTEUR de tâche (chantier 0, banc de performances) : une mesure
     * quantitative de ce que la tâche a réellement fait — fichiers recompilés,
     * classes redexées, seaux repris du cache… Les compteurs alimentent la TRACE
     * JSON du build ({@code .forge/traces/<buildId>.json}, champ
     * {@code compteurs} de chaque tâche) : le banc les lit pour mesurer
     * l'incrémental, l'utilisateur les lit en post-mortem. Un même nom posé
     * plusieurs fois s'ADDITIONNE (compteur, pas indicateur) ; l'ordre des poses
     * est sans effet. Implémentation par défaut : ignoré (contextes de test hors
     * exécuteur).
     *
     * <p>Les compteurs ne traversent PAS le protocole : ils restent entre la
     * tâche et la trace — aucun bump de version de protocole, aucune dégradation
     * à prévoir pour les coquilles existantes.</p>
     *
     * @param name  le nom du compteur (jamais null ; convention du dépôt :
     *              français, ex. {@code recompiledFiles}).
     * @param value l'incrément à additionner.
     */
    default void counter(String name, long value) {
    }
}

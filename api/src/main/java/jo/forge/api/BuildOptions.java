package jo.forge.api;

import java.util.List;

/**
 * Options d'exécution d'un build, fixées par la coquille à partir de son environnement.
 *
 * <p>La coquille est la seule à connaître l'appareil (mémoire totale, ABI, préférences
 * utilisateur) : le moteur, pur Java, reçoit ces valeurs au lieu de les deviner.</p>
 *
 * <p>{@code consoleLevel} (protocole 4) est l'ARGUMENT de tri des sorties —
 * l'équivalent des {@code -q}/{@code -i}/{@code -d} de Gradle : le moteur n'émet sur
 * le canal que les entrées dont la sévérité atteint ce niveau. Le défaut
 * ({@code LIFECYCLE}) est la console de build classique : lignes de tâches et verdict.
 * La coquille reste libre de filtrer ENCORE pour son affichage — mais le tri de
 * référence, celui que fait le moteur, se pilote ici.</p>
 *
 * <p>{@code tasks} (protocole 5) est la CIBLE du build — l'équivalent des arguments
 * de {@code gradlew} ({@code gradlew :app:compileJava assemble}) : la liste des tâches
 * demandées, la clôture de leurs dépendances se calcule côté MOTEUR. Vide ou nulle
 * (le défaut, la forme historique) : tout le graphe du projet, comme hier. Les noms
 * de cycle de vie sont acceptés et résolus par le moteur : {@code assemble},
 * {@code clean}, {@code build} (protocole 6 — l'alias honnête, sorties +
 * vérifications existantes), les agrégats de vérification sous-tendus
 * ({@code check}/{@code lint}/{@code test}) et les agrégats de module
 * ({@code core:assemble}, {@code core:clean}) ; un nom inconnu échoue
 * proprement avec la liste des tâches disponibles.</p>
 *
 * <p>{@code language} (protocole 8) est la LANGUE des sorties du moteur — le
 * catalogue des messages vit côté moteur (une seule console, D-21) : la
 * coquille CHOISIT ({@code "fr"} ou {@code "en"}, comme les préférences
 * de l'utilisateur), le moteur compose, la coquille affiche sans rien
 * retoucher. {@code null} (la forme des coquilles anciennes) laisse le
 * moteur suivre SON défaut de processus ({@code --lang}, {@code FORGE_LANG},
 * puis le français historique) : aucune sortie ne change sans demande.</p>
 *
 * <p>{@code refreshDependencies} (protocole 10) est l'équivalent de
 * {@code --refresh-dependencies} : le cache négatif est IGNORÉ (chaque absence
 * est re-sondée) et les artefacts déjà en cache sont RE-VÉRIFIÉS contre les
 * sommes publiées par les dépôts — un artefact corrompu ou remplacé est
 * re-téléchargé (constats C1-C2 du rapport d'analyse : ajouter un dépôt doit
 * débloquer une dépendance, pas attendre l'expiration du marqueur).</p>
 *
 * <p>{@code remoteCache} (protocole 14) consulte le CACHE DISTANT de
 * bibliothèques précompilées (chantier 6) : les seaux de dex des bibliothèques
 * y sont servis signés (Ed25519, clé publique embarquée dans le moteur) et
 * VÉRIFIÉS contre l'empreinte de l'artefact source téléchargé de Maven — une
 * anomalie retombe sur le calcul local, signalée en WARN. {@code false} coupe
 * toute consultation distante (parité avec {@code offline}, qui la coupe aussi).</p>
 *
 * @param parallelism  nombre maximal de tâches exécutées en parallèle souhaité ;
 *                     le moteur peut le plafonner selon son propre budget.
 * @param lowMemory    mode basse mémoire : tas et budgets réduits, une seule travailleuse.
 * @param offline      mode hors ligne : aucune résolution réseau autorisée.
 * @param verbose      journal détaillé demandé (dérivé : {@code true} si et seulement
 *                     si {@code consoleLevel} vaut {@code DEBUG}).
 * @param totalRamMb   mémoire totale de l'appareil en Mo (indication, pas une limite).
 * @param abi          ABI de l'appareil (ex. {@code arm64-v8a}), pour les composants natifs.
 * @param consoleLevel niveau de console demandé au moteur (protocole 4) : sévérité
 *                     minimale des entrées de journal émises sur le canal ;
 *                     {@code null} accepté pour le défaut {@code LIFECYCLE}.
 * @param tasks        tâches demandées (protocole 5) : noms complets
 *                     ({@code app:compileJava}) ou de cycle de vie ({@code assemble},
 *                     {@code clean}, {@code build}, {@code core:assemble}) ;
 *                     {@code null} accepté pour le graphe complet.
 * @param language     langue des sorties du moteur (protocole 8) : {@code "fr"}
 *                     (défaut historique) ou {@code "en"} ; {@code null} accepté —
 *                     le moteur suit alors son défaut de processus
 *                     ({@code --lang}, {@code FORGE_LANG}, français).
 * @param refreshDependencies {@code --refresh-dependencies} : ignorer le cache
 *                     négatif et re-vérifier les artefacts en cache (protocole 10).
 * @param remoteCache    consulter le cache distant de bibliothèques précompilées
 *                     (protocole 14, chantier 6) ; le défaut vaut {@code true}
 *                     (la consultation est gratuite : un échec retombe sur le
 *                     calcul local).
 * @param rerunTasks        {@code --rerun-tasks} (protocole 17) : ignorer les
 *                     sorties à jour, tout re-exécuter.
 * @param continueOnFailure {@code --continue} (protocole 17) : continuer
 *                     après un échec pour exécuter les branches
 *                     indépendantes — le DÉFAUT de Gradle s'applique sans
 *                     lui (arrêt à la première tâche fautive).
 * @param dryRun            {@code --dry-run}/{@code -m} (protocole 17) :
 *                     construire le graphe, n'exécuter RIEN — chaque tâche
 *                     est dite SAUTÉE, verdict réussi.
 * @param excludedTasks     {@code -x <tâche>}/{@code --exclude-task}
 *                     (protocole 17) : retirer les tâches nommées (et leurs
 *                     dépendantes transitives) du graphe demandé.
 * @param testFilter        {@code --tests <filtre>} (protocole 17) : ne
 *                     lancer que les tests dont le nom correspond au
 *                     filtre (jokers {@code *} autorisés, {@code *Foyer}
 *                     comme Gradle).
 * @param consoleMode       {@code --console=plain|rich} (protocole 17) :
 *                     plain (le défaut) — une ligne par tâche à son issue ;
 *                     rich — l'en-tête au démarrage EN PLUS (la console
 *                     animée de Gradle).
 * @param profile           {@code --profile} (protocole 17) : écrire le
 *                     rapport de performance du build (une table des
 *                     tâches par durée, {@code .forge/profiles/}).
 */
public record BuildOptions(int parallelism, boolean lowMemory, boolean offline,
                           boolean verbose, long totalRamMb, String abi,
                           BuildEvent.LogEvent.LogLevel consoleLevel,
                           List<String> tasks,
                           String language, boolean refreshDependencies,
                           boolean remoteCache,
                           boolean rerunTasks, boolean continueOnFailure,
                           boolean dryRun, List<String> excludedTasks,
                           String testFilter, String consoleMode,
                           boolean profile) {

    /**
     * Construit les options avec le niveau de console, les tâches explicites et
     * la langue (protocole 8 — la forme courante de la coquille de référence).
     */
    public BuildOptions {
        if (consoleLevel == null) {
            consoleLevel = BuildEvent.LogEvent.LogLevel.LIFECYCLE;
        }
        // Le booléen historique suit le niveau : une seule source de vérité.
        verbose = consoleLevel == BuildEvent.LogEvent.LogLevel.DEBUG;
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
        // La langue reste TELLE QUELLE quand elle est absente (null) : c'est le
        // moteur qui suit son défaut de processus dans ce cas — le traduire en
        // « fr » ici volerait le choix d'un moteur lancé --lang=en.
        excludedTasks = excludedTasks == null ? List.of()
                : List.copyOf(excludedTasks);
    }

    /**
     * Construit les options SANS rafraîchissement (protocoles 2 à 13 — la
     * forme des coquilles actuelles : {@code refreshDependencies} faux, le
     * cache distant suit son défaut).
     *
     * @param parallelism parallélisme souhaité.
     * @param lowMemory   mode basse mémoire.
     * @param offline     mode hors ligne.
     * @param verbose     journal détaillé demandé (dérivé du niveau).
     * @param totalRamMb  mémoire totale de l'appareil en Mo.
     * @param abi         ABI de l'appareil.
     * @param consoleLevel niveau de console demandé (null → LIFECYCLE).
     * @param tasks       tâches demandées (null → graphe complet).
     * @param language    langue des sorties (null → défaut du moteur).
     */
    public BuildOptions(int parallelism, boolean lowMemory, boolean offline,
                        boolean verbose, long totalRamMb, String abi,
                        BuildEvent.LogEvent.LogLevel consoleLevel, List<String> tasks,
                        String language) {
        this(parallelism, lowMemory, offline, verbose, totalRamMb, abi,
                consoleLevel, tasks, language, false, true);
    }

    /**
     * Construit les options de la forme du protocole 14 (les options à la
     * Gradle suivent leurs défauts : les comportements de Gradle — protocole
     * 17).
     *
     * @param refreshDependencies {@code --refresh-dependencies}.
     * @param remoteCache    consulter le cache distant (protocole 14).
     */
    public BuildOptions(int parallelism, boolean lowMemory, boolean offline,
                        boolean verbose, long totalRamMb, String abi,
                        BuildEvent.LogEvent.LogLevel consoleLevel, List<String> tasks,
                        String language, boolean refreshDependencies,
                        boolean remoteCache) {
        this(parallelism, lowMemory, offline, verbose, totalRamMb, abi,
                consoleLevel, tasks, language, refreshDependencies, remoteCache,
                false, false, false, List.of(), null, "plain", false);
    }

    /**
     * Construit les options avec rafraîchissement (protocole 10) — le cache
     * distant suit son défaut (consulté).
     *
     * @param parallelism parallélisme souhaité.
     * @param lowMemory   mode basse mémoire.
     * @param offline     mode hors ligne.
     * @param verbose     journal détaillé demandé (dérivé du niveau).
     * @param totalRamMb  mémoire totale de l'appareil en Mo.
     * @param abi         ABI de l'appareil.
     * @param consoleLevel niveau de console demandé (null → LIFECYCLE).
     * @param tasks       tâches demandées (null → graphe complet).
     * @param language    langue des sorties (null → défaut du moteur).
     * @param refreshDependencies {@code --refresh-dependencies}.
     */
    public BuildOptions(int parallelism, boolean lowMemory, boolean offline,
                        boolean verbose, long totalRamMb, String abi,
                        BuildEvent.LogEvent.LogLevel consoleLevel, List<String> tasks,
                        String language, boolean refreshDependencies) {
        this(parallelism, lowMemory, offline, verbose, totalRamMb, abi,
                consoleLevel, tasks, language, refreshDependencies, true,
                false, false, false, List.of(), null, "plain", false);
    }

    /**
     * Construit les options à la console près (le graphe complet — forme du
     * protocole 4, compatibilité des appelants et des charges d'alors).
     *
     * @param parallelism parallélisme souhaité.
     * @param lowMemory   mode basse mémoire.
     * @param offline     mode hors ligne.
     * @param verbose     journal détaillé demandé.
     * @param totalRamMb  mémoire totale de l'appareil en Mo.
     * @param abi         ABI de l'appareil.
     * @param consoleLevel niveau de console demandé (null → LIFECYCLE).
     */
    public BuildOptions(int parallelism, boolean lowMemory, boolean offline,
                        boolean verbose, long totalRamMb, String abi,
                        BuildEvent.LogEvent.LogLevel consoleLevel) {
        this(parallelism, lowMemory, offline, verbose, totalRamMb, abi, consoleLevel,
                null, null);
    }

    /**
     * Construit les options avec le niveau de console et les tâches explicites
     * (protocole 5 — la langue suit le défaut du moteur).
     *
     * @param parallelism parallélisme souhaité.
     * @param lowMemory   mode basse mémoire.
     * @param offline     mode hors ligne.
     * @param verbose     journal détaillé demandé.
     * @param totalRamMb  mémoire totale de l'appareil en Mo.
     * @param abi         ABI de l'appareil.
     * @param consoleLevel niveau de console demandé (null → LIFECYCLE).
     * @param tasks       tâches demandées (null → graphe complet).
     */
    public BuildOptions(int parallelism, boolean lowMemory, boolean offline,
                        boolean verbose, long totalRamMb, String abi,
                        BuildEvent.LogEvent.LogLevel consoleLevel, List<String> tasks) {
        this(parallelism, lowMemory, offline, verbose, totalRamMb, abi, consoleLevel,
                tasks, null);
    }

    /**
     * Construit les options à l'ancienne (sans niveau de console ni tâches) — le booléen
     * {@code verbose} choisit : bavard → {@code DEBUG}, sinon → {@code LIFECYCLE}
     * (le défaut d'une console de build). Compatibilité des appelants et des
     * charges utiles d'avant le protocole 4.
     *
     * @param parallelism parallélisme souhaité.
     * @param lowMemory   mode basse mémoire.
     * @param offline     mode hors ligne.
     * @param verbose     journal détaillé demandé.
     * @param totalRamMb  mémoire totale de l'appareil en Mo.
     * @param abi         ABI de l'appareil.
     */
    public BuildOptions(int parallelism, boolean lowMemory, boolean offline,
                        boolean verbose, long totalRamMb, String abi) {
        this(parallelism, lowMemory, offline, verbose, totalRamMb, abi,
                verbose ? BuildEvent.LogEvent.LogLevel.DEBUG
                        : BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                null);
    }
}

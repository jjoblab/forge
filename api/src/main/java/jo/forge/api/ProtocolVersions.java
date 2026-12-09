package jo.forge.api;

/**
 * Versions du protocole d'échange coquille ↔ moteur.
 *
 * <p>La coquille et le moteur négocient à la poignée de main : chacun publie la plage de
 * versions qu'il accepte ({@code [min, max]}) et la coquille choisit la version commune la
 * plus haute. Une absence d'intersection est une erreur propre (trame {@code PROTOCOL_ERROR}
 * puis fermeture) — jamais un comportement indéfini
 * (voir {@code docs/conception.md}, décision D-07).</p>
 *
 * <p>Règles de compatibilité : toute évolution <em>rétrocompatible</em> (ajout d'un type de
 * trame, d'un champ en fin de charge utile) incrémente {@link #PROTOCOL_MAX} sans toucher
 * {@link #PROTOCOL_MIN} ; toute rupture incrémente {@link #PROTOCOL_MIN}.</p>
 */
public final class ProtocolVersions {

    /** Plus ancienne version de protocole comprise par ce module. */
    public static final int PROTOCOL_MIN = 1;

    /**
     * Plus récente version de protocole comprise par ce module.
     *
     * <p>Version 2 (additive) : événement de téléchargement
     * ({@code BuildEvent.DownloadEvent}), état de tâche {@code FROM_CACHE} et trame
     * {@code SYNC_BUILD}. Le moteur NE PULSE ces nouveautés que vers une coquille
     * ayant négocié la version 2 ; une coquille version 1 reçoit les dégradations
     * équivalentes (journal INFO, {@code SUCCEEDED}, refus propre de la trame).</p>
     *
     * <p>Version 3 (additive) : événement de pulsation
     * ({@code BuildEvent.HeartbeatEvent}) — une tâche longue est vivante et visible
     * (nom, dernier message de progression, temps écoulé), le silence n'est plus
     * interprétable comme un plantage. Le moteur n'émet la pulsation QUE vers une
     * coquille ayant négocié la version 3 ; une coquille plus ancienne ne la reçoit
     * pas (le silence d'avant restait la norme pour elle).</p>
     *
     * <p>Version 4 (additive) : la console appartient au moteur (décision D-21). Le
     * moteur compose les lignes de la console de build (lignes de tâches, verdict,
     * diagnostics, téléchargements finis — niveau {@code LIFECYCLE} nouveau) et la
     * coquille se contente d'afficher ce qu'elle reçoit ; le tri des sorties devient
     * un argument ({@code BuildOptions.consoleLevel}, équivalent des
     * {@code -q}/{@code -i}/{@code -d} de Gradle) que le moteur APPLIQUE à l'émission.
     * Une coquille plus ancienne négocie la version 3 : le moteur ne compose aucune
     * ligne (elle les composait elle-même hier — rien ne double), le niveau
     * {@code LIFECYCLE} ne part jamais sur le canal, et une charge de requête sans
     * niveau de console reste lisible (lecteur tolérant, {@code verbose} dérivé).</p>
     *
     * <p>Version 5 (additive) : le répertoire des tâches appartient au moteur
     * (décision D-22). Nouvelles trames {@code TASKS_REQUEST}/{@code TASKS} : le
     * moteur énumère ce qui peut tourner (descripteurs : nom, groupe, description,
     * dépendances, tâches de cycle de vie {@code assemble}/{@code clean}) — la
     * coquille affiche, elle ne devine plus. La CIBLE du build devient un argument
     * ({@code BuildOptions.tasks}, l'équivalent des arguments de {@code gradlew}) :
     * le moteur calcule la clôture des dépendances, résout les noms de cycle de vie
     * et échoue proprement sur un nom inconnu avec les candidats. Une coquille plus
     * ancienne négocie la version 4 : jamais de trame {@code TASKS_REQUEST} vers elle
     * (refus côté client avant émission), et une charge de build sans liste de
     * tâches reste le graphe complet — la forme d'alors (lecteur tolérant).</p>
     *
     * <p>Version 6 (additive) : le répertoire parle par sous-ensembles et les
     * alias deviennent honnêtes (décision D-23). {@code TasksRequest} gagne
     * {@code modules} (liste en fin de charge — lecteur tolérant, la forme d'avant
     * reste « tout le projet » ; un moteur plus ancien ignore l'excédent, la trame
     * est bornée) : la vue d'un sous-ensemble énumère les concrets des modules
     * demandés et leurs agrégats propres {@code module:assemble} /
     * {@code module:clean} — l'équivalent de {@code gradlew :core:tasks}. Nouvel
     * alias {@code build}, HONNÊTE : il agrège les terminales ET les tâches de
     * vérification qui EXISTENT (aujourd'hui aucune — ses dépendances et sa
     * description le disent, il vaut exactement {@code assemble} et grandira seul
     * quand les vérifications existeront). {@code check}/{@code lint}/{@code test}
     * apparaissent dans le répertoire SI ET SEULEMENT SI des tâches de vérification
     * ({@code :lint}/{@code :test}) existent dans le graphe — aucun alias
     * prometteur ; un module inconnu est refusé avec les modules disponibles.</p>
     *
     * <p>Version 7 (additive, R3) : la fin d'un build porte son annulation en
     * champ TYPÉ. {@code BuildFinished} gagne {@code cancelled} (booléen en fin de
     * charge — un moteur plus ancien ne l'écrit pas, le lecteur tolère la fin de
     * charge : {@code available()} garde la compatibilité) : la nature de la fin
     * ne dépend plus du TEXTE du message (constat L-4 : un échec dont le message
     * contenait « annulé » était affiché comme une annulation). Même version, le
     * verdict et les lignes de diagnostics se composent sans redondance, la
     * durée sous la seconde s'affiche en millisecondes, et la ligne de
     * diagnostic porte sa sévérité ({@code error:}/{@code warning:}) et sa
     * colonne (constats L-3, L-4).</p>
     *
     * <p>Version 8 (additive) : la LANGUE des sorties du moteur devient un
     * ARGUMENT ({@code BuildOptions.language}, {@code "fr"}/{@code "en"}, nul
     * pour une coquille plus ancienne — le moteur suit alors son défaut de
     * processus {@code --lang}/{@code FORGE_LANG}, français historique). Le
     * catalogue des messages vit côté moteur ({@code Texts}, une seule
     * console — D-21) : la coquille choisit, le moteur compose, la coquille
     * affiche sans rien retoucher — exactement comme le niveau de console
     * (protocole 4), la cible (protocole 5) et le sous-ensemble (protocole 6).
     * Les textes français par défaut sont STRICTEMENT inchangés : aucune
     * coquille installée ne voit ses sorties changer sans demander
     * {@code "en"}.</p>
     * <p>Version 9 (additive) : le contrat du téléchargement se complète (constats
     * B1-B3 du rapport d'analyse) — chaque {@code DownloadEvent} porte l'identifiant
     * unique du transfert (la ressource n'est plus jamais vide en cours de transfert :
     * deux téléchargements parallèles se distinguent), la tâche qui télécharge, la
     * coordonnée Maven et le dépôt d'origine (vides si inconnus), et une issue
     * {@code failed} : tout transfert DÉBUTÉ est CLOS — succès ou échec (réseau,
     * intégrité refusée, annulation) — une coquille ne garde plus jamais une barre
     * « en cours » orpheline. Champs additifs en fin de charge : un lecteur plus
     * ancien les ignore, un moteur plus ancien ne les écrit pas.</p>
     * <p>Version 13 (additive, chantier 1 de la feuille de route) : trame
     * {@code MEMORY_PRESSURE} coquille → moteur. La coquille est la composante
     * VISIBLE du processus : elle seule reçoit {@code onTrimMemory} d'Android.
     * La trame — SANS réponse, c'est une notification — dit au moteur de
     * relayer la pression à son travailleur de compilation chaud (vidage des
     * caches, ou arrêt franc si critique : il redémarrera paresseusement).
     * Une coquille ne l'envoie qu'après avoir négocié 13 ; une trame
     * {@code MEMORY_PRESSURE} d'un canal qui n'a pas négocié cette version
     * dénonce un canal désordonné — refus {@code PROTOCOL_ERROR}, jamais un
     * build tué.</p>
     * <p>Version 12 (additive) : arbre d'opérations ({@code OperationStarted},
     * {@code OperationProgress}, {@code OperationFinished} — §10 du rapport
     * d'analyse, constats B7-B8) : chaque nœud du build (build, tâche,
     * résolution d'une configuration, téléchargement) expose un début, une
     * progression CADENCÉE (250 ms — la pulsation de 30 s reste le signe de
     * vie) et une issue garantie, avec identifiant et parent — une application
     * affiche l'arbre « Build › tâche › configuration › fichier » et plusieurs
     * barres en parallèle sans analyser le texte. Trois NOUVEAUX types de
     * trames internes : le moteur ne les émet qu'à partir de cette version,
     * une coquille plus ancienne n'en reçoit AUCUN (le {@code DownloadEvent}
     * continue d'être dérivé des mêmes opérations pour elle).</p>
     * <p>Version 11 (additive) : {@code TaskStateEvent.cancelled} (constat §5
     * du rapport d'analyse) — l'état du fil reste {@code FAILED} (un lecteur
     * ancien le lit comme avant), la console dit « — ANNULÉE » au lieu du
     * mensonge « — ÉCHOUÉE » : une annulation n'est pas un échec. Champ en fin
     * de charge, lecture tolérante.</p>
     * <p>Version 10 (additive) : {@code BuildOptions.refreshDependencies} —
     * l'équivalent de {@code --refresh-dependencies} (constats C1-C2 du rapport
     * d'analyse). Le moteur ignore le cache négatif (chaque absence re-sondée)
     * et re-vérifie les artefacts en cache contre les sommes publiées. Champ
     * additif en fin de charge de la requête : une coquille plus ancienne
     * l'ignore, un moteur plus ancien ne l'écrit pas (faux par défaut).</p>
     * <p>Version 14 (additive, chantier 6) : {@code BuildOptions.remoteCache}
     * — le cache distant de bibliothèques précompilées (seaux de dex signés
     * Ed25519, vérifiés contre l'empreinte de l'artefact source), et
     * {@code DownloadEvent.fileKind} ({@code PREDEX} pour un seau rapporté du
     * cache distant). Champs additifs en fin de charge : une coquille plus
     * ancienne les ignore, un moteur plus ancien ne les écrit pas (cache
     * consulté par défaut, nature vide).</p>
     * <p>Version 15 (additive, chantier 8 — Forge fournisseur de l'espace de
     * travail pour l'IDE consommateur (code-lsp historique)) : le protocole « espace de travail ». Nouvelles
     * trames {@code WORKSPACE_OPEN}/{@code WORKSPACE_MODEL} (le modèle vu par
     * l'éditeur : modules, racines sources ET générées, niveau Java, Kotlin,
     * écarts d'import), {@code WORKSPACE_CLASSPATH}/{@code WORKSPACE_CLASSPATHS}
     * (entrées ordonnées avec sha256 par portée compile/test/ksp/processors),
     * {@code WORKSPACE_ANDROID}/{@code WORKSPACE_ANDROID_DATA} (champ pour champ
     * {@code ContractAndroidEngine} de lspjava, plus {@code android.jar} et par
     * AAR son répertoire explosé, son manifeste, son {@code res/} et son
     * {@code R.txt}), {@code WORKSPACE_PREPARE}/{@code WORKSPACE_PREPARED} (les
     * générations utiles à l'éditeur SEULES — résolution, BuildConfig,
     * ViewBinding, KSP, Hilt — jamais compilation ni dex),
     * {@code WORKSPACE_ANALYZE_KOTLIN}/{@code WORKSPACE_KOTLIN_ANALYSIS} (la
     * compilation K2 incrémentale sans écriture de sortie, travailleur chaud,
     * contenus non enregistrés compris — la version du document revient avec les
     * diagnostics) et les notifications SANS réponse {@code WORKSPACE_CHANGED}
     * (un module, ce qui a changé : classpath, sources générées, modèle,
     * android) et {@code WORKSPACE_DIAGNOSTICS} (les diagnostics de build
     * groupés par fichier). Une coquille qui n'a pas négocié 15 ne peut pas
     * envoyer les requêtes (refus {@code PROTOCOL_ERROR} côté moteur, motif
     * {@code TASKS_REQUEST}) et ne reçoit AUCUNE notification workspace (le
     * silence d'avant reste sa norme). Le modèle gagne les champs
     * {@code compileSdk}, {@code nonTransitiveRClass} et {@code nonFinalResIds}
     * (lecture DSL + gradle.properties, défauts AGP 8).</p>
     */
    /**
     * Protocole 16 : l'état de tâche {@code NO_SOURCE} (une tâche sans
     * sources — compileJava d'un module Kotlin pur — le DIT au lieu de
     * réussir silencieusement ; parité avec le vocabulaire Gradle). Une
     * coquille qui n'a pas négocié 16 reçoit SUCCEEDED à la place (dégradation
     * côté moteur, comme FROM_CACHE en protocole 2) : l'ancien décodage
     * refuserait le code filaire 7.
     */
    public static final int PROTOCOL_NO_SOURCE = 16;

    /**
     * Protocole 17 : les OPTIONS à la Gradle ({@code --rerun-tasks},
     * {@code --continue}, {@code --dry-run}/{@code -m}, {@code -x <tâche>},
     * {@code --tests <filtre>}, {@code --console=plain|rich},
     * {@code --profile}) rejoignent {@code BuildOptions} — additions en fin
     * de charge utile, lecture tolérante (une coquille plus ancienne ne les
     * envoie pas : les défauts de Gradle s'appliquent, un moteur plus ancien
     * ne les lit pas).
     */
    public static final int PROTOCOL_GRADLE_OPTIONS = 17;

    public static final int PROTOCOL_MAX = 17;

    private ProtocolVersions() {
        // Constantes uniquement : pas d'instanciation.
    }
}

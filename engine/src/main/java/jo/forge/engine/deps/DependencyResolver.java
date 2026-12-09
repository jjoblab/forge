package jo.forge.engine.deps;

import jo.forge.engine.model.DependencyScope;
import jo.forge.engine.tasks.TaskCancelledException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.security.MessageDigest;
import java.util.function.Consumer;

/**
 * Résolveur de dépendances Maven : marche transitive, POM effectifs (parents,
 * propriétés, gestion de dépendances, nomenclatures importées, relogements),
 * <strong>métadonnées de module Gradle</strong> (sélection de variante — le chemin
 * obligatoire des bibliothèques androidx/compose, dont les POMs pont sont
 * inutilisables), médiation de versions, cache hors ligne, intégrité vérifiée,
 * AAR explosés (classes, res, assets, manifeste).
 *
 * <p>Sémantique des portées (miroir des bibliothèques Java Gradle) : une racine
 * {@code api} expose sa fermeture transitive au classpath de compilation des
 * modules frères ; une racine {@code implementation} l'expose aussi au classpath
 * de compilation de SON PROPRE module (correction v0.2.15 : parité Gradle — le
 * code d'une application compose référence les types que sa bibliothèque
 * déclare en api, sinon il ne compile pas) sans l'exporter aux frères ;
 * {@code compileOnly} n'est que compilation ; {@code runtimeOnly} n'est
 * qu'exécution.</p>
 *
 * <p><b>Métadonnées Gradle</b> (v0.2.15) : quand une coordonnée publie un
 * {@code .module}, la marche suit la variante SÉLECTIONNÉE pour la cible du
 * module (Android → {@code -android}, JVM → {@code -jvm}) : ses dépendances
 * (api → compilation, runtime-seulement → exécution), ses contraintes
 * d'alignement (elles participent à la médiation sans tirer de nœud), la
 * redirection {@code available-at} (portée par le mécanisme de relogement
 * existant) et le nom de FICHIER de l'artefact ({@code ui-release.aar} au lieu
 * du nom Maven conventionnel). Un {@code .module} absent ou sans variante
 * convenable retombe au POM — le chemin historique. Les plages Maven EXACTES
 * {@code [1.2.3]} (le pont des éditeurs Gradle) valent la version délimitée ;
 * toute autre plage est refusée nommément.</p>
 *
 * <p>Bornes explicites (le moteur de référence coupe silencieusement — constat
 * consigné ; nous échouons avec un diagnostic) : nombre de nœuds, profondeur, nombre
 * de relogements.</p>
 *
 * <p><b>Marche parallèle par vagues</b> (rapport appareil v0.4.12 : 135 paquets
 * de 8-10 Mo résolus en plus de dix minutes — un descripteur à la fois, chacun
 * plusieurs allers-retours réseau) : les descripteurs d'une même vague BFS se
 * chargent en parallèle, les artefacts retenus se téléchargent en parallèle,
 * et l'ORDRE des classpaths produits reste exactement celui de la marche
 * séquentielle (l'ordre du classpath est une sémantique de compilation) ; les
 * choix de versions convergent en au plus deux passes (re-marche forcée si la
 * médiation change une version développée).</p>
 *
 * <p><b>Cache de résolution</b> (v0.2.21, décision D-13) : {@code resolve(module, …)}
 * consulte d'abord le résultat mémorisé ({@link ResolutionResultCache}) — une
 * résolution déjà faite, aux entrées identiques et artefacts toujours en cache, se
 * relit SANS marche ni réseau ; le résultat d'une marche complète y est mémorisé.
 * Les racines {@code -SNAPSHOT} contournent ce cache (versions volatiles).</p>
 *
 * <p><b>Annulation et progression</b> (v0.2.21) : un fournisseur d'annulation coupe
 * la marche et les téléchargements ({@link TaskCancelledException}) ; un observateur
 * ({@link ProgressionTéléchargement}) reçoit chaque transfert au fil de l'eau.</p>
 */
public final class DependencyResolver {

    /** Les relogements déjà dits (une fois par processus et par saut —
     *  rapport appareil v0.4.13, §2.4.5). */
    private static final java.util.Set<String> RELOCATIONS_SAID =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Nombre maximal de nœuds explorés avant échec avec diagnostic. */
    public static final int BOUNDED_NODES = 1000;

    /** Profondeur transitive maximale. */
    public static final int BOUNDED_DEPTH = 60;

    /** Nombre maximal de relogements suivis pour une coordonnée. */
    public static final int BOUNDED_RELOCATIONS = 5;

    /**
     * Descripteurs et artefacts menés EN PARALLÈLE (rapport appareil v0.4.12) :
     * la marche et les téléchargements sont bornés en E/S, pas en calcul — au
     * plus six transferts concurrents (Gradle et le moteur de référence
     * travaillent par vagues équivalentes), au moins DEUX (le seuil des vagues
     * de la marche), et jamais plus que le nombre de processeurs : sur une
     * machine à deux cœurs, six fils ne font que se disputer le temps (le banc
     * de performance du service d'espace de travail l'a mesuré).
     */
    public static final int PARALLELISM = Math.min(6,
            Math.max(2, Runtime.getRuntime().availableProcessors()));

    /** Verrou des émissions d'avertissements (les vagues parlent en parallèle). */
    private final Object lockWarnings = new Object();

    private final List<String> repositories;
    private final ResolverCache cache;
    private final boolean offline;
    private final HttpTransport transport;
    /** La langue des messages (constat §6 : plus de français codé en dur). */
    private final jo.forge.engine.text.Texts texts;
    private final Consumer<String> warnings;
    private final boolean targetAndroid;
    private final int apiTarget;
    private final ResolutionResultCache cacheResolution;
    private final BooleanSupplier cancellation;
    private final DownloadProgress progress;

    /** Rafraîchissement demandé (C1-C2) : ignorer le cache négatif, re-vérifier le cache. */
    private final boolean refresh;

    /** La dernière résolution a-t-elle été relue du cache (sans marche ni réseau) ? */
    private boolean lastSinceCache;

    /** Une dépendance racine demandée par un module. */
    public record RootDependency(Coordinate coordinate, DependencyScope scope) {
    }

    /**
     * Un artefact résolu, prêt pour un classpath : jar pur, ou AAR dont
     * {@code jar} désigne le {@code classes.jar} explosé dans le cache et
     * {@code exploded} le répertoire d'explosion (res, assets, manifeste —
     * consommés par la chaîne Android).
     *
     * @param coordinate coordonnée RÉSOLUE (après relogement/métadonnées).
     * @param jar        le jar à mettre au classpath (classes.jar pour un AAR).
     * @param sha256     somme de contenu (facultative).
     * @param packaging  {@code jar} ou {@code aar}.
     * @param exploded   répertoire d'explosion (AAR), sinon null.
     */
    public record ResolvedJar(Coordinate coordinate, Path jar, String sha256,
                              String packaging, Path exploded) {

        /** Forme jar simple (compatibilité des appelants historiques). */
        public ResolvedJar(Coordinate coordinate, Path jar, String sha256) {
            this(coordinate, jar, sha256, "jar", null);
        }
    }

    /** Résultat de la résolution d'un module. */
    public record Result(List<ResolvedJar> compileClasspath,
                         List<ResolvedJar> runtimeClasspath) {
    }

    /** Dépendance transitive retenue dans le graphe (pour la médiation et les ensembles). */
    private record Edge(Coordinate since, Coordinate to, String carriedMaven,
                         boolean optional) {
    }

    /**
     * Dépendance SANS version rencontrée en marche (v0.4.4) : résolue en fin de
     * marche par adoption de la version du graphe — la cible est une identité
     * (groupe:artefact), pas une coordonnée : la version n'existe pas encore.
     */
    private record Deferred(Coordinate since, Gav target, String carriedMaven,
                             boolean optional) {
    }

    /** Demande en file d'attente de la marche. */
    private record Request(Coordinate coordinate, int distance, Set<Gav> exclusions,
                           List<String> path) {
    }

    /** POM effectif : gestion + dépendances prêtes à consommer (+ relogement éventuel). */
    private record PomEffective(Coordinate coordinate, String packaging,
                               Map<Gav, String> managed, List<RawPom.PomDep> dependencies,
                               Coordinate relocation) {
    }

    /**
     * Crée le résolveur (cible JVM, sans borne de niveau d'API).
     *
     * @param dépôts        URLs des dépôts (HTTPS exigé, boucle locale tolérée).
     * @param cache         cache persistant (réplique Maven, hors ligne).
     * @param horsLigne     aucun accès réseau : cache seul, échec clair sinon.
     * @param avertissements consommateur d'avertissements.
     */
    public DependencyResolver(List<String> repositories, ResolverCache cache, boolean offline,
                               Consumer<String> warnings) {
        this(repositories, cache, offline, warnings, false, -1);
    }

    /**
     * Crée le résolveur pour la cible d'un module.
     *
     * @param dépôts        URLs des dépôts (HTTPS exigé, boucle locale tolérée).
     * @param cache         cache persistant (réplique Maven, hors ligne).
     * @param horsLigne     aucun accès réseau : cache seul, échec clair sinon.
     * @param avertissements consommateur d'avertissements.
     * @param cibleAndroid  module Android : les métadonnées Gradle sélectionnent
     *                      les variantes {@code -android} (sinon {@code -jvm}).
     * @param apiCible      niveau d'API de compilation du module (borne
     *                      {@code minCompileSdk} des AAR ; négatif : sans borne).
     */
    public DependencyResolver(List<String> repositories, ResolverCache cache, boolean offline,
                               Consumer<String> warnings, boolean targetAndroid,
                               int apiTarget) {
        this(repositories, cache, offline, warnings, targetAndroid, apiTarget,
                null, null, null);
    }

    /**
     * Crée le résolveur complet pour la cible d'un module.
     *
     * @param dépôts          URLs des dépôts (HTTPS exigé, boucle locale tolérée).
     * @param cache           cache persistant (réplique Maven, hors ligne).
     * @param horsLigne       aucun accès réseau : cache seul, échec clair sinon.
     * @param avertissements  consommateur d'avertissements.
     * @param cibleAndroid    module Android : les métadonnées Gradle sélectionnent
     *                        les variantes {@code -android} (sinon {@code -jvm}).
     * @param apiCible        niveau d'API de compilation du module (borne
     *                        {@code minCompileSdk} des AAR ; négatif : sans borne).
     * @param cacheRésolution cache du résultat de résolution par module (null :
     *                        désactivé — tests et usages outils).
     * @param annulation      fournisseur d'annulation (null : jamais annulé) ; testé
     *                        à chaque nœud de la marche et à chaque tampon réseau.
     * @param progression     observateur des téléchargements (null : silencieux).
     */
    public DependencyResolver(List<String> repositories, ResolverCache cache, boolean offline,
                               Consumer<String> warnings, boolean targetAndroid,
                               int apiTarget, ResolutionResultCache cacheResolution,
                               BooleanSupplier cancellation,
                               DownloadProgress progress) {
        this(repositories, cache, offline, warnings, targetAndroid, apiTarget,
                cacheResolution, cancellation, progress, false);
    }

    /**
     * Crée le résolveur avec rafraîchissement et LANGUE du build (constat §6 :
     * les avertissements et les échecs du résolveur se composent dans la
     * langue demandée, comme le reste de la console).
     *
     * @param dépôts        dépôts Maven (URLs, HTTPS exigé ou boucle locale).
     * @param cache         réplique Maven locale.
     * @param horsLigne     mode hors ligne (cache seul, jamais de réseau).
     * @param avertissements consommateur d'avertissements.
     * @param cibleAndroid  la résolution cible Android (variante -android des artefacts).
     * @param apiCible      niveau d'API cible (choix de android.jar).
     * @param cacheRésolution cache des résultats de résolution (D-13).
     * @param annulation    fournisseur d'annulation (null : jamais annulé).
     * @param progression   observateur des téléchargements (null : silencieux).
     * @param rafraîchir    équivalent {@code --refresh-dependencies}.
     * @param texts         le catalogue de la langue du build.
     */
    public DependencyResolver(List<String> repositories, ResolverCache cache, boolean offline,
                               Consumer<String> warnings, boolean targetAndroid,
                               int apiTarget, ResolutionResultCache cacheResolution,
                               BooleanSupplier cancellation,
                               DownloadProgress progress, boolean refresh,
                               jo.forge.engine.text.Texts texts) {
        this(repositories, cache, offline, warnings, targetAndroid, apiTarget,
                cacheResolution, cancellation, progress, refresh, texts, false);
    }

    /**
     * Crée le résolveur avec rafraîchissement ({@code --refresh-dependencies},
     * constats C1-C2, protocole 10) : le cache négatif est IGNORÉ (chaque
     * absence re-sondée) et les artefacts déjà en cache sont RE-VÉRIFIÉS
     * contre les sommes publiées — un artefact corrompu ou remplacé est
     * re-téléchargé.
     *
     * @param dépôts        dépôts Maven (URLs, HTTPS exigé ou boucle locale).
     * @param cache         réplique Maven locale.
     * @param horsLigne     mode hors ligne (cache seul, jamais de réseau).
     * @param avertissements consommateur d'avertissements.
     * @param cibleAndroid  la résolution cible Android (variante -android des artefacts).
     * @param apiCible      niveau d'API cible (choix de android.jar).
     * @param cacheRésolution cache des résultats de résolution (D-13).
     * @param annulation    fournisseur d'annulation (null : jamais annulé).
     * @param progression   observateur des téléchargements (null : silencieux).
     * @param rafraîchir    ignorer le cache négatif et re-vérifier le cache.
     */
    public DependencyResolver(List<String> repositories, ResolverCache cache, boolean offline,
                               Consumer<String> warnings, boolean targetAndroid,
                               int apiTarget, ResolutionResultCache cacheResolution,
                               BooleanSupplier cancellation,
                               DownloadProgress progress, boolean refresh) {
        this(repositories, cache, offline, warnings, targetAndroid, apiTarget,
                cacheResolution, cancellation, progress, refresh,
                jo.forge.engine.text.Texts.FRENCH, false);
    }

    /** Le constructeur maître (langue en dernier — voir la surcharge documentée). */
    private DependencyResolver(List<String> repositories, ResolverCache cache, boolean offline,
                               Consumer<String> warnings, boolean targetAndroid,
                               int apiTarget, ResolutionResultCache cacheResolution,
                               BooleanSupplier cancellation,
                               DownloadProgress progress, boolean refresh,
                               jo.forge.engine.text.Texts texts, boolean marker) {
        this.refresh = refresh;
        this.texts = texts == null ? jo.forge.engine.text.Texts.FRENCH : texts;
        this.repositories = repositories.stream()
                .map(repository -> repository.endsWith("/") && repository.length() > 1
                        ? repository.substring(0, repository.length() - 1) : repository)
                .toList();
        this.cache = cache;
        this.offline = offline;
        // Les vagues de marche et les téléchargements d'artefacts émettent leurs
        // avertissements depuis PLUSIEURS fils : le consommateur de l'appelant
        // peut être un simple ArrayList (tests) ou un journal de tâche — l'émission
        // passe donc par un verrou, jamais par la concurrence nue.
        Consumer<String> sink = warnings == null ? message -> { } : warnings;
        this.warnings = message -> {
            synchronized (lockWarnings) {
                sink.accept(message);
            }
        };
        this.targetAndroid = targetAndroid;
        this.apiTarget = apiTarget;
        this.cacheResolution = cacheResolution;
        this.cancellation = cancellation;
        this.progress = progress == null
                ? new DownloadProgress() { } : progress;
        this.transport = new HttpTransport(this.warnings, cancellation,
                this.progress, texts);
        this.repositories.forEach(this.transport::verifyUrlRepository);
        if (this.repositories.isEmpty()) {
            throw new ResolverException(
                    "Aucun dépôt déclaré : ajoutez « repositories » dans forge.json");
        }
    }

    /**
     * Résout les dépendances d'un module et télécharge les jars retenus (sans cache
     * de résolution — usages outils et tests).
     *
     * @param racines dépendances directes du module (coordonnée + portée Forge).
     * @param politique médiation de versions.
     * @return les classpaths de compilation et d'exécution, ordonnés, sans doublon.
     * @throws ResolverException si une dépendance est introuvable, si un conflit est
     *                           refusé, ou si une borne est dépassée (toujours avec
     *                           diagnostic actionnable).
     */
    public Result resolve(List<RootDependency> roots, ConflictPolicy policy) {
        return resolve(null, roots, policy);
    }

    /**
     * Résout les dépendances d'un module, avec cache de résolution : une résolution
     * aux entrées identiques, dont tous les artefacts restent en cache, se relit
     * SANS marche ni réseau (décision D-13) ; sinon la marche s'exécute et son
     * résultat est mémorisé pour la prochaine fois.
     *
     * @param module    nom du module (clé du cache de résolution ; null : pas de
     *                  cache).
     * @param racines   dépendances directes du module (coordonnée + portée Forge).
     * @param politique médiation de versions.
     * @return les classpaths de compilation et d'exécution, ordonnés, sans doublon.
     * @throws ResolverException     si une dépendance est introuvable, si un conflit
     *                               est refusé, ou si une borne est dépassée.
     * @throws TaskCancelledException si l'annulation est demandée pendant la marche
     *                               ou un téléchargement.
     */
    public Result resolve(String module, List<RootDependency> roots,
                          ConflictPolicy policy) {
        lastSinceCache = false;
        String fingerprint = null;
        if (module != null && cacheResolution != null
                && ResolutionResultCache.cacheable(roots)) {
            fingerprint = ResolutionResultCache.fingerprint(roots, repositories, targetAndroid,
                    apiTarget, policy);
            Optional<ResolutionResultCache.Memory> memory =
                    cacheResolution.read(module, fingerprint);
            if (memory.isPresent() && artefactsPresent(memory.get())) {
                try {
                    Result relue = relire(memory.get());
                    lastSinceCache = true;
                    return relue;
                } catch (ResolverException replayed) {
                    // Relecture impossible (AAR corrompu entre-temps…) : la marche
                    // reprend la main — un cache défaillant ne bloque jamais.
                }
            }
        }
        Result result = resolvePerWalk(roots, policy);
        if (fingerprint != null) {
            cacheResolution.write(module, fingerprint,
                    cache(result.compileClasspath()),
                    cache(result.runtimeClasspath()));
        }
        return result;
    }

    /**
     * La dernière résolution a-t-elle été relue du cache (sans marche ni réseau) ?
     *
     * @return {@code true} si le cache de résolution a répondu.
     */
    public boolean lastSinceCache() {
        return lastSinceCache;
    }

    /**
     * Tous les artefacts d'un résultat mémorisé existent-ils toujours en cache ?
     * Une coordonnée peut figurer dans les DEUX classpaths (compile et runtime) :
     * le dédoublonnage n'est qu'une optimisation, jamais un échec.
     */
    private boolean artefactsPresent(ResolutionResultCache.Memory memory) {
        Set<Coordinate> verified = new HashSet<>();
        for (ResolutionResultCache.EnteredCached entered : memory.compile()) {
            if (verified.add(entered.coordinate())
                    && !cache.aArtefact(entered.coordinate(),
                    "." + entered.packaging())) {
                return false;
            }
        }
        for (ResolutionResultCache.EnteredCached entered : memory.runtime()) {
            if (verified.add(entered.coordinate())
                    && !cache.aArtefact(entered.coordinate(),
                    "." + entered.packaging())) {
                return false;
            }
        }
        return true;
    }

    /** Rejoue un résultat mémorisé : artefacts déjà en cache, explosion AAR au besoin. */
    private Result relire(ResolutionResultCache.Memory memory) {
        List<ResolvedJar> compilation = new ArrayList<>();
        for (ResolutionResultCache.EnteredCached entered : memory.compile()) {
            compilation.add(completeArtefact(entered.coordinate(), entered.packaging()));
        }
        List<ResolvedJar> execution = new ArrayList<>();
        for (ResolutionResultCache.EnteredCached entered : memory.runtime()) {
            execution.add(completeArtefact(entered.coordinate(), entered.packaging()));
        }
        return new Result(compilation, execution);
    }

    /** Mémorise un classpath résolu (coordonnée finale + empaquetage). */
    private static List<ResolutionResultCache.EnteredCached> cache(
            List<ResolvedJar> classpath) {
        List<ResolutionResultCache.EnteredCached> entries = new ArrayList<>();
        for (ResolvedJar jar : classpath) {
            entries.add(new ResolutionResultCache.EnteredCached(
                    jar.coordinate(), jar.packaging()));
        }
        return entries;
    }

    /** La marche complète : médiation, fermetures, téléchargement des retenus. */
    private Result resolvePerWalk(List<RootDependency> roots,
                                       ConflictPolicy policy) {
        // La marche et les téléchargements partagent un même bassin de fils
        // (rapport appareil v0.4.12) : six transferts concurrents, l'ordre des
        // résultats reste celui de la marche.
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(PARALLELISM,
                        threadsOfResolution());
        try {
            return resolveWalked(roots, policy, pool);
        } finally {
            pool.shutdownNow();
        }
    }

    /** La marche et ses fermetures, menées sur le bassin de fils fourni. */
    private Result resolveWalked(List<RootDependency> roots, ConflictPolicy policy,
                                 java.util.concurrent.ExecutorService pool) {
        Map<Coordinate, PomEffective> poms = new HashMap<>();
        Map<Gav, Set<String>> versionsRequested = new LinkedHashMap<>();
        Map<Gav, List<List<String>>> paths = new LinkedHashMap<>();
        Set<Gav> identities = new LinkedHashSet<>();
        List<Edge> edges = new ArrayList<>();

        // Première passe : marche avec les versions déclarées ; médiation PAR
        // FAMILLE de capacités ; si elle change une version développée, seconde
        // passe forcée (convergence). Les familles se CUMULENT entre les passes :
        // un lien de relogement découvert en première passe reste valable quand
        // la seconde n'emprunte plus ce chemin.
        Walk walk = walk(roots, null, poms, versionsRequested, paths,
                identities, edges, pool);
        Map<Gav, Gav> families = new LinkedHashMap<>(walk.families());
        Map<Gav, String> chosen = mediate(versionsRequested, paths, policy,
                representatives(families));
        if (diverges(walk.developed(), chosen, representatives(families))) {
            poms.clear();
            versionsRequested = new LinkedHashMap<>();
            paths = new LinkedHashMap<>();
            identities = new LinkedHashSet<>();
            edges = new ArrayList<>();
            // Version retenue par famille, posée sur CHAQUE gav de la famille :
            // une passerelle forcée à la version de famille suit son relogement,
            // et tous les chemins convergent vers l'artefact portant.
            Map<Gav, String> forced = forcedPerFamily(chosen,
                    representatives(families), walk.developed().keySet());
            walk = walk(roots, forced, poms, versionsRequested, paths,
                    identities, edges, pool);
            families.putAll(walk.families());
            chosen = mediate(versionsRequested, paths, policy,
                    representatives(families));
        }

        // Ensembles de classpath par racine (sémantique des portées).
        Map<Coordinate, List<RawPom.PomDep>> transitive = new HashMap<>();
        for (Edge edge : edges) {
            transitive.computeIfAbsent(edge.since(), k -> new ArrayList<>())
                    .add(dependencyOf(edge));
        }
        // Médiation PAR FAMILLE de capacités (v0.2.15) : les identités liées par
        // un relogement (passerelle KMP ↔ variante -android/-jvm) sont UN module
        // — Gradle appelle ça le conflit de capacités. Chaque membre pointe
        // l'artefact du REPRÉSENTANT de sa famille à la version retenue : sinon
        // collection:1.0.0 et collection-jvm:1.4.0 coexisteraient (classes en
        // double au dexage, « defined multiple times »).
        Map<Gav, Gav> representatives = representatives(families);
        Map<Gav, Coordinate> retenues = new LinkedHashMap<>();
        for (Gav gav : identities) {
            Gav family = representatives.getOrDefault(gav, gav);
            retenues.put(gav, new Coordinate(family.group(), family.artifact(),
                    chosen.get(family)));
        }
        // Les passerelles vues par les ARÊTES (absentes d'identités quand leur
        // version a relogé) pointent l'artefact de leur famille.
        for (Map.Entry<Gav, Gav> link : families.entrySet()) {
            Coordinate artefactFamily = retenues.get(link.getValue());
            if (artefactFamily != null) {
                retenues.putIfAbsent(link.getKey(), artefactFamily);
            }
        }

        Set<Coordinate> compilation = new LinkedHashSet<>();
        Set<Coordinate> execution = new LinkedHashSet<>();
        for (RootDependency root : roots) {
            // La racine peut avoir été relogée pendant la marche : on prend la
            // coordonnée FINALE correspondant à son identité d'origine.
            Gav identityRoot = walk.finales().getOrDefault(
                    root.coordinate().gav(), root.coordinate()).gav();
            Coordinate c = retenues.get(identityRoot);
            if (c == null) {
                throw new ResolverException(texts.rootDependencyUnresolved(
                        root.coordinate().toString()));
            }
            switch (root.scope()) {
                case API -> {
                    compilation.add(c);
                    closingCompilation(c, transitive, retenues, compilation,
                            new HashSet<>());
                    execution.add(c);
                    closingExecution(c, transitive, retenues, execution,
                            new HashSet<>());
                }
                case IMPLEMENTATION -> {
                    // Le code du module référence les types que SA dépendance
                    // déclare en api (Gradle : compileClasspath = racine + fermeture
                    // api de chaque dépendance directe) — la différence avec api
                    // est l'EXPORT aux frères, pas le propre classpath du module.
                    // Correction v0.2.15 : une application compose ne compilait
                    // pas sans elle (@Composable vient du runtime exposé par ui).
                    compilation.add(c);
                    closingCompilation(c, transitive, retenues, compilation,
                            new HashSet<>());
                    execution.add(c);
                    closingExecution(c, transitive, retenues, execution,
                            new HashSet<>());
                }
                case COMPILE_ONLY -> compilation.add(c);
                case RUNTIME_ONLY -> {
                    execution.add(c);
                    closingExecution(c, transitive, retenues, execution,
                            new HashSet<>());
                }
            }
        }

        // Artefacts retenus : téléchargés en PARALLÈLE (rapport appareil v0.4.12
        // — 135 paquets séquentiels faisaient plus de dix minutes), assemblés
        // dans l'ORDRE de la marche : l'ordre du classpath est une sémantique de
        // compilation, la concurrence ne le touche jamais. Une coordonnée des
        // DEUX classpaths (compile et exécution) ne se télécharge qu'une fois.
        Set<Coordinate> retained = new LinkedHashSet<>(compilation);
        retained.addAll(execution);
        Map<Coordinate, ResolvedJar> downloaded = downloadArtefacts(retained, pool);
        List<ResolvedJar> jarsCompilation = new ArrayList<>();
        for (Coordinate c : compilation) {
            ResolvedJar jar = downloaded.get(c);
            if (jar != null) {
                jarsCompilation.add(jar);
            }
        }
        List<ResolvedJar> jarsExecution = new ArrayList<>();
        for (Coordinate c : execution) {
            ResolvedJar jar = downloaded.get(c);
            if (jar != null) {
                jarsExecution.add(jar);
            }
        }
        return new Result(jarsCompilation, jarsExecution);
    }

    /** Lève l'annulation coopérative (jamais une erreur de build). */
    private void verifyCancellation() {
        if (cancellation != null && cancellation.getAsBoolean()) {
            throw new TaskCancelledException("résolution annulée");
        }
    }

    /** Traduit une annulation de transport en annulation de tâche. */
    private static TaskCancelledException cancelled(HttpTransport.Cancelled cancelled) {
        return new TaskCancelledException(cancelled.getMessage());
    }

    /** Résultat interne d'une passe de marche. */
    private record Walk(Map<Gav, String> developed, Map<Gav, Coordinate> finales,
                          Map<Gav, Gav> families) {
    }

    /**
     * Un nœud du graphe, décrit par son POM effectif OU par sa variante Gradle
     * sélectionnée : dépendances normalisées en {@link RawPom.PomDep}, contraintes
     * d'alignement (métadonnées Gradle seulement), relogement éventuel (relocation
     * POM ou redirection {@code available-at}) et nom du fichier d'artefact quand
     * il diffère du nom Maven conventionnel (fichiers de variante).
     */
    private record Descriptor(Coordinate coordinate, String packaging,
                               List<RawPom.PomDep> dependencies,
                               Map<Gav, String> constraints,
                               Coordinate relocation, String fileArtefact) {
    }

    /**
     * Marche transitive : charge les descripteurs (métadonnées Gradle
     * sélectionnées, sinon POM effectifs), suit les relogements, applique les
     * exclusions, borne le graphe.
     */
    private Walk walk(List<RootDependency> roots, Map<Gav, String> forced,
                           Map<Coordinate, PomEffective> poms,
                           Map<Gav, Set<String>> versionsRequested,
                           Map<Gav, List<List<String>>> paths, Set<Gav> identities,
                           List<Edge> edges, java.util.concurrent.ExecutorService pool) {
        Map<Gav, String> developed = new LinkedHashMap<>();
        Map<Gav, Coordinate> finales = new LinkedHashMap<>();
        // Familles de capacités : chaque relogement lie l'identité passerelle à
        // l'identité portante (ui ↔ ui-android, collection ↔ collection-jvm) —
        // Gradle médie ces GA comme UN SEUL module ; sans cela, deux versions
        // d'une même bibliothèque coexistent sous deux GA et le dexeur refuse
        // les classes en double.
        Map<Gav, Gav> families = new LinkedHashMap<>();
        Deque<Request> file = new ArrayDeque<>();
        // Les racines sont des POURVOYEUSES de versions (v0.4.4) — une
        // dépendance SANS version (les métadonnées de module KMP : Room 2.7
        // exige kotlin-stdlib sans version, la version « vient d'ailleurs »)
        // adopte la version déjà choisie pour le même groupe:artefact, la
        // sémantique Gradle. Elles vivent HORS de « developed » : ce dernier
        // ne doit porter que les coordonnées DÉVELOPPÉES (le contrôle de
        // divergence le compare aux versions méditées — une racine passerelle
        // de relogement y déclencherait une seconde passe forcée qui changerait
        // sa version au lieu de suivre son relogement).
        Map<Gav, String> versionsRoots = new LinkedHashMap<>();
        for (RootDependency root : roots) {
            Coordinate c = root.coordinate();
            if (forced != null && forced.containsKey(c.gav())) {
                c = new Coordinate(c.group(), c.artifact(), forced.get(c.gav()));
            }
            file.add(new Request(c, 0, new HashSet<>(), List.of(c.toString())));
            versionsRoots.putIfAbsent(c.gav(), c.version());
        }
        int nœuds = 0;
        Set<Coordinate> seen = new HashSet<>();
        // Arêtes sans version en attente d'adoption (v0.4.4) : résolues en fin
        // de marche, quand le graphe entier a dit ses versions.
        List<Deferred> withoutVersion = new ArrayList<>();
        // VAGUES PARALLÈLES (rapport appareil v0.4.12 : 135 paquets = plus de
        // dix minutes, un descripteur après l'autre) : les descripteurs d'une
        // même vague se chargent en parallèle ; l'APPLICATION des résultats
        // reste séquentielle, dans l'ordre exact de la file FIFO — l'ordre BFS,
        // donc celui des arêtes, des classpaths et du premier échec, est
        // IDENTIQUE à la marche séquentielle d'avant.
        while (!file.isEmpty()) {
            verifyCancellation();
            List<Request> wave = new ArrayList<>(file);
            file.clear();
            Map<Coordinate, NodeFetched> nodes = fetchWave(wave, seen, pool);
            for (Request request : wave) {
                Coordinate coordinate = request.coordinate();
                if (!seen.add(coordinate)) {
                    continue;
                }
                if (++nœuds > BOUNDED_NODES) {
                    throw new ResolverException(texts.nodesBounded(BOUNDED_NODES,
                            String.join(", ", extract(file))));
                }
                NodeFetched fetched = nodes.get(coordinate);
                if (fetched == null) {
                    throw new IllegalStateException(
                            "descripteur absent de la vague : " + coordinate);
                }
                Descriptor descriptor = fetched.descriptor();
                // Relogement (relocation POM ou redirection available-at des
                // métadonnées Gradle) : la nouvelle coordonnée remplace l'ancienne,
                // et le lien d'identité est mémorisé (médiation par famille) —
                // les sauts ont été SUIVIS pendant le chargement parallèle, il ne
                // reste qu'à poser leurs liens d'identité.
                for (Coordinate hop : fetched.hops()) {
                    families.put(coordinate.gav(), hop.gav());
                    coordinate = hop;
                }
                identities.add(coordinate.gav());
                finales.put(request.coordinate().gav(), coordinate);
                versionsRequested.computeIfAbsent(coordinate.gav(),
                        k -> new LinkedHashSet<>()).add(coordinate.version());
                paths.computeIfAbsent(coordinate.gav(), k -> new ArrayList<>())
                        .add(request.path());
                developed.put(coordinate.gav(), coordinate.version());
                // Contraintes d'alignement (métadonnées Gradle) : elles imposent une
                // version SI la dépendance est dans le graphe — elles ne tirent jamais
                // de nœud, mais la médiation doit les voir (sinon deux variantes
                // d'une même famille coexisteraient, et le dexeur refuserait les
                // classes en double).
                for (Map.Entry<Gav, String> constraint
                        : descriptor.constraints().entrySet()) {
                    versionsRequested.computeIfAbsent(constraint.getKey(),
                            k -> new LinkedHashSet<>()).add(constraint.getValue());
                    List<String> pathConstraint = new ArrayList<>(request.path());
                    pathConstraint.add(constraint.getKey() + ":" + constraint.getValue()
                            + " (contrainte)");
                    paths.computeIfAbsent(constraint.getKey(), k -> new ArrayList<>())
                            .add(pathConstraint);
                }

                for (RawPom.PomDep dependency : descriptor.dependencies()) {
                    if (dependency.optional()) {
                        continue; // Les optionnelles ne traversent jamais.
                    }
                    String carried = dependency.scope() == null
                            ? "compile" : dependency.scope().toLowerCase();
                    boolean transitive = carried.equals("compile") || carried.equals("runtime");
                    Gav target = dependency.gav();
                    if (request.exclusions().contains(target)) {
                        continue;
                    }
                    // Enregistrer l'arête même pour les non-transitives (roots fournis par
                    // le POM) : la fermeture d'exécution les ignore, la médiation les voit.
                    String version = versionEffective(dependency, forced, target);
                    if (version == null) {
                        // v0.4.4 : une dépendance sans version adopte la version
                        // déjà choisie pour ce groupe:artefact dans le graphe (les
                        // racines y sont dès le départ). Sinon elle reste DÉFÉRÉE :
                        // une arête résolue en fin de marche, quand tout le graphe
                        // a pu dire sa version — le refus reste le message actuel.
                        version = developed.get(target);
                        if (version == null) {
                            version = versionsRoots.get(target);
                        }
                        if (version == null) {
                            withoutVersion.add(new Deferred(coordinate, target,
                                    carried, dependency.optional()));
                            continue;
                        }
                        warnings.accept(texts.dependencyWithoutVersion(
                                target.toString(), coordinate.toString(), version));
                    }
                    Coordinate to = new Coordinate(target.group(), target.artifact(), version);
                    edges.add(new Edge(coordinate, to, carried, dependency.optional()));
                    if (!transitive) {
                        continue; // provided/test : jamais transitives.
                    }
                    Set<Gav> exclusions = new HashSet<>(request.exclusions());
                    exclusions.addAll(dependency.exclusions());
                    List<String> path = new ArrayList<>(request.path());
                    path.add(to.toString());
                    if (path.size() > BOUNDED_DEPTH) {
                        throw new ResolverException(texts.depthExceeded(BOUNDED_DEPTH,
                                to.toString(), path.toString()));
                    }
                    file.add(new Request(to, request.distance() + 1, exclusions, path));
                }
            }
        }
        // Les arêtes sans version adoptent la version du graphe complet ; une
        // arête sans version nulle part reste l'échec honnête d'avant : le
        // message cite la dépendance fautive et son requérant.
        for (Deferred deferred : withoutVersion) {
            Gav target = deferred.target();
            String version = developed.get(target);
            if (version == null) {
                version = versionsRoots.get(target);
            }
            if (version == null) {
                throw new ResolverException(texts.versionlessWithoutEntry(
                        target.toString(), deferred.since().toString()));
            }
            warnings.accept(texts.dependencyWithoutVersion(
                    target.toString(), deferred.since().toString(), version));
            edges.add(new Edge(deferred.since(), new Coordinate(
                    target.group(), target.artifact(), version),
                    deferred.carriedMaven(), deferred.optional()));
        }
        return new Walk(developed, finales, families);
    }

    /**
     * Charge en PARALLÈLE les descripteurs des coordonnées pas encore vues
     * d'une vague (relogements suivis) : l'application séquentielle relit la
     * carte retournée. La vague est l'unité d'attente ; le PREMIER échec dans
     * l'ordre de la vague remonte (déterministe — la marche séquentielle
     * échouait au même nœud), l'annulation remonte immédiatement.
     */
    private Map<Coordinate, NodeFetched> fetchWave(List<Request> wave,
                                                   Set<Coordinate> seen,
                                                   java.util.concurrent.ExecutorService pool) {
        Set<Coordinate> asked = new LinkedHashSet<>();
        for (Request request : wave) {
            if (!seen.contains(request.coordinate())) {
                asked.add(request.coordinate());
            }
        }
        Map<Coordinate, NodeFetched> nodes = new HashMap<>();
        if (asked.size() <= 1) {
            for (Coordinate coordinate : asked) {
                nodes.put(coordinate, fetchNode(coordinate));
            }
            return nodes;
        }
        Map<Coordinate, java.util.concurrent.Future<NodeFetched>> futures =
                new LinkedHashMap<>();
        for (Coordinate coordinate : asked) {
            futures.put(coordinate, pool.submit(() -> fetchNode(coordinate)));
        }
        RuntimeException first = null;
        TaskCancelledException cancelled = null;
        for (Map.Entry<Coordinate, java.util.concurrent.Future<NodeFetched>> entry
                : futures.entrySet()) {
            try {
                nodes.put(entry.getKey(), entry.getValue().get());
            } catch (java.util.concurrent.ExecutionException failure) {
                if (failure.getCause() instanceof TaskCancelledException task) {
                    if (cancelled == null) {
                        cancelled = task;
                    }
                } else if (first == null) {
                    first = failure.getCause() instanceof RuntimeException runtime
                            ? runtime
                            : new IllegalStateException(failure.getCause());
                }
            } catch (InterruptedException interruption) {
                Thread.currentThread().interrupt();
                if (cancelled == null) {
                    cancelled = new TaskCancelledException("résolution annulée");
                }
                break;
            }
        }
        if (cancelled != null) {
            throw cancelled;
        }
        if (first != null) {
            throw first;
        }
        return nodes;
    }

    /** Un nœud chargé : descripteur FINAL (relogements suivis) et chaîne des sauts. */
    private record NodeFetched(Descriptor descriptor, List<Coordinate> hops) {
    }

    /**
     * Charge le descripteur d'une coordonnée et suit ses relogements (bornés) :
     * le descripteur retourné est celui de la coordonnée FINALE, les sauts
     * alimenteront la médiation par famille lors de l'application séquentielle.
     */
    private NodeFetched fetchNode(Coordinate coordinate) {
        Descriptor descriptor = descriptorEffective(coordinate);
        List<Coordinate> hops = new ArrayList<>();
        while (descriptor.relocation() != null
                && hops.size() < BOUNDED_RELOCATIONS) {
            // Rapport appareil v0.4.13 (§2.4.5) : le relogement se dit UNE
            // fois par processus et par saut — chaque module le répétait à
            // sa résolution, la ligne ne porte aucune information de plus.
            if (RELOCATIONS_SAID.add(coordinate.gav() + " -> "
                    + descriptor.relocation().gav())) {
                warnings.accept(texts.relocation(coordinate.toString(),
                        descriptor.relocation().toString()));
            }
            hops.add(descriptor.relocation());
            coordinate = descriptor.relocation();
            descriptor = descriptorEffective(coordinate);
        }
        return new NodeFetched(descriptor, hops);
    }

    /**
     * Télécharge (ou relit) les artefacts retenus EN PARALLÈLE : le premier
     * échec dans l'ORDRE des retenues remonte (déterministe — la boucle
     * séquentielle échouait au même endroit) ; l'annulation remonte
     * immédiatement. Une coordonnée peut figurer dans les deux classpaths
     * (compile et exécution) : l'ensemble dédoublonné ne la télécharge qu'une
     * fois.
     */
    private Map<Coordinate, ResolvedJar> downloadArtefacts(
            Collection<Coordinate> retained, java.util.concurrent.ExecutorService pool) {
        Map<Coordinate, ResolvedJar> downloaded = new LinkedHashMap<>();
        if (retained.size() <= 1) {
            for (Coordinate c : retained) {
                ResolvedJar jar = downloadArtefact(c);
                if (jar != null) {
                    downloaded.put(c, jar);
                }
            }
            return downloaded;
        }
        Map<Coordinate, java.util.concurrent.Future<ResolvedJar>> futures =
                new LinkedHashMap<>();
        for (Coordinate c : retained) {
            futures.put(c, pool.submit(() -> downloadArtefact(c)));
        }
        RuntimeException first = null;
        TaskCancelledException cancelled = null;
        for (Map.Entry<Coordinate, java.util.concurrent.Future<ResolvedJar>> entry
                : futures.entrySet()) {
            try {
                ResolvedJar jar = entry.getValue().get();
                if (jar != null) {
                    downloaded.put(entry.getKey(), jar);
                }
            } catch (java.util.concurrent.ExecutionException failure) {
                if (failure.getCause() instanceof TaskCancelledException task) {
                    if (cancelled == null) {
                        cancelled = task;
                    }
                } else if (first == null) {
                    first = failure.getCause() instanceof RuntimeException runtime
                            ? runtime
                            : new IllegalStateException(failure.getCause());
                }
            } catch (InterruptedException interruption) {
                Thread.currentThread().interrupt();
                if (cancelled == null) {
                    cancelled = new TaskCancelledException("résolution annulée");
                }
                break;
            }
        }
        if (cancelled != null) {
            throw cancelled;
        }
        if (first != null) {
            throw first;
        }
        return downloaded;
    }

    /** Les fils des vagues : nommés (diagnostic), démons (jamais bloquant la VM). */
    private static java.util.concurrent.ThreadFactory threadsOfResolution() {
        java.util.concurrent.atomic.AtomicInteger sequence =
                new java.util.concurrent.atomic.AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable,
                    "forge-resolution-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** Version effective d'une dépendance (forcée par la médiation si fournie,
     * plage exacte « [v] » réduite à v). */
    private String versionEffective(RawPom.PomDep dependency,
                                     Map<Gav, String> forced, Gav target) {
        String version = forced != null && forced.containsKey(target)
                ? forced.get(target) : dependency.version();
        return version == null ? null : versionExact(version, texts);
    }

    /**
     * Réduit une plage Maven EXACTE {@code [1.2.3]} à {@code 1.2.3} — le pont
     * que les éditeurs Gradle posent dans leurs POMs pour les consommateurs
     * Maven (androidx notamment) ; toute autre forme de plage (bornes,
     * intervalles) est refusée nommément : déclarez une version exacte.
     */
    static String versionExact(String version, jo.forge.engine.text.Texts texts) {
        if (!version.startsWith("[")) {
            return version;
        }
        if (version.endsWith("]") && version.indexOf(',') < 0
                && version.length() > 2) {
            return version.substring(1, version.length() - 1);
        }
        throw new ResolverException(texts.mavenRangeUnsupported(version));
    }

    /**
     * Le descripteur d'une coordonnée : sa variante Gradle sélectionnée quand
     * les métadonnées de module existent et conviennent, sinon son POM effectif
     * (chemin historique — un {@code .module} absent, malformé ou sans variante
     * consommable ne doit jamais empêcher de résoudre).
     */
    private Descriptor descriptorEffective(Coordinate coordinate) {
        GradleMetadata.Module module = moduleGradle(coordinate);
        if (module != null) {
            java.util.Optional<GradleMetadata.Variant> api =
                    GradleMetadata.select(module, targetAndroid);
            if (api.isEmpty()) {
                warnings.accept(coordinate + " : métadonnées Gradle sans "
                        + "variante consommable pour cette cible — repli au POM");
            } else {
                GradleMetadata.Variant variant = api.get();
                if (variant.availableAt() != null) {
                    // Redirection available-at : les fichiers vivent ailleurs —
                    // c'est un relogement, la marche remplace la coordonnée.
                    GradleMetadata.Availability at = variant.availableAt();
                    return new Descriptor(coordinate, "jar", List.of(), Map.of(),
                            new Coordinate(at.groupe(), at.name(), at.version()), null);
                }
                List<RawPom.PomDep> dependencies = new ArrayList<>();
                Map<Gav, String> constraints = new LinkedHashMap<>();
                Set<Gav> viewsApi = new HashSet<>();
                for (GradleMetadata.Dependency dependency : variant.dependencies()) {
                    if (isFlatShape(dependency)) {
                        // Dépendance de PLATE-FORME (nomenclature Gradle) : elle
                        // aligne les versions, elle ne tire AUCUN artefact — la
                        // traiter comme un nœud téléchargerait un pom.
                        constraint(constraints, dependency);
                        continue;
                    }
                    dependencies.add(pomDepOf(dependency, "compile"));
                    viewsApi.add(new Gav(dependency.groupe(), dependency.name()));
                }
                // Dépendances runtime-seulement : l'équivalent GMM de la portée
                // Maven runtime vit dans la variante runtime — la fermeture
                // d'exécution doit les suivre, celle de compilation les ignore.
                java.util.Optional<GradleMetadata.Variant> runtime =
                        GradleMetadata.variantRuntime(module, targetAndroid);
                if (runtime.isPresent()) {
                    for (GradleMetadata.Dependency dependency
                            : runtime.get().dependencies()) {
                        if (isFlatShape(dependency)) {
                            constraint(constraints, dependency);
                            continue;
                        }
                        if (!viewsApi.contains(new Gav(dependency.groupe(),
                                dependency.name()))) {
                            dependencies.add(pomDepOf(dependency, "runtime"));
                        }
                    }
                }
                for (GradleMetadata.Dependency constraint : variant.constraints()) {
                    if (constraint.version() != null) {
                        constraints.putIfAbsent(new Gav(constraint.groupe(),
                                constraint.name()), versionExact(constraint.version(), texts));
                    }
                }
                // v0.4.4 : une dépendance de variante SANS version (les
                // métadonnées multiplateformes — Room 2.7 exige kotlin-stdlib
                // sans version — y mettent la version « ailleurs » : une
                // plateforme, une contrainte, la racine du graphe) prend la
                // version du POM : le pont que l'éditeur publie pour les
                // consommateurs Maven la porte toujours. Le repli est par
                // DÉPENDANCE, jamais global : une seule absence ne doit pas
                // faire perdre la variante entière (le POM n'est qu'un repli).
                dependencies = versionsOfPom(coordinate, dependencies);
                String file = firstFile(variant);
                String packaging = file != null && file.endsWith(".aar")
                        ? "aar" : "jar";
                return new Descriptor(coordinate, packaging, dependencies,
                        constraints, null, file);
            }
        }
        PomEffective pom = pomEffective(coordinate, new HashSet<>(), 0);
        return new Descriptor(coordinate, packagingEffective(pom.packaging()),
                pom.dependencies(), Map.of(), pom.relocation(), null);
    }

    /**
     * Les dépendances de variante sans version, portées par la version du POM
     * (v0.4.4) : une par une — le POM est un REPLI, une dépendance absente du
     * POM reste sans version (la marche l'adoptera du graphe ou la refusera).
     */
    private List<RawPom.PomDep> versionsOfPom(Coordinate coordinate,
                                                List<RawPom.PomDep> dependencies) {
        boolean without = false;
        for (RawPom.PomDep dependency : dependencies) {
            if (dependency.version() == null) {
                without = true;
                break;
            }
        }
        if (!without) {
            return dependencies;
        }
        Map<Gav, String> versionsPom = new LinkedHashMap<>();
        for (RawPom.PomDep dep
                : pomEffective(coordinate, new HashSet<>(), 0).dependencies()) {
            versionsPom.putIfAbsent(dep.gav(), dep.version());
        }
        List<RawPom.PomDep> with = new ArrayList<>(dependencies.size());
        for (RawPom.PomDep dependency : dependencies) {
            if (dependency.version() != null) {
                with.add(dependency);
                continue;
            }
            String versionPom = versionsPom.get(dependency.gav());
            if (versionPom == null) {
                with.add(dependency);
                continue;
            }
            warnings.accept(coordinate + " : dépendance sans version "
                    + dependency.gav() + " — version " + versionPom
                    + " du POM");
            with.add(new RawPom.PomDep(dependency.gav().group(),
                    dependency.gav().artifact(), versionPom,
                    dependency.scope(), dependency.optional(),
                    dependency.exclusions()));
        }
        return with;
    }

    /**
     * Empaquetage EFFECTIF d'un POM Maven : un « bundle » OSGi est un jar —
     * même extension .jar sur le dépôt, même contenu pour le classpath
     * (Gradle l'accepte tel quel ; guava et bien d'autres bibliothèques
     * publient en {@code <packaging>bundle</packaging>}). Les autres valeurs
     * exotiques restent refusées plus loin, au téléchargement.
     */
    private static String packagingEffective(String packaging) {
        return "bundle".equals(packaging) ? "jar" : packaging;
    }

    /** Une dépendance de VARIANTE est-elle une plateforme (nomenclature Gradle :
     * alignement sans artefact) ? */
    private static boolean isFlatShape(GradleMetadata.Dependency dependency) {
        String category = dependency.attributes().get("org.gradle.category");
        return "platform".equals(category) || "enforced-platform".equals(category);
    }

    /** Enregistre une contrainte d'alignement (version résoluble). */
    private void constraint(Map<Gav, String> constraints,
                            GradleMetadata.Dependency dependency) {
        if (dependency.version() != null) {
            constraints.putIfAbsent(new Gav(dependency.groupe(), dependency.name()),
                    versionExact(dependency.version(), texts));
        }
    }

    /** Une dépendance de variante Gradle, normalisée en dépendance POM. */
    private static RawPom.PomDep pomDepOf(GradleMetadata.Dependency dependency,
                                          String carried) {
        Set<Gav> exclusions = new HashSet<>();
        for (String exclusion : dependency.exclusions()) {
            int twoPoints = exclusion.indexOf(':');
            if (twoPoints > 0 && twoPoints < exclusion.length() - 1) {
                exclusions.add(new Gav(exclusion.substring(0, twoPoints),
                        exclusion.substring(twoPoints + 1)));
            }
        }
        return new RawPom.PomDep(dependency.groupe(), dependency.name(),
                dependency.version(), carried, false, exclusions);
    }

    /** Le premier fichier jar/aar d'une variante (l'artefact principal). */
    private static String firstFile(GradleMetadata.Variant variant) {
        for (String file : variant.files()) {
            if (file.endsWith(".jar") || file.endsWith(".aar")) {
                return file;
            }
        }
        return null;
    }

    /**
     * Les métadonnées de module Gradle d'une coordonnée : cache d'abord, dépôts
     * ensuite ; absentes ou malformées → null (repli POM, jamais d'échec).
     */
    private GradleMetadata.Module moduleGradle(Coordinate coordinate) {
        if (cache.aModule(coordinate) && cachedFresh(coordinate, ".module")) {
            return readModule(cache.pathModule(coordinate));
        }
        if (offline || (!refresh
                && cache.markedNotFoundRecently(coordinate, "module", repositories))) {
            return null;
        }
        int misses = 0;
        for (String repository : repositories) {
            String url = repository + pathResource(coordinate, ".module");
            try {
                transport.downloadToFile(url, cache.pathModule(coordinate),
                        url + ".sha1", coordinate.toString(), repository);
                return readModule(cache.pathModule(coordinate));
            } catch (HttpTransport.NotFound notFound) {
                misses++;
            } catch (HttpTransport.Cancelled cancelled) {
                throw cancelled(cancelled);
            } catch (IOException e) {
                warnings.accept(url + " : " + e.getMessage());
            }
        }
        if (misses == repositories.size()) {
            // Absence PARTOUT (le fichier .module est légitimement absent de
            // la plupart des artefacts Maven — le repli POM est le chemin
            // normal) : seul ce cas marqué, jamais un 404 isolé d'un dépôt
            // pendant qu'un autre fil télécharge le fichier (course des
            // résolutions parallèles d'un même projet, correctif v0.4.4).
            cache.markNotFound(coordinate, "module", repositories);
        }
        return null;
    }

    /** Lit (et analyse toléramment) des métadonnées de module en cache. */
    private static GradleMetadata.Module readModule(Path path) {
        try {
            return GradleMetadata.analyze(Files.readAllBytes(path)).orElse(null);
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * Représentant de famille de chaque identité (union-find léger sur les
     * liens de relogement observés pendant la marche : la passerelle pointe
     * l'identité portante, puis les chaînes se résolvent par compression).
     */
    private static Map<Gav, Gav> representatives(Map<Gav, Gav> families) {
        Map<Gav, Gav> parent = new LinkedHashMap<>();
        for (Map.Entry<Gav, Gav> link : families.entrySet()) {
            parent.putIfAbsent(link.getKey(), link.getKey());
            parent.putIfAbsent(link.getValue(), link.getValue());
        }
        // L'UNION : chaque passerelle pointe son identité portante (les portants
        // gardent leur propre racine ; une chaîne de relogements se résout par
        // la compression ci-dessous).
        for (Map.Entry<Gav, Gav> link : families.entrySet()) {
            parent.put(link.getKey(), link.getValue());
        }
        for (Gav gav : List.copyOf(new ArrayList<>(parent.keySet()))) {
            Gav root = gav;
            for (int step = 0; step < BOUNDED_RELOCATIONS + 1; step++) {
                Gav following = parent.get(root);
                if (following == null || following.equals(root)) {
                    break;
                }
                root = following;
            }
            parent.put(gav, root);
        }
        return parent;
    }

    /**
     * Applique la politique de médiation PAR FAMILLE de capacités et retourne
     * la version retenue par famille (les versions demandées des membres
     * d'une même famille — passerelle et variante — médient ensemble).
     */
    private Map<Gav, String> mediate(Map<Gav, Set<String>> versionsRequested,
                                    Map<Gav, List<List<String>>> paths,
                                    ConflictPolicy policy,
                                    Map<Gav, Gav> representatives) {
        Map<Gav, Set<String>> perFamily = new LinkedHashMap<>();
        Map<Gav, List<List<String>>> pathsFamily = new LinkedHashMap<>();
        for (Map.Entry<Gav, Set<String>> entered : versionsRequested.entrySet()) {
            Gav family = representatives.getOrDefault(entered.getKey(), entered.getKey());
            perFamily.computeIfAbsent(family, k -> new LinkedHashSet<>())
                    .addAll(entered.getValue());
        }
        for (Map.Entry<Gav, List<List<String>>> entered : paths.entrySet()) {
            Gav family = representatives.getOrDefault(entered.getKey(), entered.getKey());
            pathsFamily.computeIfAbsent(family, k -> new ArrayList<>())
                    .addAll(entered.getValue());
        }
        Map<Gav, String> chosen = new LinkedHashMap<>();
        for (Map.Entry<Gav, Set<String>> entered : perFamily.entrySet()) {
            Gav identity = entered.getKey();
            Set<String> versions = entered.getValue();
            if (versions.size() == 1) {
                chosen.put(identity, versions.iterator().next());
                continue;
            }
            if (policy == ConflictPolicy.FAIL_ON_CONFLICT) {
                StringBuilder message = new StringBuilder(
                        "Conflit de versions refusé pour " + identity + " : ");
                for (List<String> path : pathsFamily.get(identity)) {
                    message.append(String.join(" → ", path)).append(" ; ");
                }
                throw new ResolverException(message.toString());
            }
            if (policy == ConflictPolicy.NEWEST) {
                chosen.put(identity, MavenVersion.plusRecent(versions));
            } else { // NEAREST : la plus proche de la racine, puis la première vue.
                List<List<String>> pathsIdentity = pathsFamily.get(identity);
                List<String> plusShort = pathsIdentity.get(0);
                for (List<String> path : pathsIdentity) {
                    if (path.size() < plusShort.size()) {
                        plusShort = path;
                    }
                }
                String versionFinal = plusShort.get(plusShort.size() - 1)
                        .substring(plusShort.get(plusShort.size() - 1).lastIndexOf(':') + 1);
                chosen.put(identity, versionFinal);
            }
        }
        return chosen;
    }

    /**
     * Indique si la médiation (par famille) a changé une version que la marche
     * avait développée (comparaison au représentant de chaque identité).
     */
    private static boolean diverges(Map<Gav, String> developed,
                                   Map<Gav, String> chosenPerFamily,
                                   Map<Gav, Gav> representatives) {
        for (Map.Entry<Gav, String> entered : developed.entrySet()) {
            Gav family = representatives.getOrDefault(entered.getKey(), entered.getKey());
            String chosen = chosenPerFamily.get(family);
            if (chosen != null && !chosen.equals(entered.getValue())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Les versions forcées de la RE-MARCHE : la version retenue de sa famille
     * pour chaque identité développée (les passerelles suivront leur
     * relogement vers l'artefact portant à cette version).
     */
    private static Map<Gav, String> forcedPerFamily(Map<Gav, String> chosen,
                                                      Map<Gav, Gav> representatives,
                                                      Set<Gav> identitiesDeveloped) {
        Map<Gav, String> forced = new LinkedHashMap<>();
        for (Gav gav : identitiesDeveloped) {
            Gav family = representatives.getOrDefault(gav, gav);
            String version = chosen.get(family);
            if (version != null) {
                forced.put(gav, version);
            }
        }
        return forced;
    }

    /**
     * Fermeture de compilation : une racine api expose ses transitives compile+runtime.
     */
    private void closingCompilation(Coordinate since,
                                      Map<Coordinate, List<RawPom.PomDep>> transitive,
                                      Map<Gav, Coordinate> retenues,
                                      Set<Coordinate> accumulation, Set<Gav> seen) {
        if (!seen.add(since.gav())) {
            return;
        }
        for (RawPom.PomDep dependency
                : transitive.getOrDefault(since, List.of())) {
            String carried = dependency.scope() == null
                    ? "compile" : dependency.scope().toLowerCase();
            if (!carried.equals("compile") && !carried.equals("runtime")) {
                continue;
            }
            Coordinate target = retenues.get(dependency.gav());
            if (target == null) {
                continue;
            }
            accumulation.add(target);
            closingCompilation(target, transitive, retenues, accumulation, seen);
        }
    }

    /**
     * Fermeture d'exécution : toutes les transitives compile+runtime.
     */
    private void closingExecution(Coordinate since,
                                    Map<Coordinate, List<RawPom.PomDep>> transitive,
                                    Map<Gav, Coordinate> retenues,
                                    Set<Coordinate> accumulation, Set<Gav> seen) {
        if (!seen.add(since.gav())) {
            return;
        }
        for (RawPom.PomDep dependency
                : transitive.getOrDefault(since, List.of())) {
            String carried = dependency.scope() == null
                    ? "compile" : dependency.scope().toLowerCase();
            if (!carried.equals("compile") && !carried.equals("runtime")) {
                continue;
            }
            Coordinate target = retenues.get(dependency.gav());
            if (target == null) {
                continue;
            }
            accumulation.add(target);
            closingExecution(target, transitive, retenues, accumulation, seen);
        }
    }

    /**
     * Dépendance POM reconstruite depuis une arête (pour les fermetures).
     */
    private static RawPom.PomDep dependencyOf(Edge edge) {
        return new RawPom.PomDep(edge.to().group(), edge.to().artifact(),
                edge.to().version(), edge.carriedMaven(), edge.optional(),
                Set.of());
    }

    /**
     * Télécharge (ou relit) l'artefact d'une coordonnée retenue : jar direct, ou
     * AAR téléchargé puis explosé dans le cache (le {@code classes.jar} devient
     * l'entrée de classpath, le répertoire d'explosion porte res/assets/manifeste
     * pour la chaîne Android). Le nom du fichier suit la variante Gradle quand
     * les métadonnées en désignent un ({@code ui-release.aar}), avec repli au
     * nom Maven conventionnel.
     */
    private ResolvedJar downloadArtefact(Coordinate coordinate) {
        Descriptor descriptor = descriptorEffective(coordinate);
        // Suivi défensif du relogement : la médiation par famille retient déjà
        // l'artefact portant, mais un cas non couvert doit télécharger le BON
        // fichier, pas échouer.
        int relocations = 0;
        while (descriptor.relocation() != null
                && relocations++ < BOUNDED_RELOCATIONS) {
            coordinate = descriptor.relocation();
            descriptor = descriptorEffective(coordinate);
        }
        String packaging = descriptor.packaging();
        // v0.4.4 : empaquetage « pom » — le porte-métadonnées KMP (kotlin-stdlib-
        // common, exigé par les variante -android des bibliothèques multiplate-
        // formes, Room 2.7 compris). Gradle le consomme comme un porteur de
        // DÉPENDANCES sans artefact : la marche a déjà lu sa descente, AUCUNE
        // classe ne rejoint un classpath. Renvoyer null — l'appelant l'écarte.
        if ("pom".equals(packaging)) {
            return null;
        }
        if (!"jar".equals(packaging) && !"aar".equals(packaging)) {
            throw new ResolverException(coordinate + " : empaquetage « " + packaging
                    + " » non supporté (jar ou aar seulement)");
        }
        String extension = "." + packaging;
        if (cache.aArtefact(coordinate, extension)
                && cachedFresh(coordinate, extension)) {
            return completeArtefact(coordinate, packaging);
        }
        if (offline) {
            throw new ResolverException(coordinate + " absent du cache et mode hors"
                    + " ligne actif — désinstallez le mode hors ligne ou préremplissez"
                    + " le cache");
        }
        String nameConventionnel = coordinate.artifact() + "-" + coordinate.version()
                + extension;
        String nameVariant = descriptor.fileArtefact();
        // Le fichier de variante d'abord, le nom conventionnel ensuite : certains
        // dépôts ne servent que l'un des deux.
        List<String> names = nameVariant != null && !nameVariant.equals(nameConventionnel)
                ? List.of(nameVariant, nameConventionnel) : List.of(nameConventionnel);
        for (int trial = 0; trial < names.size(); trial++) {
            String name = names.get(trial);
            StringBuilder errors = new StringBuilder();
            for (String repository : repositories) {
                String url = repository + pathDirectory(coordinate) + "/" + name;
                try {
                    transport.downloadToFile(url,
                            cache.pathArtefact(coordinate, extension), url + ".sha1",
                            coordinate.toString(), repository);
                    return completeArtefact(coordinate, packaging);
                } catch (HttpTransport.NotFound notFound) {
                    // Correctif v0.4.4 (courses parallèles) : le marqueur
                    // négatif se pose à la FIN, sur l'absence PARTOUT — jamais
                    // au premier 404 d'un dépôt pendant qu'un autre fil
                    // télécharge le même fichier du dépôt suivant.
                    errors.append(notFound.getMessage()).append(" ; ");
                } catch (HttpTransport.Cancelled cancelled) {
                    throw cancelled(cancelled);
                } catch (IOException e) {
                    errors.append(url).append(" : ").append(e.getMessage())
                            .append(" ; ");
                }
            }
            if (trial == names.size() - 1) {
                cache.markNotFound(coordinate, packaging, repositories);
                throw new ResolverException(texts.artifactNotFound(packaging,
                        coordinate.toString(), errors.toString()));
            }
        }
        throw new ResolverException(texts.artifactNotFound(coordinate.toString()));
    }

    /**
     * Finalise un artefact en cache : explosion (et bornes minCompileSdk) pour un
     * AAR, entrée directe pour un jar.
     */
    private ResolvedJar completeArtefact(Coordinate coordinate, String packaging) {
        if (!"aar".equals(packaging)) {
            return new ResolvedJar(coordinate,
                    cache.pathArtefact(coordinate, ".jar"), null);
        }
        ExplodedAar exploded;
        try {
            exploded = ExplodedAar.explode(
                    cache.pathArtefact(coordinate, ".aar"),
                    cache.directoryExplosion(coordinate));
        } catch (IOException e) {
            throw new ResolverException(coordinate + " : AAR illisible — "
                    + e.getMessage(), e);
        }
        if (apiTarget > 0 && exploded.minCompileSdk().isPresent()
                && exploded.minCompileSdk().getAsInt() > apiTarget) {
            throw new ResolverException(coordinate + " exige un niveau d'API de "
                    + "compilation " + exploded.minCompileSdk().getAsInt()
                    + " (minCompileSdk de ses métadonnées AAR) — le module cible "
                    + apiTarget + " : montez targetSdk du module dans forge.json");
        }
        return new ResolvedJar(coordinate, exploded.classesJar(), null, "aar",
                cache.directoryExplosion(coordinate));
    }

    /**
     * POM effectif d'une coordonnée : parents fusionnés, propriétés substituées,
     * gestion de dépendances (y compris nomenclatures importées) appliquée.
     *
     * @param coordonnée  la coordonnée.
     * @param gardeParents coordonnées déjà en cours de fusion (anti-cycle).
     * @param profondeurParents profondeur de la chaîne de parents.
     * @return le POM effectif (avec relogement éventuel à suivre par l'appelant).
     */
    private PomEffective pomEffective(Coordinate coordinate, Set<Coordinate> guardParents,
                                    int depthParents) {
        RawPom pom = loadPom(coordinate);
        if (pom.relocation() != null) {
            // Le relogement est géré par la marche ; ici on ne fait que le porter.
            return new PomEffective(coordinate, pom.packaging(), Map.of(), List.of(),
                    pom.relocation());
        }
        Map<String, String> properties = new LinkedHashMap<>();
        Map<Gav, String> managed = new LinkedHashMap<>();
        List<RawPom.PomDep> dependencies = new ArrayList<>();
        Coordinate identity = coordinate;

        // Chaîne de parents (la plus lointaine d'abord) : propriétés et gestion.
        List<RawPom> chain = new ArrayList<>();
        RawPom current = pom;
        Set<Coordinate> seen = new HashSet<>(guardParents);
        while (current != null) {
            if (!seen.add(coordinateOf(current, identity))) {
                throw new ResolverException(texts.pomParentCycle(
                        coordinate.toString(), chain.toString()));
            }
            if (chain.size() > 20) {
                throw new ResolverException(texts.pomParentChainTooLong(
                        coordinate.toString()));
            }
            chain.add(current);
            if (depthParents++ > 20) {
                throw new ResolverException(texts.pomParentsTooDeep(
                        coordinate.toString()));
            }
            Coordinate parent = current.parent();
            current = parent == null ? null : loadPom(parent);
        }
        java.util.Collections.reverse(chain); // du parent racine vers l'enfant
        for (RawPom level : chain) {
            properties.putAll(level.properties());
            for (RawPom.ManagedDep managedDep : level.managed()) {
                managed.put(managedDep.gav(), managedDep.version());
            }
        }
        // Propriétés INTÉGRÉES de Maven (banc de fidélité, chantier 5 — corpus
        // markor via flexmark) : les modules d'un même réacteur s'y
        // référencent par ${project.version} (l'ast frère porte LA version du
        // POM résolu). Les alias pom.* sont l'ancienne écriture. Le POM RÉSOLU
        // (dernier de la chaîne) prime — le réacteur à version unique est la
        // norme ; un parent multi-versions y perdra, cas rare, assumé.
        RawPom resolved = chain.get(chain.size() - 1);
        for (String prefix : new String[] {"project.", "pom."}) {
            properties.put(prefix + "version", resolved.version());
            properties.put(prefix + "groupId", resolved.group());
            properties.put(prefix + "artifactId", resolved.artifact());
        }
        if (resolved.parent() != null) {
            properties.put("project.parent.version", resolved.parent().version());
            properties.put("project.parent.groupId", resolved.parent().group());
            properties.put("pom.parent.version", resolved.parent().version());
            properties.put("pom.parent.groupId", resolved.parent().group());
        }
        // Nomenclatures importées (BOM) : leur gestion fusionne (premier gagne).
        for (RawPom level : chain) {
            for (RawPom.ManagedDep managedDep : level.managed()) {
                if (managedDep.version() != null && managedDep.version().startsWith("import:")) {
                    // Banc de fidélité (chantier 5, corpus — markor via
                    // flexmark) : la version de l'IMPORT porte souvent une
                    // propriété du POM parent (${commons.junit.version}) —
                    // substituer AVANT de charger la nomenclature, sinon la
                    // coordonnée part avec l'interpolation littérale et le
                    // téléchargement échoue d'une URL absurde.
                    String bomVersion = substitute(
                            managedDep.version().substring("import:".length()),
                            properties);
                    Coordinate bom = new Coordinate(managedDep.gav().group(),
                            managedDep.gav().artifact(), bomVersion);
                    PomEffective pomBom = pomEffective(bom, new HashSet<>(seen), 0);
                    if (pomBom.relocation != null) {
                        throw new ResolverException(texts.bomRelocated(bom.toString()));
                    }
                    for (Map.Entry<Gav, String> entered : pomBom.managed.entrySet()) {
                        managed.putIfAbsent(entered.getKey(), entered.getValue());
                    }
                }
            }
        }
        // Les versions gérées sont substituées elles aussi (elles portent souvent des
        // propriétés).
        for (Map.Entry<Gav, String> entered : managed.entrySet()) {
            String version = entered.getValue();
            if (version != null && !version.startsWith("import:")) {
                entered.setValue(substitute(version, properties));
            }
        }
        // Propriétés implicites de la coordonnée.
        properties.putIfAbsent("project.version", coordinate.version());
        properties.putIfAbsent("project.groupId", coordinate.group());
        properties.putIfAbsent("project.artifactId", coordinate.artifact());
        properties.putIfAbsent("version", coordinate.version());

        for (RawPom.PomDep dependency : pom.dependencies()) {
            String version = dependency.version();
            if (version == null) {
                version = managed.get(dependency.gav());
            } else {
                version = substitute(version, properties);
            }
            dependencies.add(new RawPom.PomDep(
                    substitute(dependency.group(), properties),
                    substitute(dependency.artifact(), properties),
                    version,
                    dependency.scope() == null ? null
                            : substitute(dependency.scope(), properties),
                    dependency.optional(), dependency.exclusions()));
        }
        return new PomEffective(coordinate, substitute(pom.packaging(), properties),
                managed, dependencies, null);
    }

    /** Coordonnée d'un POM brut (avec repli parent pour groupe/version). */
    private static Coordinate coordinateOf(RawPom pom, Coordinate byDefault) {
        return new Coordinate(
                pom.group() == null ? byDefault.group() : pom.group(),
                pom.artifact(),
                pom.version() == null ? byDefault.version() : pom.version());
    }

    /**
     * Charge le POM d'une coordonnée : cache d'abord, dépôts ensuite (hors ligne :
     * cache seul, échec clair). Un POM TÉLÉCHARGÉ mais rejeté (DOCTYPE, structure)
     * est dit INVALIDE — pas « introuvable », qui enverrait sur une piste réseau
     * erronée — et n'est pas laissé en cache (un nouvel essai re-téléchargera, un
     * miroir sain récupérera).
     */
    /**
     * Le fichier caché d'une coordonnée est-il CONFORME aux dépôts (constat C2,
     * {@code --refresh-dependencies}) ? Sans rafraîchissement : toujours oui
     * (le cache est la vérité, comme avant). Avec : la somme publiée par le
     * premier dépôt qui en offre une est comparée au fichier local — une
     * divergence re-télécharge ; l'ABSENCE de somme publiée garde le cache
     * (HTTPS seul, la politique du téléchargement initial) ; un dépôt muet ne
     * fait pas échouer le build.
     */
    private boolean cachedFresh(Coordinate coordinate, String extension) {
        if (!refresh) {
            return true;
        }
        for (String repository : repositories) {
            String url = repository + pathResource(coordinate, extension);
            String published = transport.sumPublished(url);
            if (published == null) {
                return true; // Aucune somme publiée : le cache tient.
            }
            String algorithm = published.length() == 64 ? "SHA-256" : "SHA-1";
            String computed = hashFile(cache.pathArtefact(coordinate, extension), algorithm);
            if (computed == null) {
                return false; // Illisible : re-télécharge.
            }
            return published.equalsIgnoreCase(computed);
        }
        return true; // Aucun dépôt : le cache tient (résolution hors dépôt impossible de toute façon).
    }

    /** L'empreinte d'un fichier local (null si illisible). */
    private static String hashFile(Path file, String algorithm) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder(digest.getDigestLength() * 2);
            for (byte b : digest.digest()) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception unreadable) {
            return null;
        }
    }

    private RawPom loadPom(Coordinate coordinate) {
        if (cache.aPom(coordinate) && cachedFresh(coordinate, ".pom")) {
            return PomParser.parse(cache.pathPom(coordinate), coordinate);
        }
        if (offline) {
            throw new ResolverException(texts.pomAbsentOffline(coordinate.toString()));
        }
        if (!refresh && cache.markedNotFoundRecently(coordinate, "pom", repositories)) {
            throw new ResolverException(coordinate + " : POM récemment introuvable"
                    + " (cache négatif) et toujours absent du cache");
        }
        StringBuilder errors = new StringBuilder();
        boolean downloadedButInvalid = false;
        // Correctif v0.4.4 (course des résolutions parallèles) : le marqueur
        // négatif se pose seulement quand TOUTES les dépôts ont manqué le
        // fichier — un marqueur posé au PREMIER 404 (Central manque presque
        // tout l'androidx) empoisonnait une résolution SŒUR en cours : elle
        // échouait « récemment introuvable » alors que l'autre fil était en
        // train de le télécharger du dépôt suivant.
        int misses = 0;
        for (String repository : repositories) {
            String url = repository + pathResource(coordinate, ".pom");
            try {
                transport.downloadToFile(url, cache.pathPom(coordinate),
                        url + ".sha1", coordinate.toString(), repository);
                return PomParser.parse(cache.pathPom(coordinate), coordinate);
            } catch (HttpTransport.NotFound notFound) {
                misses++;
                errors.append(notFound.getMessage()).append(" ; ");
            } catch (HttpTransport.Cancelled cancelled) {
                throw cancelled(cancelled);
            } catch (ResolverException invalid) {
                // Le dépôt a RÉPONDU (téléchargement et somme vérifiés) mais le
                // contenu est rejeté : effacer le fichier du cache et le DIRE.
                try {
                    Files.deleteIfExists(cache.pathPom(coordinate));
                } catch (IOException purgeImpossible) {
                    // Le fichier invalide restera jusqu'à sa prochaine
                    // réécriture — sans conséquence : le parse échouera pareil.
                }
                downloadedButInvalid = true;
                errors.append(url).append(" : ").append(invalid.getMessage())
                        .append(" ; ");
            } catch (IOException e) {
                errors.append(url).append(" : ").append(e.getMessage()).append(" ; ");
            }
        }
        if (misses == repositories.size()) {
            // Absence PARTOUT : c'est elle que le cache négatif mémorise.
            cache.markNotFound(coordinate, "pom", repositories);
        }
        throw new ResolverException((downloadedButInvalid
                ? "POM invalide pour " + coordinate
                        + " (téléchargé mais son contenu est rejeté)"
                : "POM introuvable pour " + coordinate)
                + " — dépôts essayés : " + errors);
    }

    /**
     * Chemin de ressource Maven d'une coordonnée.
     */
    private static String pathResource(Coordinate coordinate, String suffixed) {
        return pathDirectory(coordinate) + "/" + coordinate.artifact() + "-"
                + coordinate.version() + suffixed;
    }

    /** Chemin du RÉPERTOIRE de version d'une coordonnée (base des fichiers
     * de variante Gradle, qui ne portent pas le nom Maven conventionnel). */
    private static String pathDirectory(Coordinate coordinate) {
        return "/" + coordinate.group().replace('.', '/') + "/"
                + coordinate.artifact() + "/" + coordinate.version();
    }

    /**
     * Substitue les propriétés {@code ${...}} (bornée à 8 itérations ; une propriété
     * inconnue reste telle quelle avec avertissement).
     */
    private String substitute(String value, Map<String, String> properties) {
        if (value == null || !value.contains("${")) {
            return value;
        }
        String current = value;
        for (int iteration = 0; iteration < 8; iteration++) {
            if (!current.contains("${")) {
                return current;
            }
            StringBuilder result = new StringBuilder();
            int i = 0;
            boolean changed = false;
            while (i < current.length()) {
                int start = current.indexOf("${", i);
                if (start < 0) {
                    result.append(current, i, current.length());
                    break;
                }
                int end = current.indexOf('}', start + 2);
                if (end < 0) {
                    result.append(current, i, current.length());
                    break;
                }
                result.append(current, i, start);
                String key = current.substring(start + 2, end);
                String replacement = properties.get(key);
                if (replacement != null) {
                    result.append(replacement);
                    changed = true;
                } else {
                    result.append(current, start, end + 1);
                }
                i = end + 1;
            }
            current = result.toString();
            if (!changed) {
                if (current.contains("${")) {
                    warnings.accept(texts.pomUnknownProperty(current));
                }
                return current;
            }
        }
        return current;
    }

    /** Extrait quelques coordonnées de la file pour un diagnostic de borne. */
    private static List<String> extract(Deque<Request> file) {
        List<String> preview = new ArrayList<>();
        for (Request request : file) {
            preview.add(request.coordinate().toString());
            if (preview.size() >= 5) {
                break;
            }
        }
        return preview;
    }
}

package jo.forge.setup.install;

import jo.forge.setup.download.InstallCancelledException;
import jo.forge.setup.download.InstallException;
import jo.forge.setup.manifest.ComponentManifest;
import jo.forge.setup.manifest.EngineManifest;
import jo.forge.setup.manifest.ContentFingerprint;
import jo.forge.setup.manifest.ManifestVerifier;
import jo.forge.setup.util.Files2;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Installateur du moteur : planification, téléchargement reprenable, vérification,
 * extraction protégée, installation atomique, mise à jour, réparation, désinstallation.
 *
 * <p>Ordre garanti pour l'atomicité : tout le contenu est extrait dans un répertoire de
 * préparation invisible ({@code engines/.staging-&lt;uuid&gt;}), posé en lecture seule,
 * puis <em>renommé</em> en {@code engines/&lt;version&gt;} ; l'état
 * ({@code installed.json}) n'est basculé qu'en dernier, atomiquement. Un échec à
 * n'importe quel pas laisse l'état précédent intact et supprime la préparation. La
 * RÉINSTALLATION de la même version suit la même règle : l'ancien moteur est mis à
 * l'écart ({@code .old-&lt;uuid&gt;}) et non détruit, rétabli si le nouveau n'arrive
 * pas, et {@link #rétablirSiInterrompue()} répare au démarrage une installation
 * tuée entre les deux.</p>
 *
 * <p><b>Économie de données mobiles</b> (v0.2.9) : les composants dont l'empreinte
 * de contenu est déjà dans le cache ({@code forge/cache/composants}) sont LIÉS
 * depuis le cache au lieu d'être téléchargés — une mise à jour du moteur ne
 * re-télécharge que ce qui a réellement changé. Le cache est en outre AMORCÉ depuis
 * le moteur précédemment installé : quand un composant du nouveau manifeste a la
 * même empreinte qu'un composant en place, ses fichiers sont mis en cache avant
 * d'être supprimés avec l'ancien moteur (la première mise à jour vers une version
 * à empreintes est donc elle aussi économique). Le cache survit aux mises à jour
 * et aux désinstallations ; sa purge est explicite ({@link #purgerCache()}).</p>
 */
public final class EngineInstaller {

    private final ForgeHome home;
    private final ComponentSource source;
    private final ArchiveExtractor extractor;
    private final ComponentsCache cache;

    /**
     * Crée l'installateur.
     *
     * @param home    racine Forge de l'application.
     * @param source  source des archives (réseau ou répertoire local hors ligne).
     * @param extractor extracteur (plafond de taille configurable).
     */
    public EngineInstaller(ForgeHome home, ComponentSource source, ArchiveExtractor extractor) {
        this.home = home;
        this.source = source;
        this.extractor = extractor;
        this.cache = new ComponentsCache(home.cacheComponents());
    }

    /**
     * Résultat d'une installation : l'état posé, ce qui n'a PAS été téléchargé.
     *
     * @param état            état installé.
     * @param octetsÉvités    octets réseau économisés (composants réutilisés du cache).
     * @param composantsRéutilisés identifiants des composants servis par le cache.
     */
    public record ResultInstallation(InstalledState state, long bytesAvoided,
                                       List<String> componentsReused) {

        /**
         * Valide le résultat.
         */
        public ResultInstallation {
            componentsReused = componentsReused == null
                    ? List.of() : List.copyOf(componentsReused);
        }
    }

    /**
     * État d'installation courant (ou {@code null} si aucun moteur).
     *
     * @return l'état lu, ou {@code null}.
     */
    public InstalledState currentState() {
        return InstalledState.fromFile(home.installedState());
    }

    /**
     * Répare les traces d'une installation interrompue (constat M-1), au démarrage de
     * la coquille :
     * <ul>
     *   <li>l'état pointe un moteur ABSENT mais un {@code .old-<uuid>} existe — la
     *       réinstallation a été tuée entre la mise à l'écart de l'ancien moteur et
     *       l'arrivée du nouveau : l'ancien est RÉTABLI à sa place, le moteur redevient
     *       utilisable sans aucune action de l'utilisateur ;</li>
     *   <li>les {@code .staging-<uuid>} et {@code .old-<uuid>} restants (morts avant le
     *       basculement d'état) sont purgés.</li>
     * </ul>
     *
     * @return {@code true} si un moteur a été rétabli depuis sa mise à l'écart.
     */
    public boolean restoreIfInterrupted() {
        boolean restored = false;
        InstalledState state = currentState();
        if (state != null) {
            Path destination = home.engineDir(state.engineVersion());
            if (!Files.exists(destination)) {
                Path replacement = plusRecent(home.engines(), ".old-");
                if (replacement != null) {
                    try {
                        Files.createDirectories(home.engines());
                        Files.move(replacement, destination);
                        destination.toFile().setWritable(false, false);
                        restored = true;
                    } catch (IOException unrecoverable) {
                        // Le moteur reste absent : l'utilisateur sera guidé par le
                        // bouton Réparer — les orphelins partent ci-dessous.
                    }
                }
            }
        }
        purgeInterrupted(".staging-");
        purgeInterrupted(".old-");
        return restored;
    }

    /**
     * Le répertoire caché le plus récent du préfixe donné dans engines/, ou null.
     */
    private Path plusRecent(Path engines, String prefix) {
        Path found = null;
        try (var candidates = Files.list(engines)) {
            for (Path candidate : (Iterable<Path>) candidates::iterator) {
                if (!candidate.getFileName().toString().startsWith(prefix)) {
                    continue;
                }
                if (found == null) {
                    found = candidate;
                } else {
                    try {
                        if (Files.getLastModifiedTime(candidate)
                                .compareTo(Files.getLastModifiedTime(found)) > 0) {
                            found = candidate;
                        }
                    } catch (IOException unreadable) {
                        // Garde l'ordre de parcours.
                    }
                }
            }
        } catch (IOException stepOfDirectory) {
            // engines/ absent : rien à nettoyer.
        }
        return found;
    }

    /**
     * Supprime les répertoires cachés du préfixe donné (préparations et mises à
     * l'écart orphelines d'une installation morte avant le basculement d'état).
     */
    private void purgeInterrupted(String prefix) {
        Path engines = home.engines();
        if (!Files.isDirectory(engines)) {
            return;
        }
        try (var candidates = Files.list(engines)) {
            for (Path candidate : (Iterable<Path>) candidates::iterator) {
                if (candidate.getFileName().toString().startsWith(prefix)) {
                    restoreWriting(candidate);
                    Files2.removeRecursivement(candidate);
                }
            }
        } catch (IOException ignored) {
            // Le démarrage ne doit jamais échouer pour un nettoyage.
        }
    }

    /**
     * Indique si le cache détient déjà un composant, sain et complet (affichage
     * de la coquille AVANT installation : « déjà téléchargé — aucun octet »).
     *
     * @param composant composant du manifeste chargé.
     * @return {@code true} si l'installation le servira depuis le cache.
     */
    public boolean componentInCache(ComponentManifest component) {
        return cache.enteredSaine(component) != null;
    }

    /**
     * Taille du cache de composants sur disque (affichage, purge guidée).
     *
     * @return la taille en octets (0 si vide).
     */
    public long sizeCache() {
        return cache.size();
    }

    /**
     * Purge le cache des composants (bouton explicite de la coquille). Ne touche
     * ni au moteur installé, ni à son état : la prochaine installation re-téléchargera
     * ce qu'il faut.
     *
     * @return {@code true} si le cache a été supprimé (ou n'existait pas).
     */
    public boolean purgeCache() {
        return cache.purge();
    }

    /**
     * Installe (ou met à jour) le moteur décrit par un manifeste vérifié.
     *
     * <p>Les composants applicables à l'ABI sont installés, dépendances d'abord,
     * depuis le cache de composants quand leur empreinte y est déjà (aucun octet
     * réseau), sinon par téléchargement (puis mise en cache pour les prochaines
     * fois). Si un moteur est déjà installé avec la même version, l'installation
     * est refaite (réparation complète — gratuite quand le cache couvre tout).</p>
     *
     * @param manifest manifeste signé, déjà vérifié par {@link ManifestVerifier}.
     * @param abi      ABI de l'appareil (ex. {@code arm64-v8a}).
     * @param progress rapporteur de progression (peut être nul).
     * @param cancel   jeton d'annulation : le partiel est conservé pour reprise.
     * @return l'état installé et les octets économisés.
     * @throws InstallCancelledException si annulation demandée.
     * @throws InstallException          en cas d'erreur de téléchargement, de vérification
     *                                   ou d'installation.
     */
    public ResultInstallation install(EngineManifest manifest, String abi,
                                  jo.forge.setup.download.Downloader.ProgressListener progress,
                                  jo.forge.setup.download.CancellationToken cancel) {
        List<ComponentManifest> ordered = order(manifest, manifest.forAbi(abi));
        InstalledState previous = currentState();

        // Amorçage : sauver dans le cache les composants du moteur en place dont le
        // contenu correspond à ce que le nouveau manifeste réclame — AVANT que
        // l'ancien moteur ne soit supprimé (économie dès la première mise à jour
        // à empreintes, ex. v0.2.8 → v0.2.9).
        bootstrapCache(ordered, previous);

        Path staging = home.engines().resolve(".staging-" + UUID.randomUUID());
        try {
            Files.createDirectories(home.engines());
            Files.createDirectories(staging);

            List<InstalledState.InstalledComponent> installed = new ArrayList<>();
            List<String> reused = new ArrayList<>();
            long bytesAvoided = 0;
            java.util.Set<String> filesAlreadySeen = new java.util.HashSet<>();
            for (ComponentManifest component : ordered) {
                cancel.check();
                Map<String, String> files;
                ComponentsCache.Entered entered = cache.enteredSaine(component);
                if (entered != null
                        && cache.linkIn(component.fingerprint(), staging,
                        entered.files())) {
                    // Réutilisé : aucun octet réseau, sommes déjà vérifiées.
                    files = entered.files();
                    reused.add(component.id());
                    bytesAvoided += component.size();
                } else {
                    Path archive = source.fetch(component, progress, cancel);
                    verifyFingerprint(component, archive);
                    extractor.extract(archive, staging);
                    // Seuls les fichiers NOUVEAUX appartiennent à ce composant (un composant
                    // suivant ne doit pas hériter des fichiers du précédent).
                    files = newFiles(staging, filesAlreadySeen);
                    // Le composant rejoint le cache pour les prochaines installations
                    // (best effort — jamais au prix de l'installation).
                    cache.peupler(component, staging, files);
                }
                filesAlreadySeen.addAll(files.keySet());
                installed.add(new InstalledState.InstalledComponent(component.id(),
                        component.version(), files));
            }

            // Lecture seule sur le CONTENU (pas la racine : le renommage d'un
            // répertoire exige le droit d'écriture sur lui-même sous Linux).
            placeReadSingle(staging);

            Path destination = home.engineDir(manifest.engineVersion());
            Path replacement = null;
            if (Files.exists(destination)) {
                // Constat M-1 : l'ancien moteur n'est plus DÉTRUIT avant l'arrivée du
                // nouveau — un processus tué, un stockage plein ou un renommage
                // refusé entre les deux laissait installed.json pointer sur un
                // répertoire supprimé : plus de moteur utilisable, sans retour
                // arrière. Il est mis à l'écart sous .old-<uuid> (la Javadoc de la
                // classe redevient vraie pour la RÉINSTALLATION, pas seulement la
                // mise à jour) et rétabli si le nouveau n'arrive pas.
                replacement = home.engines().resolve(".old-" + UUID.randomUUID());
                restoreWriting(destination);
                Files.move(destination, replacement);
            }
            try {
                Files.move(staging, destination);
            } catch (IOException failureMove) {
                if (replacement != null && !Files.exists(destination)) {
                    // Retour arrière : l'ancien moteur reprend sa place — jamais de
                    // trou entre les deux.
                    Files.move(replacement, destination);
                    destination.toFile().setWritable(false, false);
                }
                throw failureMove;
            }
            // La racine du moteur installé devient elle aussi lecture seule.
            destination.toFile().setWritable(false, false);

            InstalledState newState = new InstalledState(InstalledState.FORMAT_VERSION,
                    manifest.engineVersion(), Instant.now().toString(), installed,
                    manifest.sequence());
            writeState(newState);

            // Succès : purge des archives téléchargées et de l'ancien moteur.
            purgeDownloads();
            if (replacement != null) {
                restoreWriting(replacement);
                Files2.removeRecursivement(replacement);
            }
            if (previous != null
                    && !previous.engineVersion().equals(manifest.engineVersion())) {
                Path old = home.engineDir(previous.engineVersion());
                restoreWriting(old);
                Files2.removeRecursivement(old);
            }
            return new ResultInstallation(newState, bytesAvoided, reused);
        } catch (IOException ioError) {
            throw new InstallException("Installation impossible : " + ioError.getMessage(),
                    ioError);
        } finally {
            // Le staging a pu rester en lecture seule : rétablir avant suppression.
            restoreWriting(staging);
            Files2.removeRecursivement(staging);
        }
    }

    /**
     * Vérifie que l'archive téléchargée correspond à l'EMPREINTE DE CONTENU du
     * manifeste signé (correctif v0.2.20, rapport appareil v0.2.19) : la somme
     * SHA-256 garantit que l'octet est celui que le manifeste annonce, l'empreinte
     * que le CONTENU extrait sera celui que le cache et la réparation serviront
     * ensuite. La chaîne v0.2.15–v0.2.19 publiait exactement l'incohérence que ce
     * garde intercepte pour kotlin-compiler (somme d'une archive, empreinte d'une
     * autre — sans plugin) : sur un appareil sans cache, l'installation échouait
     * sur la somme ; sur un appareil AVEC cache, c'était pire — l'empreinte
     * périmée faisait servir l'ancien contenu sans plugin, SANS AUCUN échec, et le
     * bouton Réparer re-servait le même cache. Ce contrôle échoue désormais
     * nommément, AVANT extraction, dès que la chaîne de publication ment.
     *
     * @param composant composant voulu (empreinte du manifeste signé).
     * @param archive   archive complète, somme déjà vérifiée par la source.
     * @throws InstallException si l'empreinte de l'archive ne correspond pas au
     *                           manifeste — installation refusée, état intact.
     */
    private static void verifyFingerprint(ComponentManifest component, Path archive) {
        if (component.fingerprint() == null) {
            return; // Manifeste antérieur à v0.2.9 : pas d'identité de contenu.
        }
        String fingerprint;
        try {
            fingerprint = ContentFingerprint.ofArchive(archive);
        } catch (IOException unreadable) {
            throw new InstallException("composant " + component.id()
                    + " : archive téléchargée illisible ("
                    + unreadable.getMessage() + ")");
        }
        if (!fingerprint.equals(component.fingerprint())) {
            throw new InstallException("composant " + component.id()
                    + " : l'archive téléchargée ne correspond pas à l'empreinte de "
                    + "contenu du manifeste signé — chaîne de publication "
                    + "incohérente, installation refusée");
        }
    }

    /**
     * Amorce le cache depuis le moteur précédent : chaque composant réclamé par le
     * nouveau manifeste dont l'empreinte de contenu correspond à un composant EN
     * PLACE (mêmes fichiers, mêmes sommes — vérifiés sur disque) rejoint le cache
     * par lien dur, avant la suppression de l'ancien moteur. Échecs silencieux :
     * sans amorçage, le composant sera simplement téléchargé.
     */
    private void bootstrapCache(List<ComponentManifest> ordered, InstalledState previous) {
        if (previous == null) {
            return;
        }
        Path oldEngine = home.engineDir(previous.engineVersion());
        if (!Files.isDirectory(oldEngine)) {
            return;
        }
        for (ComponentManifest component : ordered) {
            if (component.fingerprint() == null) {
                continue;
            }
            InstalledState.InstalledComponent old = previous.component(component.id());
            if (old == null || old.files().isEmpty()) {
                continue;
            }
            if (!ContentFingerprint.ofCarte(old.files())
                    .equals(component.fingerprint())) {
                continue;
            }
            if (!filesHealthy(oldEngine, old.files())) {
                continue; // Altéré : pas d'amorçage sur du contenu douteux.
            }
            cache.peupler(component, oldEngine, old.files());
        }
    }

    /**
     * Vérifie que des fichiers d'un moteur installé correspondent bien à leurs
     * sommes (base de l'amorçage : ne mettre en cache que du contenu sain).
     */
    private static boolean filesHealthy(Path engine, Map<String, String> files) {
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path path = engine.resolve(file.getKey());
            if (!Files.isRegularFile(path)) {
                return false;
            }
            try {
                if (!Files2.sha256(path).equals(file.getValue())) {
                    return false;
                }
            } catch (IOException unreadable) {
                return false;
            }
        }
        return true;
    }

    /**
     * Porte anti-recul (constat M-2) : un manifeste signé légitimement mais ANCIEN —
     * compte GitHub compromis, miroir périmé, CDN servant un manifeste replayé — ne
     * doit pas pouvoir ramener un appareil vers un moteur révoqué. La séquence du
     * manifeste est comparée à la DERNIÈRE séquence installée, mémorisée dans
     * l'état : strictement inférieure = refus ; égale = réinstallation (réparation) ;
     * supérieure = mise à jour. Un manifeste SANS séquence est refusé dès qu'une
     * séquence est installée — sans elle, le recul est indéterminable (et
     * l'installation réinitialiserait la mémoire anti-recul). Les états antérieurs
     * au mécanisme (séquence 0) n'empêchent rien : la première installation
     * séquencée pose le premier verrou. L'échappatoire volontaire reste la
     * DÉSINSTALLATION, qui efface l'état et donc le verrou.
     *
     * @param manifeste manifeste signé proposé par le canal.
     * @return {@code null} si l'installation peut suivre, sinon le message de refus.
     */
    public String refusalAntiRollback(EngineManifest manifest) {
        InstalledState state = currentState();
        if (state == null || state.lastSequence() <= 0) {
            return null;
        }
        if (manifest.sequence() <= 0) {
            return "Manifeste sans séquence anti-recul alors que la séquence "
                    + state.lastSequence() + " est installée — recul "
                    + "indéterminable, refusé";
        }
        if (manifest.sequence() < state.lastSequence()) {
            return "Manifeste trop ancien (séquence " + manifest.sequence()
                    + " < " + state.lastSequence() + " déjà installée) — recul "
                    + "refusé : canal compromis ou miroir périmé";
        }
        return null;
    }

    /**
     * Vérifie l'intégrité du moteur installé (base de la réparation).
     *
     * @return la liste des fichiers altérés (chemin relatif) ; vide si tout est sain.
     * @throws InstallException si aucun moteur n'est installé.
     */
    public List<String> verify() {
        InstalledState state = currentState();
        if (state == null) {
            throw new InstallException("Aucun moteur installé à vérifier");
        }
        Path engine = home.engineDir(state.engineVersion());
        List<String> altered = new ArrayList<>();
        for (InstalledState.InstalledComponent component : state.components()) {
            for (Map.Entry<String, String> file : component.files().entrySet()) {
                Path path = engine.resolve(file.getKey());
                if (!Files.exists(path)) {
                    altered.add(file.getKey() + " (absent)");
                    continue;
                }
                String sum = Files2.sha256Strict(path);
                if (!sum.equals(file.getValue())) {
                    altered.add(file.getKey() + " (somme invalide)");
                }
            }
        }
        return altered;
    }

    /**
     * Désinstalle le moteur : répertoire moteur, état et téléchargements.
     *
     * @return {@code true} si un moteur a été désinstallé.
     */
    public boolean uninstall() {
        InstalledState state = currentState();
        if (state == null) {
            return false;
        }
        Path engine = home.engineDir(state.engineVersion());
        restoreWriting(engine);
        Files2.removeRecursivement(engine);
        purgeDownloads();
        try {
            Files.deleteIfExists(home.installedState());
        } catch (IOException ioError) {
            throw new InstallException("Désinstallation incomplète : "
                    + ioError.getMessage(), ioError);
        }
        return true;
    }

    // ---- Aides -------------------------------------------------------------

    /**
     * Ordonne les composants par dépendances (les requis avant les requérants) ;
     * le cycle de dépendances est impossible car le manifeste ne référence que des
     * identifiants présents et l'ordre du manifeste brise les ambiguïtés.
     */
    private List<ComponentManifest> order(EngineManifest manifest,
                                             List<ComponentManifest> components) {
        LinkedHashSet<ComponentManifest> ordered = new LinkedHashSet<>();
        for (ComponentManifest component : components) {
            order(manifest, component, ordered, 0);
        }
        return List.copyOf(ordered);
    }

    /**
     * Insère un composant après ses dépendances, récursivement borné.
     */
    private void order(EngineManifest manifest, ComponentManifest component,
                            LinkedHashSet<ComponentManifest> ordered, int depth) {
        if (depth > 64) {
            throw new InstallException("Dépendances de composants trop profondes ou circulaires");
        }
        for (String dependency : component.depends()) {
            order(manifest, manifest.component(dependency), ordered, depth + 1);
        }
        ordered.add(component);
    }

    /**
     * Calcule les sommes des fichiers apparus depuis le dernier appel (chaque composant
     * reçoit exactement ses fichiers, jamais ceux d'un prédécesseur).
     */
    private Map<String, String> newFiles(Path staging,
                                                  java.util.Set<String> alreadySeen)
            throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        try (var paths = Files.walk(staging)) {
            paths.filter(Files::isRegularFile).forEach(path -> {
                String relative = staging.relativize(path).toString().replace('\\', '/');
                if (alreadySeen.add(relative)) {
                    files.put(relative, Files2.sha256Strict(path));
                }
            });
        }
        return files;
    }

    /**
     * Pose le CONTENU du moteur en lecture seule (+x pour le propriétaire, exigence
     * ART pour le code chargé et les binaires exécutés) ; la racine reste inscriptible
     * pour permettre le renommage du staging. Utilise les réglages portables de
     * {@link java.io.File} : identiques sur JVM et ART.
     */
    private void placeReadSingle(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                if (path.equals(root)) {
                    continue; // Racine : inscriptible jusqu'au renommage.
                }
                java.io.File file = path.toFile();
                file.setReadable(true, true);
                file.setWritable(false, false);
                file.setExecutable(true, true);
            }
        }
    }

    /**
     * Rétablit le droit d'écriture sur un arbre avant suppression ou remplacement —
     * un répertoire non inscriptible refuse la suppression de ses entrées.
     */
    private void restoreWriting(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                java.io.File file = path.toFile();
                file.setWritable(true, true);
            }
        } catch (IOException ignored) {
            // La suppression qui suit remontera l'erreur réelle.
        }
    }

    /**
     * Écrit l'état d'installation atomiquement.
     */
    private void writeState(InstalledState state) {
        try {
            Files.createDirectories(home.installedState().getParent());
            Files2.writeAtomic(home.installedState(), state.toJson().getBytes(
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException ioError) {
            throw new InstallException("Écriture de l'état impossible : "
                    + ioError.getMessage(), ioError);
        }
    }

    /**
     * Purge les téléchargements (archives et partiels).
     */
    private void purgeDownloads() {
        Files2.removeRecursivement(home.downloads());
    }
}

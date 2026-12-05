package jo.forge.bench;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.client.EngineClient;
import jo.forge.client.JavaVmLauncher;
import jo.forge.client.VmSpec;
import jo.forge.json.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Le moteur vu par le banc (chantier 0) : lancé dans une VM SÉPARÉE — comme la
 * coquille lance le moteur sur l'appareil — et piloté par le contrat du module
 * client. Le même moteur vit TOUS les scénarios d'un projet (S2 mesure le
 * « sans modification » d'un moteur CHAUD) ; S1 lance un moteur fraîchement
 * démarré sur des caches vidés.
 *
 * <p>Le classpath de la VM moteur est celui du banc ({@code java.class.path}) :
 * l'équivalent JVM du {@code CLASSPATH} engine.jar + lib/*.jar que la coquille
 * assemble sur l'appareil — c'est pourquoi le module bench consomme les
 * configurations {@code kotlinCompiler}/{@code composeCompiler}/{@code kspFrontend}
 * du moteur, jamais des versions redéclarées.</p>
 */
final class MoteurBanc implements AutoCloseable {

    /** La classe principale du moteur (même main que la coquille lance). */
    private static final String MAIN_MOTEUR = "jo.forge.engine.bootstrap.EngineMain";

    private final EngineClient client;
    private final Collecteur collecteur;
    private final List<String> journalMoteur;

    private MoteurBanc(EngineClient client, Collecteur collecteur,
                       List<String> journalMoteur) {
        this.client = client;
        this.collecteur = collecteur;
        this.journalMoteur = journalMoteur;
    }

    /** Le résultat mesuré d'un build. */
    record ResultatBuild(boolean succes, long dureeMs, Map<String, TacheVue> taches,
                         long octetsTelecharges, String detailEchec) {
    }

    /** Une tâche vue dans la trace : état, durée, compteurs. */
    record TacheVue(String etat, long dureeMs, Map<String, Long> compteurs) {
    }

    /**
     * Lance un moteur frais.
     *
     * @param forgeHome  le répertoire moteur INSTALLÉ (layout de l'installateur :
     *                   {@code engines/<version>} y vit, le cache partagé
     *                   {@code cache/} en dérive — D-18).
     * @param tasMoteurMo le tas de la VM moteur en Mo.
     * @return le moteur lancé, protocole négocié.
     * @throws IOException si le lancement ou la poignée de main échoue.
     */
    static MoteurBanc lancer(Path forgeHome, int tasMoteurMo) throws IOException {
        Collecteur collecteur = new Collecteur();
        List<String> journal = new ArrayList<>();
        // Layout de l'installateur (décision D-18) : FORGE_ENGINE_DIR pointe
        // engines/<version>, et le cache partagé en dérive (parent du parent
        // + « cache »). Pointé ailleurs, le moteur écrirait son cache à un
        // endroit que le banc ne vide pas — S1 n'aurait pas été froid.
        Path engineDir = forgeHome.resolve("engines")
                .resolve(jo.forge.engine.EngineVersion.CURRENT);
        VmSpec spec = new VmSpec(List.of(System.getProperty("java.class.path")),
                MAIN_MOTEUR, tasMoteurMo, List.of("--lang=fr"),
                Map.of("FORGE_ENGINE_DIR", engineDir.toString()));
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), spec,
                "banc", collecteur, collecteur::moteurMort,
                ligne -> {
                    synchronized (journal) {
                        if (journal.size() < 500) {
                            journal.add(ligne);
                        }
                    }
                });
        return new MoteurBanc(client, collecteur, journal);
    }

    /** Le PID du processus moteur (mesure mémoire). */
    long pid() {
        return client.process().pid();
    }

    /**
     * Les dernières lignes du journal de diagnostics du moteur : son stderr ET
     * les événements de canal côté client (raison d'une coupure) — le journal
     * borné du client ({@link EngineClient#logErrors()}).
     */
    List<String> journalMoteur() {
        return client.logErrors();
    }

    /** Le code de sortie du moteur (null s'il vit encore) — diagnostic de mort. */
    Integer codeSortieMoteur() {
        return client.codeExited();
    }

    /** Demande l'arrêt propre puis détruit (le banc ne laisse rien tourner). */
    @Override
    public void close() {
        try {
            client.shutdown().get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // Moteur muet : destruction immédiate ci-dessous.
        }
        client.kill();
    }

    /**
     * Exécute UN build de bout en bout et collecte ses mesures : durées par
     * tâche depuis les événements, compteurs depuis la TRACE JSON (écrite par
     * le moteur avant la fin), octets téléchargés depuis les événements.
     *
     * @param buildId     l'identifiant du build (doit être unique par session).
     * @param racine      la racine du projet (copie de travail).
     * @param memoire     la surveillance mémoire (démarrée avant l'appel).
     * @param delaiMaxS   le délai maximal du build, en secondes.
     * @return le résultat (réussite ou échec honnête, jamais d'exception pour
     *         un build qui échoue — le banc consigne).
     */
    ResultatBuild construire(String buildId, Path racine, Memoire memoire, long delaiMaxS) {
        BuildRequest requete = new BuildRequest(buildId, racine.toString(),
                new BuildOptions(2, false, false, false, 4096, "x86_64",
                        BuildEvent.LogEvent.LogLevel.LIFECYCLE, List.of("assemble"),
                        "fr"));
        Collecteur.BuildVu vu = collecteur.inscrire(buildId);
        try {
            BuildStarted accuse = client.startBuild(requete).get(120, TimeUnit.SECONDS);
            if (!buildId.equals(accuse.buildId())) {
                return new ResultatBuild(false, 0, Map.of(), 0,
                        "accusé de démarrage inattendu : " + accuse.buildId());
            }
            BuildEvent.BuildFinished fin = vu.fin.get(delaiMaxS, TimeUnit.SECONDS);
            Map<String, TacheVue> taches = tachesDepuisTrace(racine, buildId);
            if (taches.isEmpty()) {
                // Trace absente (échec précoce) : les événements disent au moins
                // les durées et les états.
                taches = vu.taches();
            }
            return new ResultatBuild(fin.success(), fin.durationMs(), taches,
                    vu.octetsTelecharges(),
                    fin.success() ? "" : messageEchec(fin));
        } catch (TimeoutException delai) {
            client.cancel(buildId);
            return new ResultatBuild(false, 0, Map.of(), 0,
                    "délai dépassé (" + delaiMaxS + " s) — build annulé");
        } catch (InterruptedException interrompu) {
            Thread.currentThread().interrupt();
            return new ResultatBuild(false, 0, Map.of(), 0, "banc interrompu");
        } catch (Exception echec) {
            return new ResultatBuild(false, 0, Map.of(), 0,
                    "échec de build : " + racineMessage(echec));
        }
    }

    /** La valeur TEXTE d'une carte JSON (vide si absente). */
    private static String texteDe(Map<?, ?> carte, String cle) {
        Object valeur = carte.get(cle);
        return valeur == null ? "" : String.valueOf(valeur);
    }

    private static String messageEchec(BuildEvent.BuildFinished fin) {
        return fin.message() == null || fin.message().isBlank()
                ? "échec (voir la trace du build)" : fin.message();
    }

    /**
     * Les tâches de la TRACE JSON du build (version 2 du format, chantier 0) :
     * états, durées et COMPTEURS — la source de vérité des mesures, écrite par
     * le moteur avant même la trame de fin.
     */
    private static Map<String, TacheVue> tachesDepuisTrace(Path racine, String buildId) {
        Path trace = racine.resolve(".forge").resolve("traces").resolve(buildId + ".json");
        if (!Files.isRegularFile(trace)) {
            return Map.of();
        }
        try {
            Object racineJson = Json.parse(Files.readString(trace));
            if (!(racineJson instanceof Map<?, ?> carte)) {
                return Map.of();
            }
            Object taches = carte.get("tâches");
            if (!(taches instanceof List<?> liste)) {
                return Map.of();
            }
            Map<String, TacheVue> vues = new LinkedHashMap<>();
            for (Object entree : liste) {
                if (!(entree instanceof Map<?, ?> tache)) {
                    continue;
                }
                Object nom = tache.get("nom");
                if (nom == null) {
                    continue;
                }
                Map<String, Long> compteurs = new LinkedHashMap<>();
                if (tache.get("compteurs") instanceof Map<?, ?> carteCompteurs) {
                    for (Map.Entry<?, ?> compteur : carteCompteurs.entrySet()) {
                        if (compteur.getKey() != null && compteur.getValue() instanceof Number nombre) {
                            compteurs.put(String.valueOf(compteur.getKey()),
                                    nombre.longValue());
                        }
                    }
                }
                vues.put(String.valueOf(nom), new TacheVue(
                        texteDe(tache, "état"),
                        tache.get("duréeMs") instanceof Number nombre
                                ? nombre.longValue() : 0L,
                        compteurs));
            }
            return vues;
        } catch (IOException | RuntimeException illisible) {
            return Map.of(); // Trace illisible : les événements prennent le relais.
        }
    }

    private static String racineMessage(Throwable erreur) {
        Throwable cause = erreur;
        while (cause.getCause() != null && cause != cause.getCause()) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null
                ? cause.getClass().getSimpleName() : cause.getMessage();
    }

    /**
     * Le consommateur d'événements du banc : une file par buildId, les durées
     * et les octets y accumulent, la fin y complète un futur.
     */
    private static final class Collecteur implements Consumer<BuildEvent> {

        private final Map<String, BuildVu> builds = new ConcurrentHashMap<>();

        static final class BuildVu {
            final CompletableFuture<BuildEvent.BuildFinished> fin =
                    new CompletableFuture<>();
            final Map<String, TacheVue> taches = new ConcurrentHashMap<>();
            final java.util.concurrent.atomic.AtomicLong octets =
                    new java.util.concurrent.atomic.AtomicLong();

            void accumuler(BuildEvent evenement) {
                if (evenement instanceof BuildEvent.TaskStateEvent etat
                        && etat.state() != BuildEvent.TaskState.STARTED) {
                    taches.put(etat.taskName(), new TacheVue(
                            etat.state().name(), etat.durationMs(), Map.of()));
                } else if (evenement instanceof BuildEvent.DownloadEvent telechargement
                        && telechargement.done() && !telechargement.failed()) {
                    octets.addAndGet(Math.max(0, telechargement.bytesDownloaded()));
                } else if (evenement instanceof BuildEvent.BuildFinished terminee) {
                    fin.complete(terminee);
                }
            }

            Map<String, TacheVue> taches() {
                return Map.copyOf(taches);
            }

            long octetsTelecharges() {
                return octets.get();
            }
        }

        BuildVu inscrire(String buildId) {
            return builds.computeIfAbsent(buildId, id -> new BuildVu());
        }

        void moteurMort() {
            // Le moteur meurt : les builds en attente reçoivent une fin honnête.
            for (BuildVu vu : builds.values()) {
                vu.fin.complete(new BuildEvent.BuildFinished("", 0, false, "", 0,
                        "le moteur est mort en cours de build", false));
            }
        }

        @Override
        public void accept(BuildEvent evenement) {
            if (evenement == null) {
                return;
            }
            if (evenement instanceof BuildEvent.LogEvent ligne) {
                BuildVu vu = builds.get(ligne.buildId());
                if (vu != null) {
                    vu.accumuler(evenement);
                }
                return;
            }
            String buildId = buildIdDe(evenement);
            if (buildId == null) {
                return;
            }
            BuildVu vu = inscrire(buildId);
            vu.accumuler(evenement);
        }

        private static String buildIdDe(BuildEvent evenement) {
            if (evenement instanceof BuildEvent.LogEvent ligne) {
                return ligne.buildId();
            }
            if (evenement instanceof BuildEvent.DiagnosticEvent diagnostic) {
                return diagnostic.buildId();
            }
            if (evenement instanceof BuildEvent.TaskStateEvent etat) {
                return etat.buildId();
            }
            if (evenement instanceof BuildEvent.ProgressEvent progression) {
                return progression.buildId();
            }
            if (evenement instanceof BuildEvent.DownloadEvent telechargement) {
                return telechargement.buildId();
            }
            if (evenement instanceof BuildEvent.HeartbeatEvent pulsation) {
                return pulsation.buildId();
            }
            if (evenement instanceof BuildEvent.BuildFinished terminee) {
                return terminee.buildId();
            }
            return null;
        }
    }
}

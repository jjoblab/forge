package jo.forge.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.api.BuildStarted;
import jo.forge.client.DeviceVmLauncher;
import jo.forge.client.EngineClient;
import jo.forge.client.EngineLog;
import jo.forge.setup.download.CancellationToken;
import jo.forge.client.install.InstallPlan;
import jo.forge.setup.download.InstallCancelledException;
import jo.forge.setup.install.ArchiveExtractor;
import jo.forge.setup.install.ComponentSource;
import jo.forge.setup.install.EngineInstaller;
import jo.forge.setup.install.ForgeHome;
import jo.forge.setup.install.InstalledState;
import jo.forge.setup.manifest.EngineChannel;
import jo.forge.setup.manifest.ComponentManifest;
import jo.forge.setup.manifest.EngineManifest;

/**
 * Écran principal de la coquille : état du moteur (installé et version, ou absent
 * avec ses explications), écran de build (étape 11) — chemin du projet, lancement,
 * progression, journal en flux, diagnostics, installation de l'APK produit — et
 * diagnostic exportable (étape de débogage sur appareil) : copie et partage du
 * journal de build, du journal du moteur (stderr) et de la dernière trace.
 *
 * <p>Cette activité ne contient aucune logique de construction : tout part dans le
 * moteur, processus séparé. Les textes viennent des ressources (jamais en dur).</p>
 */
public class MainActivity extends Activity {

    private TextView statusText;
    private TextView statusHint;
    private Button testButton;
    private EditText channelUrl;
    private Button buttonManifest;
    private TextView textComponents;
    private TextView warningData;
    private Button buttonInstaller;
    private Button buttonCancelInstall;
    private ProgressBar barInstall;
    private TextView summaryInstall;
    private Button buttonUninstall;
    private EditText pathProject;
    private Button buttonImportExamples;
    private Button buildButton;
    private Button synchronizeButton;
    private Button cancelButton;
    private Button installerButton;
    private Button buttonVerbosity;
    private Button buttonLanguage;
    private EditText inputTargetTasks;
    private EditText inputParallelism;
    private Switch switchOffline;
    private Switch switchLowMemory;
    private Button buttonCopyLogs;
    private Button buttonShareLogs;
    private ProgressBar progress;
    private TextView logBuild;
    private TextView summaryBuild;

    /**
     * Nombre maximal de lignes du journal ÉCRAN (R7, constat L-9) : au-delà,
     * les plus anciennes sortent — la taille du texte et le coût de remise
     * en page restent bornés, quel que soit le niveau de console. Le
     * post-mortem complet vit dans la trace et le journal du moteur, pas
     * dans un TextView.
     */
    private static final int LOG_MAX_LINES = 500;

    /**
     * Regroupement des rafraîchissements du journal (R7) : un rendu au plus
     * toutes les 100 ms — à un DEBUG sur un gros build, la remise en page
     * LIGNE À LIGNE coûtait toujours plus cher.
     */
    private static final long LOG_TIMEOUT_MS = 100;

    /** Lignes affichées (bornées, les plus récentes). */
    private final java.util.ArrayDeque<String> linesLog = new java.util.ArrayDeque<>();

    /** Lignes en attente du prochain rafraîchissement groupé. */
    private final java.util.List<String> linesInWait = new java.util.ArrayList<>();

    /** Gestionnaire du fil d'interface pour les rafraîchissements groupés. */
    private final android.os.Handler managerLog =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /** Un rafraîchissement est-il déjà prévu ? */
    private boolean refreshExpected;

    /**
     * Verbosité du journal de build — le modèle des consoles de build classiques :
     * silencieux (avertissements et erreurs seulement — l'équivalent du
     * {@code -w} de Gradle, R5), essentiel (lignes de tâches, avertissements,
     * verdict), détaillé (+ informations et téléchargements), tout (+ débogage).
     */
    private enum Verbosity {
        SILENT, ESSENTIAL, VERBOSE, ALL
    }

    private Verbosity verbosity = Verbosity.ESSENTIAL;

    /** Clé de persistance de la verbosité (constat du rapport du 2026-11-21 : le
     * champ vivait en mémoire seule — un redémarrage de la coquille le remettait à
     * « essentiel », et l'utilisateur croyait ses téléchargements disparus du
     * journal). */
    private static final String PREFERENCES = "forge-coquille";
    private static final String KEY_VERBOSITY = "verbosité";

    /** Clés de persistance des paramètres du moteur (D-25) : la cible, le hors
     * ligne, le parallélisme et la basse mémoire survivent au redémarrage de la
     * coquille, comme la verbosité (même constat : un réglage perdu à l'ouverture
     * se lit comme un bug du moteur). */
    private static final String KEY_TARGET_TASKS = "cibleTaches";
    private static final String KEY_OFFLINE = "horsLigne";
    private static final String KEY_PARALLELISM = "parallelisme";
    private static final String KEY_LOW_MEMORY = "basseMemoire";

    /** Clé de persistance de la langue des sorties du moteur (protocole 8) —
     * le même constat que la verbosité : un réglage perdu à l'ouverture se lit
     * comme un bug du moteur. */
    private static final String KEY_LANGUAGE = "langueSorties";

    /** La langue courante des sorties du moteur (« fr » ou « en » — protocole 8).
     * Le moteur COMPOSE dans cette langue, la coquille affiche sans rien
     * retoucher (D-21) : c'est un argument de la requête, pas une retouche
     * des sorties reçues. */
    private String languageEngine = EngineArguments.DEFAULT_LANGUAGE;

    /** Fichier en cours de téléchargement (ligne vivante du résumé). */
    private String downloadCurrent = "";

    /** Manifeste du canal vérifié (null tant que rien n'a été chargé). */
    private EngineManifest manifestChannel;

    /** Composants du canal applicables à l'ABI de cet appareil. */
    private List<ComponentManifest> componentsChannel;

    /** Jeton d'annulation de l'installation en cours (null si aucune). */
    private volatile CancellationToken tokenInstallation;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicReference<EngineClient> engineCurrent = new AtomicReference<>();

    /** Dernier moteur lancé (jamais remis à zéro : le rapport lit ses diagnostics). */
    private final AtomicReference<EngineClient> lastClient = new AtomicReference<>();

    /** Génération du moteur courant : incrémentée à chaque arrêt attendu, pour
     * distinguer la mort attendue d'un moteur remplacé de la mort inattendue
     * du moteur en cours (seule la seconde doit alarmer l'utilisateur). */
    private final AtomicLong generationEngine = new AtomicLong();

    /** Build en cours côté moteur (décision D-20) : vrai entre l'accusé de
     * démarrage et le verdict final — une mort du moteur dans cet intervalle
     * est REPRISE automatiquement, pas affichée comme un échec. */
    private volatile boolean buildInProgress = false;

    /**
     * Le moteur courant compose-t-il lui-même les lignes de la console (protocole
     * 4, décision D-21) ? Vrai : la coquille n'AFFICHE plus que les lignes reçues
     * (le moteur dicte le format, exactement comme Gradle dicte ses sorties) et le
     * tri se fait côté moteur par l'argument {@code consoleLevel}. Faux (moteur plus
     * ancien) : la coquille retombe sur sa composition locale d'avant — le protocole
     * négocié dit laquelle des deux consoles vit.
     */
    private volatile boolean consoleOfEngine = false;

    /** Chemin du build en cours (reprise automatique D-20). */
    private volatile String buildPath = "";

    /** Le build en cours est-il un sync (reprise automatique D-20). */
    private volatile boolean buildSync = false;

    /** Paramètres du build en cours, capturés au lancement sur le fil d'interface
     * (D-25) : la reprise automatique D-20 rejoue EXACTEMENT ceux-là — l'écran
     * peut être touché pendant le build, le build repris ne change pas de cours. */
    private volatile BuildParameters parametersBuild;

    /** Tentative courante du build (1 = initiale ; +1 à chaque reprise D-20). */
    private final AtomicInteger attemptsBuild = new AtomicInteger(1);

    /** Maximum de tentatives d'un même build (D-20) : l'initiale + 2 reprises. */
    private static final int ATTEMPTS_BUILD_MAX = 3;

    /** Journal de diagnostics du moteur en cours (stderr capturé) ; remplacé à chaque
     * build — l'ancien moteur peut encore écrire dans l'ancien tampon, sans gêne. */
    private EngineLog logEngine = new EngineLog(EngineLog.DEFAULT_CAPACITY);

    /** Journal des écroulements de la coquille (exceptions non attrapées) : installé
     * avant tout le reste pour qu'un « force close » laisse une trace copiable. */
    private CrashLog logCrash;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Avant super.onCreate : le moindre plantage de l'ouverture (branchement des
        // vues, disposition) doit être écrit dans le journal avant que le système ne
        // ferme le processus — c'est ce journal que « Copier les journaux » expose.
        logCrash = CrashLog.installer(getFilesDir().toPath());
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        statusText = findViewById(R.id.engine_status);
        statusHint = findViewById(R.id.engine_status_hint);
        testButton = findViewById(R.id.action_test_engine);
        channelUrl = findViewById(R.id.install_channel_url);
        buttonManifest = findViewById(R.id.action_load_manifest);
        textComponents = findViewById(R.id.install_components);
        warningData = findViewById(R.id.install_warning);
        buttonInstaller = findViewById(R.id.action_install_engine);
        buttonCancelInstall = findViewById(R.id.action_cancel_install);
        barInstall = findViewById(R.id.install_progress);
        summaryInstall = findViewById(R.id.install_summary);
        buttonUninstall = findViewById(R.id.action_uninstall_engine);
        pathProject = findViewById(R.id.build_project_path);
        buttonImportExamples = findViewById(R.id.action_import_examples);
        buildButton = findViewById(R.id.action_build);
        synchronizeButton = findViewById(R.id.action_sync);
        cancelButton = findViewById(R.id.action_cancel_build);
        installerButton = findViewById(R.id.action_install_apk);
        buttonVerbosity = findViewById(R.id.action_log_verbosity);
        buttonLanguage = findViewById(R.id.action_log_language);
        inputTargetTasks = findViewById(R.id.build_target_tasks);
        inputParallelism = findViewById(R.id.option_parallelism);
        switchOffline = findViewById(R.id.option_offline);
        switchLowMemory = findViewById(R.id.option_low_memory);
        progress = findViewById(R.id.build_progress);
        logBuild = findViewById(R.id.build_log);
        summaryBuild = findViewById(R.id.build_summary);
        buttonCopyLogs = findViewById(R.id.action_copy_logs);
        buttonShareLogs = findViewById(R.id.action_share_logs);
        logBuild.setMovementMethod(new ScrollingMovementMethod());
        loadVerbosity();
        setUpToDateButtonVerbosity();
        loadLanguageEngine();
        setUpToDateButtonLanguage();
        loadBuildOptions();

        channelUrl.setText(getString(R.string.install_channel_default));

        testButton.setOnClickListener(view -> {
            Intent service = new Intent(this, ForgeHostService.class);
            startForegroundService(service);
        });
        buttonManifest.setOnClickListener(view -> loadManifestChannel());
        buttonInstaller.setOnClickListener(view -> installerEngine());
        buttonCancelInstall.setOnClickListener(view -> cancelInstallation());
        buttonUninstall.setOnClickListener(view -> confirmUninstall());
        buildButton.setOnClickListener(view -> launchBuild(false));
        synchronizeButton.setOnClickListener(view -> launchBuild(true));
        buttonImportExamples.setOnClickListener(view -> importExamples());
        cancelButton.setOnClickListener(view -> cancelBuild());
        installerButton.setOnClickListener(view -> installerLastApk());
        buttonCopyLogs.setOnClickListener(view -> copyLogs());
        buttonShareLogs.setOnClickListener(view -> shareLogs());
        buttonVerbosity.setOnClickListener(view -> {
            verbosity = switch (verbosity) {
                case SILENT -> Verbosity.ESSENTIAL;
                case ESSENTIAL -> Verbosity.VERBOSE;
                case VERBOSE -> Verbosity.ALL;
                case ALL -> Verbosity.SILENT;
            };
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                    .putString(KEY_VERBOSITY, verbosity.name()).apply();
            setUpToDateButtonVerbosity();
        });
        // La langue des sorties du MOTEUR (protocole 8) : un argument de la
        // requête, exactement comme la verbosité — le moteur compose dans la
        // langue choisie, la coquille AFFICHE ce qu'elle reçoit sans jamais le
        // retoucher (D-21 : c'est le moteur qui dicte ses sorties).
        buttonLanguage.setOnClickListener(view -> {
            languageEngine = EngineArguments.nextLanguage(languageEngine);
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                    .putString(KEY_LANGUAGE, languageEngine).apply();
            setUpToDateButtonLanguage();
        });

        // Constat M-1 : réparer au démarrage une installation interrompue (un moteur
        // mis à l'écart par une réinstallation tuée entre deux renommages, jamais
        // remplacé) AVANT que l'utilisateur ne touche aux boutons — l'ancien moteur
        // reprend sa place et redevient utilisable sans aucune action.
        executor.submit(() -> {
            EngineInstaller reader = new EngineInstaller(forgeHome(), null, null);
            if (reader.restoreIfInterrupted()) {
                runOnUiThread(() -> displaySummary(
                        getString(R.string.install_recovered_after_interrupt)));
            }
        });
    }

    /**
     * Paramètres d'exécution capturés sur le fil d'interface au lancement d'un
     * build (D-25) : ils partent avec la requête dans {@code BuildOptions} — c'est
     * l'équivalent des options d'une ligne de build (niveau de journal, langue
     * des sorties, tâches demandées, hors ligne, parallélisme, basse mémoire).
     * La coquille de référence les expose TOUS : c'est elle qui sert d'exemple
     * d'intégration.
     *
     * <p>La basse mémoire combine l'AUTOMATIQUE (RAM de l'appareil, historique
     * v0.2.15) et le FORÇAGE demandé : une seule valeur pilote le tas de la VM
     * ET les budgets du moteur.</p>
     */
    private record BuildParameters(EngineArguments.LigneDeBuild ligne,
                                   int parallelism, boolean offline,
                                   boolean lowMemory, String language,
                                   BuildEvent.LogEvent.LogLevel consoleLevel) {
    }

    /** Charge la langue des sorties du moteur mémorisée (défaut : le français — la langue historique, aucune sortie installée ne change). */
    private void loadLanguageEngine() {
        languageEngine = EngineArguments.parseLanguage(
                getSharedPreferences(PREFERENCES, MODE_PRIVATE)
                        .getString(KEY_LANGUAGE, EngineArguments.DEFAULT_LANGUAGE));
    }

    /** Texte du bouton de langue selon la langue courante (chaque langue se dit par son nom). */
    private void setUpToDateButtonLanguage() {
        int identifier = EngineArguments.LANGUAGE_ENGLISH.equals(languageEngine)
                ? R.string.language_english : R.string.language_french;
        buttonLanguage.setText(getString(R.string.action_log_language,
                getString(identifier)));
    }

    /** Charge la verbosité mémorisée (défaut : essentiel). */
    private void loadVerbosity() {
        String cached = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
                .getString(KEY_VERBOSITY, Verbosity.ESSENTIAL.name());
        try {
            verbosity = Verbosity.valueOf(cached);
        } catch (IllegalArgumentException unknown) {
            verbosity = Verbosity.ESSENTIAL;
        }
    }

    /** Texte du bouton de verbosité selon le niveau courant. */
    private void setUpToDateButtonVerbosity() {
        int identifier = switch (verbosity) {
            case SILENT -> R.string.verbosity_silent;
            case ESSENTIAL -> R.string.verbosity_essential;
            case VERBOSE -> R.string.verbosity_detailed;
            case ALL -> R.string.verbosity_everything;
        };
        buttonVerbosity.setText(getString(R.string.action_log_verbosity,
                getString(identifier)));
    }

    /**
     * Charge les paramètres du moteur mémorisés (D-25) : la cible, le hors ligne,
     * le parallélisme et la basse mémoire retombent sur leurs défauts — le graphe
     * complet, en ligne, deux travailleuses, l'automatique de la RAM.
     */
    private void loadBuildOptions() {
        android.content.SharedPreferences preferences =
                getSharedPreferences(PREFERENCES, MODE_PRIVATE);
        inputTargetTasks.setText(preferences.getString(KEY_TARGET_TASKS, ""));
        inputParallelism.setText(preferences.getString(KEY_PARALLELISM,
                String.valueOf(EngineArguments.DEFAULT_PARALLELISM)));
        switchOffline.setChecked(preferences.getBoolean(KEY_OFFLINE, false));
        switchLowMemory.setChecked(preferences.getBoolean(KEY_LOW_MEMORY, false));
    }

    /**
     * Mémorise les paramètres du moteur au lancement d'un build (D-25) : les
     * réglages d'un build sont ceux du suivant, comme la verbosité — l'oubli
     * d'un réglage à chaque écran se lit comme un bug du moteur.
     */
    private void saveBuildOptions() {
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                .putString(KEY_TARGET_TASKS, inputTargetTasks.getText().toString().trim())
                .putString(KEY_PARALLELISM, inputParallelism.getText().toString().trim())
                .putBoolean(KEY_OFFLINE, switchOffline.isChecked())
                .putBoolean(KEY_LOW_MEMORY, switchLowMemory.isChecked())
                .apply();
    }

    /**
     * Lit les paramètres du moteur sur l'écran — au lancement d'un build, sur le
     * FIL D'INTERFACE uniquement (un champ d'écran ne se lit pas depuis un fil
     * d'arrière-plan). La traduction des saisies est dans {@link EngineArguments}
     * ; la basse mémoire combine l'automatique (RAM de l'appareil, v0.2.15) et
     * le forçage demandé : une seule valeur pilote le tas de la VM et les
     * budgets du moteur.
     *
     * @return les paramètres à passer avec la requête de build.
     */
    private BuildParameters readBuildParameters() {
        return new BuildParameters(
                EngineArguments.parseLigne(inputTargetTasks.getText().toString()),
                EngineArguments.parseParallelism(
                        inputParallelism.getText().toString(),
                        EngineArguments.DEFAULT_PARALLELISM),
                switchOffline.isChecked(),
                memoryTotalMo() < 2500 || switchLowMemory.isChecked(),
                EngineArguments.parseLanguage(languageEngine),
                levelConsoleOf(verbosity));
    }

    /**
     * Un niveau de journal est-il affiché à la verbosité courante ? (Mode composition
     * locale uniquement : face à un moteur protocole 4, le tri est déjà fait côté
     * moteur par l'argument {@code consoleLevel}.)
     *
     * @param level le niveau de l'entrée.
     * @return {@code true} si l'entrée doit figurer au journal.
     */
    private boolean levelDisplayed(BuildEvent.LogEvent.LogLevel level) {
        return switch (verbosity) {
            case SILENT, ESSENTIAL -> level == BuildEvent.LogEvent.LogLevel.WARN
                    || level == BuildEvent.LogEvent.LogLevel.ERROR;
            case VERBOSE -> level != BuildEvent.LogEvent.LogLevel.DEBUG;
            case ALL -> true;
        };
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshState();
    }

    @Override
    protected void onDestroy() {
        // Correctif rapport appareil v0.4.12 (écroulement du fil main) : arrêter
        // le MOTEUR AVANT de fermer l'exécuteur — le lecteur d'événements du
        // client délivre tant que la session vit, et chaque BuildFinished
        // arrivant APRÈS le shutdownNow jetait RejectedExecutionException sur
        // le fil principal (« pool Terminated, 24 tâches accomplies », crash
        // dans displayEventConsoleEngine). L'arrêt du moteur coupe la SOURCE
        // des événements ; submitSafely reste le filet pour ce qui arrive
        // PENDANT la fenêtre de fermeture.
        stopEngineCurrent();
        executor.shutdownNow();
        super.onDestroy();
    }

    /**
     * Soumet au fil unique sans jamais écrouler l'activité : les événements du
     * moteur peuvent encore ARRIVER (verdict, fin de build) pendant que la
     * destruction de l'activité a déjà refermé l'exécuteur — le submit nu y
     * jetait {@link java.util.concurrent.RejectedExecutionException} sur le
     * fil principal.
     *
     * @param task la tâche à soumettre (silencieusement abandonnée si
     *             l'exécuteur est fermé : l'activité n'existe plus).
     */
    private void submitSafely(Runnable task) {
        try {
            executor.submit(task);
        } catch (java.util.concurrent.RejectedExecutionException closed) {
            // L'activité est détruite : le moteur est arrêté par onDestroy —
            // la tâche n'a plus d'écran à servir.
        }
    }

    /**
     * Le relais de PRESSION MÉMOIRE (chantier 1 de la feuille de route) :
     * l'activité est la composante VISIBLE du processus, elle seule reçoit
     * {@code onTrimMemory} d'Android. Quand le système est à court
     * ({@code TRIM_MEMORY_RUNNING_LOW} et les niveaux plus graves encore), le
     * travailleur de compilation CHAUD du moteur doit rendre SA mémoire — un
     * travailleur arrêté redémarre paresseusement à la prochaine compilation,
     * la mémoire de l'appareil ne se négocie pas.
     *
     * <p>Best effort : un moteur absent ou mort n'a rien à soulager —
     * l'exception de l'envoi s'avale. Un moteur ancien (protocole < 13)
     * couperait le canal en la recevant : la version installée du moteur et
     * celle de la coquille sont livrées ENSEMBLE (elles négocient toujours
     * une version commune), ce cas ne peut survenir que d'une installation
     * mixte — le canal coupé est alors le moindre mal, le moteur redémarre.</p>
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level != TRIM_MEMORY_RUNNING_LOW
                && level != TRIM_MEMORY_RUNNING_CRITICAL
                && level != TRIM_MEMORY_COMPLETE) {
            // UI_HIDDEN et niveaux d'arrière-plan : le travailleur a SON
            // propre arrêt d'inactivité (10 min) — pas de signal pour lui.
            return;
        }
        EngineClient engine = engineCurrent.get();
        if (engine == null) {
            engine = lastClient.get();
        }
        if (engine == null) {
            return;
        }
        try {
            engine.memoryPressure(true);
        } catch (IOException deadEngine) {
            // Moteur mort ou canal fermé : rien à soulager.
        }
    }

    /**
     * Met à jour l'écran depuis le registre d'installation et l'état du service hôte.
     */
    private void refreshState() {
        ForgeHome home = forgeHome();
        // L'installateur sert ici de lecteur d'état : aucune installation n'est tentée.
        EngineInstaller reader = new EngineInstaller(home, null, null);
        InstalledState installed = reader.currentState();

        boolean engineAvailable = installed != null;
        buildButton.setEnabled(engineAvailable);
        synchronizeButton.setEnabled(engineAvailable);
        buttonUninstall.setVisibility(engineAvailable
                ? android.view.View.VISIBLE : android.view.View.GONE);
        buttonInstaller.setText(engineAvailable
                ? getString(R.string.action_install_engine_repair)
                : getString(R.string.action_install_engine));
        if (!engineAvailable) {
            statusText.setText(R.string.status_engine_missing);
            statusHint.setText(R.string.status_engine_missing_hint);
            testButton.setEnabled(false);
            return;
        }
        statusText.setText(getString(R.string.status_engine_installed,
                installed.engineVersion()));
        String detail = ForgeHostService.hostStateDetail();
        statusHint.setText(detail.isEmpty()
                ? getString(R.string.host_notification_starting) : detail);
        testButton.setEnabled(true);
    }

    /** Racine Forge de la coquille (stockage privé). */
    private ForgeHome forgeHome() {
        return new ForgeHome(new File(getFilesDir(), "forge").toPath());
    }

    /**
     * Charge le manifeste du canal : téléchargement HTTPS, vérification de la
     * signature contre la clé épinglée, décodage, contrôle de compatibilité.
     */
    private void loadManifestChannel() {
        String url = channelUrl.getText().toString().trim();
        if (url.isEmpty()) {
            summaryInstall.setText(getString(R.string.install_manifest_error,
                    getString(R.string.install_channel_hint)));
            return;
        }
        buttonManifest.setEnabled(false);
        buttonInstaller.setEnabled(false);
        summaryInstall.setText(getString(R.string.install_fetching));
        executor.submit(() -> {
            try {
                EngineChannel.ManifestSign read = new EngineChannel(
                        ForgeKeys.MANIFEST_PUBLIC_KEY,
                        ForgeKeys.NEXT_MANIFEST_PUBLIC_KEY).download(url);
                if (read.manifest().minAppVersion() > versionCodeShell()) {
                    throw new IllegalStateException(getString(
                            R.string.install_error_shell_too_old,
                            read.manifest().minAppVersion(), versionCodeShell()));
                }
                // Porte anti-recul (constat M-2) : un manifeste signé mais ANCIEN
                // — rejoué par un miroir périmé ou un canal compromis — est refusé
                // AVANT tout téléchargement de composant.
                String refusalRollback = new EngineInstaller(forgeHome(), null, null)
                        .refusalAntiRollback(read.manifest());
                if (refusalRollback != null) {
                    throw new IllegalStateException(getString(
                            R.string.install_manifest_rollback_refused, refusalRollback));
                }
                manifestChannel = read.manifest();
                componentsChannel = read.manifest().forAbi(abiMain());
                // Quels composants sont déjà en cache ? (vérification d'intégrité
                // locale : quelques instants d'E/S, aucun réseau — c'est l'information
                // « déjà téléchargé » de la liste et le total RÉEL de la barre.)
                EngineInstaller readerCache = new EngineInstaller(forgeHome(), null, null);
                java.util.Set<String> inCache = new java.util.HashSet<>();
                for (ComponentManifest component : componentsChannel) {
                    if (readerCache.componentInCache(component)) {
                        inCache.add(component.id());
                    }
                }
                final java.util.Set<String> inCacheFinal = inCache;
                runOnUiThread(() -> {
                    displayComponentsChannel(inCacheFinal);
                    summaryInstall.setText("");
                    buttonInstaller.setEnabled(true);
                    buttonManifest.setEnabled(true);
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    summaryInstall.setText(getString(R.string.install_manifest_error,
                            messageOf(failure)));
                    buttonManifest.setEnabled(true);
                });
            }
        });
    }

    /**
     * Affiche la liste des composants applicables avec tailles et total, en signalant
     * ceux que le cache local dispensera de télécharger (économie de données).
     *
     * @param enCache identifiants des composants déjà présents dans le cache local.
     */
    private void displayComponentsChannel(java.util.Set<String> inCache) {
        List<ComponentManifest> components = componentsChannel;
        EngineManifest manifest = manifestChannel;
        if (components == null || manifest == null) {
            return;
        }
        long total = components.stream().mapToLong(ComponentManifest::size).sum();
        StringBuilder list = new StringBuilder(getString(
                R.string.install_components_header, manifest.engineVersion(),
                components.size(), sizeReadable(total)));
        for (ComponentManifest component : components) {
            if (inCache != null && inCache.contains(component.id())) {
                list.append('\n').append(getString(
                        R.string.install_component_line_cached,
                        component.id(), component.version()));
            } else {
                list.append('\n').append(getString(R.string.install_component_line,
                        component.id(), component.version(),
                        sizeReadable(component.size())));
            }
        }
        if (inCache != null && !inCache.isEmpty()) {
            long saved = components.stream()
                    .filter(component -> inCache.contains(component.id()))
                    .mapToLong(ComponentManifest::size).sum();
            list.append('\n').append(getString(R.string.install_components_savings,
                    sizeReadable(total - saved), sizeReadable(saved)));
        }
        textComponents.setText(list.toString());
        warningData.setVisibility(android.view.View.VISIBLE);
    }

    /**
     * Télécharge et installe (ou met à jour, ou répare) le moteur du canal chargé.
     */
    private void installerEngine() {
        EngineManifest manifest = manifestChannel;
        List<ComponentManifest> components = componentsChannel;
        if (manifest == null || components == null || components.isEmpty()) {
            summaryInstall.setText(getString(R.string.install_error_no_manifest));
            return;
        }
        if (cancelButton.isEnabled()) {
            summaryInstall.setText(getString(R.string.install_error_build_running));
            return;
        }
        tokenInstallation = new CancellationToken();
        CancellationToken token = tokenInstallation;
        buttonInstaller.setEnabled(false);
        buttonManifest.setEnabled(false);
        buttonUninstall.setEnabled(false);
        buttonCancelInstall.setEnabled(true);
        // Barre de progression sur le volume RÉELLEMENT téléchargé : les composants
        // servis par le cache local ne traversent pas le réseau (l'installateur
        // re-vérifie l'état du cache à l'instant de l'installation).
        EngineInstaller readerCache = new EngineInstaller(forgeHome(), null, null);
        long atDownload = components.stream()
                .filter(component -> !readerCache.componentInCache(component))
                .mapToLong(ComponentManifest::size).sum();
        barInstall.setMax((int) Math.min(Integer.MAX_VALUE,
                Math.max(1, atDownload)));
        barInstall.setProgress(0);
        summaryInstall.setText(getString(R.string.install_download_started));

        ForgeHome home = forgeHome();
        // Le même jeu de composants en cache sert à la barre ET au total annoncé par
        // la source de progression : seuls les composants à télécharger comptent.
        java.util.Set<String> inCache = new java.util.HashSet<>();
        for (ComponentManifest component : components) {
            if (readerCache.componentInCache(component)) {
                inCache.add(component.id());
            }
        }
        ProgressiveSource source = new ProgressiveSource(
                new ComponentSource.Network(home.downloads()), components, inCache,
                (received, total) -> runOnUiThread(() -> {
                    barInstall.setProgress((int) Math.min(Integer.MAX_VALUE, received));
                    summaryInstall.setText(getString(R.string.install_progress_line,
                            sizeReadable(received), sizeReadable(total)));
                }));
        executor.submit(() -> {
            try {
                EngineInstaller installer = new EngineInstaller(home, source,
                        new ArchiveExtractor());
                EngineInstaller.ResultInstallation result = installer.install(
                        manifest, abiMain(), null, token);
                runOnUiThread(() -> {
                    if (result.bytesAvoided() > 0) {
                        summaryInstall.setText(getString(
                                R.string.install_finished_savings,
                                result.state().engineVersion(),
                                sizeReadable(result.bytesAvoided()),
                                result.componentsReused().size()));
                    } else {
                        summaryInstall.setText(getString(R.string.install_finished,
                                result.state().engineVersion()));
                    }
                    resetButtonsInstall();
                    refreshState();
                });
            } catch (InstallCancelledException cancellation) {
                runOnUiThread(() -> {
                    summaryInstall.setText(getString(R.string.install_cancelled));
                    resetButtonsInstall();
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    summaryInstall.setText(getString(R.string.install_engine_error,
                            messageOf(failure)));
                    resetButtonsInstall();
                });
            }
        });
    }

    /**
     * Annule l'installation en cours (le partiel est conservé pour reprise).
     */
    private void cancelInstallation() {
        CancellationToken token = tokenInstallation;
        if (token != null) {
            token.cancel();
        }
    }

    /**
     * Rétablit les boutons après une installation (réussie, annulée ou échouée).
     */
    private void resetButtonsInstall() {
        buttonCancelInstall.setEnabled(false);
        buttonManifest.setEnabled(true);
        buttonInstaller.setEnabled(manifestChannel != null);
        buttonUninstall.setEnabled(true);
        tokenInstallation = null;
    }

    /**
     * Demande confirmation puis désinstalle le moteur.
     */
    private void confirmUninstall() {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.uninstall_confirm_title))
                .setMessage(getString(R.string.uninstall_confirm_message))
                .setPositiveButton(getString(R.string.uninstall_confirm_ok),
                        (dialog, lequel) -> uninstallEngine())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /**
     * Désinstalle le moteur installé (répertoire, état, téléchargements partiels).
     */
    private void uninstallEngine() {
        if (cancelButton.isEnabled()) {
            summaryInstall.setText(getString(R.string.install_error_build_running));
            return;
        }
        buttonUninstall.setEnabled(false);
        executor.submit(() -> {
            try {
                new EngineInstaller(forgeHome(), null, null).uninstall();
                runOnUiThread(() -> {
                    summaryInstall.setText(getString(R.string.uninstall_done));
                    manifestChannel = null;
                    componentsChannel = null;
                    textComponents.setText("");
                    warningData.setVisibility(android.view.View.GONE);
                    resetButtonsInstall();
                    refreshState();
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    summaryInstall.setText(getString(R.string.uninstall_error,
                            messageOf(failure)));
                    buttonUninstall.setEnabled(true);
                });
            }
        });
    }

    /**
     * Taille lisible en français (Ko / Mo / Gio arrondi honnêtement).
     */
    static String sizeReadable(long bytes) {
        if (bytes >= 1024 * 1024) {
            return String.format(Locale.FRENCH, "%.1f Mo", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024) {
            return String.format(Locale.FRENCH, "%.1f Ko", bytes / 1024.0);
        }
        return bytes + " o";
    }

    /**
     * Message d'une exception sans le nom de classe quand il est inutile.
     */
    private static String messageOf(Exception failure) {
        return failure.getMessage() == null
                ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    /**
     * Version de la coquille comparée au minAppVersion du manifeste.
     */
    private int versionCodeShell() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception absent) {
            return 1;
        }
    }

    /**
     * Importe les projets d'exemple embarqués dans l'APK (assets) vers le stockage
     * privé, puis préremplit le chemin avec l'exemple Java — premier build sans
     * aucune permission de stockage.
     */
    private void importExamples() {
        buttonImportExamples.setEnabled(false);
        displaySummary(getString(R.string.import_running));
        executor.submit(() -> {
            try {
                Path projects = java.nio.file.Paths.get(getFilesDir().getAbsolutePath(),
                        "projets");
                Files.createDirectories(projects);
                List<String> imported = new ArrayList<>();
                String[] names = getAssets().list("examples");
                for (String name : names == null ? new String[0] : names) {
                    if (!name.endsWith(".zip")) {
                        continue;
                    }
                    Path temporary = Files.createTempFile("forge-exemple-", ".zip");
                    try (var entered = getAssets().open("examples/" + name);
                         var exited = Files.newOutputStream(temporary)) {
                        // Copie manuelle : transferTo exige l'API 33, la coquille
                        // promet minSdk 28 (plantage à l'import sinon).
                        byte[] buffer = new byte[8192];
                        int read;
                        while ((read = entered.read(buffer)) >= 0) {
                            exited.write(buffer, 0, read);
                        }
                    }
                    String nameProject = name.substring(0, name.length() - ".zip".length());
                    Path destination = projects.resolve(nameProject);
                    // Réimport propre : l'ancien exemplaire (sorties de build incluses)
                    // est supprimé — les fichiers du projet restent écrasables.
                    jo.forge.setup.util.Files2.removeRecursivement(destination);
                    new ArchiveExtractor().extract(temporary, destination);
                    Files.deleteIfExists(temporary);
                    imported.add(nameProject);
                }
                if (imported.isEmpty()) {
                    throw new IllegalStateException(
                            "aucun exemple embarqué dans l'APK");
                }
                List<String> list = List.copyOf(imported);
                runOnUiThread(() -> {
                    pathProject.setText(java.nio.file.Paths.get(
                            getFilesDir().getAbsolutePath(),
                            "projets", "multi-modules-java").toString());
                    displaySummary(getString(R.string.import_done,
                            String.join(", ", list)));
                    buttonImportExamples.setEnabled(true);
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    displaySummary(getString(R.string.import_error, messageOf(failure)));
                    buttonImportExamples.setEnabled(true);
                });
            }
        });
    }

    /**
     * Lance le build (ou le sync : résolution des dépendances seule, protocole 2) du
     * projet indiqué dans le moteur installé (processus séparé) et affiche le flux
     * d'événements au fil de l'eau. Le moteur du build précédent est arrêté d'abord :
     * un moteur oisif par build finirait par épuiser la mémoire de l'appareil et
     * attirer le tueur de processus au pire moment. Un moteur trop ancien refuse le
     * sync proprement — le message l'explique, le canal reste utilisable.
     */
    private void launchBuild(boolean sync) {
        String path = pathProject.getText().toString().trim();
        if (path.isEmpty()) {
            displaySummary(getString(R.string.build_error_no_path));
            return;
        }
        EngineInstaller reader = new EngineInstaller(forgeHome(), null, null);
        InstalledState installed = reader.currentState();
        if (installed == null) {
            displaySummary(getString(R.string.status_engine_missing));
            return;
        }
        buildButton.setEnabled(false);
        synchronizeButton.setEnabled(false);
        cancelButton.setEnabled(true);
        installerButton.setEnabled(false);
        logBuild.setText("");
        // R7 : le tampon écran et l'attente suivent l'éffacement affiché.
        linesLog.clear();
        synchronized (linesInWait) {
            linesInWait.clear();
        }
        downloadCurrent = "";
        progress.setIndeterminate(true);
        displaySummary(getString(R.string.build_starting));
        attemptsBuild.set(1); // Tentative initiale (les reprises D-20 suivent).
        // D-25 : les paramètres du moteur se lisent sur le FIL D'INTERFACE au
        // lancement, puis se CAPTURENT une fois pour tout le build — la reprise
        // D-20 rejouera exactement ceux-là : l'écran peut être touché pendant le
        // build, le build repris ne change pas de cours.
        parametersBuild = readBuildParameters();
        saveBuildOptions();
        executor.submit(() -> launchEngineAndBuild(path, sync, parametersBuild));
    }

    /**
     * Lance le moteur puis lui soumet le build — le cœur PARTAGÉ par le premier
     * passage et les REPRISES automatiques (décision D-20) : le tueur de processus
     * d'Android 12+ (D-02) peut faucher le moteur au milieu d'un build ; depuis la
     * v0.2.23 la coquille relance ELLE-MÊME le moteur et le build, sans rien
     * demander à l'utilisateur — les caches du moteur (résolution, seaux de dex,
     * empreintes de tâches — décisions D-16/D-18) font que chaque tentative part de
     * plus près du but et le build converge.
     *
     * @param path       chemin du projet à construire.
     * @param sync       true pour un sync (résolution seule), false pour un build.
     * @param parameters paramètres capturés au lancement (reprises : rejoués tels
     *                   quels — jamais relus d'un écran touché depuis, D-25).
     */
    private void launchEngineAndBuild(String path, boolean sync,
                                       BuildParameters parameters) {
        java.util.Objects.requireNonNull(parameters,
                "les paramètres d'un build sont capturés avant son lancement");
        Consumer<BuildEvent> events = event ->
                runOnUiThread(() -> displayEvent(event));
        try {
            // L'état d'installation est RELU à chaque tentative : une reprise peut
            // suivre une réparation ou un changement de canal entre-temps.
            EngineInstaller reader = new EngineInstaller(forgeHome(), null, null);
            InstalledState installed = reader.currentState();
            if (installed == null) {
                throw new IllegalStateException(getString(R.string.status_engine_missing));
            }
            stopEngineCurrent();
            long generation = generationEngine.get();
            EngineLog log = new EngineLog(EngineLog.DEFAULT_CAPACITY);
            logEngine = log;
            EngineClient engine = EngineSession.launchInstalled(
                    new DeviceVmLauncher(), forgeHome(), installed, versionShell(),
                    events,
                    // Mort du moteur sur son PROPRE fil : le sondage du code de sortie
                    // peut durer 2,5 s — sur la file mono-fil de la coquille, il
                    // retardait l'arrêt du moteur (l'arrêt est mis en file APRÈS la
                    // fin du build, donc APRÈS ce sondage) et le diagnostic lisait
                    // « processus encore vivant » d'un moteur jamais prié de partir.
                    () -> new Thread(() -> publishDiedEngine(generation),
                            "forge-mort-moteur").start(),
                    // v0.2.15 : mode basse mémoire (tas moteur 256 Mo au lieu de
                    // 1024) sur les appareils modestes — le tas par défaut a monté
                    // pour le dexage d'une fermeture Compose (~60 Mo de classes en
                    // processus par d8), il ne faut pas l'imposer à 2 Go de RAM.
                    // Le forçage demandé (D-25) s'y AJOUTE : une seule valeur pilote
                    // le tas de la VM et les budgets du moteur.
                    parameters.lowMemory(), log::add);
            engineCurrent.set(engine);
            lastClient.set(engine);
            consoleOfEngine = engine.protocolVersion() >= 4;
            String buildId = (sync ? "sync-" : "app-") + System.currentTimeMillis();
            lastBuildId = buildId;
            // D-21/D-25 : TOUT est un argument de la requête — le niveau de console
            // (l'équivalent des -q/-i/-d de Gradle), la LANGUE des sorties
            // (protocole 8 : le moteur compose en français ou en anglais, la
            // coquille affiche ce qu'elle reçoit), les tâches demandées (les
            // arguments de gradlew), le hors ligne, le parallélisme, la basse
            // mémoire. Le moteur applique, trie, compose et traduit : la
            // coquille, elle, affiche ce qu'elle reçoit — jamais elle ne
            // retouche les sorties.
            BuildRequest request = new BuildRequest(buildId, path,
                    new BuildOptions(parameters.parallelism(), parameters.lowMemory(),
                            parameters.offline(), false, memoryTotalMo(),
                            abiMain(), parameters.consoleLevel(),
                            parameters.ligne().tasks(), parameters.language(),
                            false, true,
                            parameters.ligne().rerunTasks(),
                            parameters.ligne().continueOnFailure(),
                            parameters.ligne().dryRun(),
                            parameters.ligne().excluded(),
                            parameters.ligne().testFilter(),
                            parameters.ligne().consoleMode(),
                            parameters.ligne().profile()));
            BuildStarted started = sync
                    ? engine.sync(request).get()
                    : engine.startBuild(request).get();
            buildPath = path;
            buildSync = sync;
            buildInProgress = true; // D-20 : la mort du moteur est désormais REPRISE.
            runOnUiThread(() -> displaySummary(sync
                    ? getString(R.string.sync_started, started.buildId())
                    : getString(R.string.build_started, started.buildId())));
        } catch (Exception failure) {
            buildInProgress = false;
            runOnUiThread(() -> {
                displaySummary(getString(sync ? R.string.sync_error : R.string.build_error,
                        failure.getMessage() == null
                                ? failure.getClass().getSimpleName()
                                : failure.getMessage()));
                resetButtons();
            });
        }
    }

    /**
     * Arrête proprement le moteur du build en cours (accusé puis mort naturelle) ; le
     * détruit en secours s'il n'accuse pas. La génération est avancée : la mort qui
     * suit est attendue, elle ne doit pas alarmer l'écran.
     */
    private void stopEngineCurrent() {
        EngineClient engine = engineCurrent.getAndSet(null);
        if (engine == null) {
            return;
        }
        generationEngine.incrementAndGet();
        try {
            engine.shutdown().get(3, TimeUnit.SECONDS);
        } catch (Exception injoignable) {
            engine.kill();
        }
    }

    /**
     * Mort du moteur : publie le code de sortie et la queue de son journal stderr
     * dans le journal affiché — c'est l'unique trace d'un écroulement (mémoire
     * saturée, signal du noyau, exception non attrapée). Silencieux si la mort est
     * attendue (moteur remplacé ou arrêté après la fin du build).
     *
     * @param generation génération du moteur mort (comparée à la courante).
     */
    private void publishDiedEngine(long generation) {
        if (generationEngine.get() != generation) {
            return; // Mort attendue : moteur déjà arrêté ou remplacé.
        }
        EngineClient engine = lastClient.get();
        Integer code = null;
        if (engine != null) {
            // La sentinelle peut publier le code quelques instants après l'EOF.
            long end = System.currentTimeMillis() + 2500;
            while (System.currentTimeMillis() < end) {
                code = engine.codeExited();
                if (code != null) {
                    break;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interruption) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        Integer codeFinal = code;
        List<String> queue = logEngine.last(40);
        // D-20 — reprise automatique : un moteur fauché AU MILIEU d'un build est
        // relancé et le build re-soumis (constat appareil v0.2.22 : « le moteur a
        // été tué, j'ai relancé, réussi » — la coquille fait désormais la relance
        // elle-même). Les tentatives sont bornées ; au-delà, l'échec est affiché
        // comme avant. Un build terminé ou annulé n'est jamais repris.
        int attempt = 0;
        boolean resume = false;
        if (buildInProgress) {
            attempt = attemptsBuild.incrementAndGet();
            resume = attempt <= ATTEMPTS_BUILD_MAX;
        }
        String pathResume = buildPath;
        boolean syncResume = buildSync;
        int attemptFinal = attempt;
        final boolean resumeAuto = resume;
        runOnUiThread(() -> {
            displaySummary(getString(R.string.host_engine_dead));
            addLine(codeFinal == null
                    // Canal fermé mais processus vivant : le dire tel quel, sans
                    // inventer un code ni prétendre que le moteur s'est arrêté.
                    ? getString(R.string.logs_engine_channel_closed)
                    : getString(R.string.logs_engine_exit_line,
                            DiagnosticReport.describeCodeExited(codeFinal)));
            if (!queue.isEmpty()) {
                addLine(getString(R.string.logs_engine_stderr_tail_header));
                queue.forEach(this::addLine);
            }
            if (resumeAuto) {
                String resumeLine = getString(R.string.build_auto_resume,
                        attemptFinal, ATTEMPTS_BUILD_MAX);
                addLine(resumeLine);
                displaySummary(resumeLine);
                progress.setIndeterminate(true);
                // Les paramètres capturés au lancement sont rejoués TELS QUELS : le
                // build repris est LE MÊME build (D-20), l'écran ne s'y immisce
                // pas (D-25).
                executor.submit(() -> launchEngineAndBuild(pathResume, syncResume,
                        parametersBuild));
            } else {
                resetButtons();
            }
        });
    }

    /**
     * Annule le build en cours.
     */
    private void cancelBuild() {
        buildInProgress = false; // D-20 : un build ANNULÉ ne se reprend jamais seul.
        EngineClient engine = engineCurrent.get();
        if (engine != null) {
            executor.submit(() -> {
                try {
                    engine.cancel(engineCurrentBuildId());
                } catch (Exception ignored) {
                    // Le moteur est peut-être déjà arrêté : rien à annuler.
                }
            });
        }
    }

    /**
     * Installe le dernier APK produit par un build réussi — par le PLAN
     * d'installation (chantier 9, étape 1) : à jour → rien à faire ; dex seuls
     * changés → l'ÉCHANGE À CHAUD d'abord (chantier 9, étape 2 : le
     * changement vit dans l'application lancée, sans rien réinstaller), puis
     * la voie rapide en repli (réinstallation silencieuse quand le système
     * l'accorde) ; changement structurel → réinstallation complète.
     */
    private void installerLastApk() {
        Path apk = lastApkBuilt();
        if (apk == null) {
            displaySummary(getString(R.string.install_error_no_apk));
            return;
        }
        executor.submit(() -> {
            // Le plan : l'instantané d'index de la dernière installation
            // contre l'index du build courant (voisins de l'APK).
            Path indexInstalled = apk.resolveSibling("installed.apk.index");
            Path indexCurrent = apk.resolveSibling("unsigned.apk.index");
            InstallPlan.Plan plan = InstallPlan.of(indexInstalled, indexCurrent);
            if (plan.kind() == InstallPlan.Kind.UP_TO_DATE) {
                runOnUiThread(() -> displaySummary(getString(
                        R.string.install_up_to_date)));
                return;
            }
            boolean fast = plan.kind() == InstallPlan.Kind.DEX_ONLY;
            // Chantier 9, étape 2 (D-40) : l'échange à chaud AVANT toute
            // réinstallation — quand l'application lancée accepte le lot,
            // le changement y vit déjà (sémantique Apply Changes : l'APK
            // installé ne bouge pas, l'instantané non plus — le prochain
            // plan le redira honnêtement). Tout autre verdict retombe sur
            // la réinstallation : l'échange est une optimisation, jamais
            // une obligation.
            if (fast) {
                jo.forge.client.swap.HotSwapClient.Result swap =
                        HotSwap.essayer(apk, plan.changedDex());
                if (swap.outcome()
                        == jo.forge.client.swap.HotSwapClient.Outcome.APPLIED) {
                    runOnUiThread(() -> displaySummary(getString(
                            R.string.install_hot_swap_applied,
                            swap.redefined())));
                    return;
                }
                if (swap.outcome()
                        != jo.forge.client.swap.HotSwapClient.Outcome.NOT_RUNNING) {
                    runOnUiThread(() -> displaySummary(getString(
                            R.string.install_hot_swap_refused,
                            swap.message())));
                }
            }
            try {
                ApkInstaller.installer(this, apk, (success, message) -> {
                    if (success) {
                        // L'instantané se pose : la prochaine comparaison part
                        // de l'APK RÉELLEMENT installé (jamais d'index qui
                        // mentirait sur une installation échouée).
                        executor.submit(() -> {
                            try {
                                java.nio.file.Files.copy(indexCurrent,
                                        indexInstalled,
                                        java.nio.file.StandardCopyOption
                                                .REPLACE_EXISTING);
                                runOnUiThread(() -> displaySummary(getString(
                                        R.string.install_done, message)));
                            } catch (Exception unwritable) {
                                runOnUiThread(() -> displaySummary(getString(
                                        R.string.install_done, message)));
                                // L'instantané manquant ne ment pas : la
                                // prochaine installation sera complète.
                            }
                        });
                    } else {
                        runOnUiThread(() -> displaySummary(getString(
                                R.string.install_failed, message)));
                    }
                });
                runOnUiThread(() -> displaySummary(getString(
                        fast ? R.string.install_started_fast
                             : R.string.install_started,
                        apk.getFileName())));
            } catch (Exception failure) {
                runOnUiThread(() -> displaySummary(getString(R.string.install_error,
                        failure.getMessage() == null
                                ? failure.getClass().getSimpleName()
                                : failure.getMessage())));
            }
        });
    }

    /**
     * Affiche un événement de build dans le journal. Depuis le protocole 4 (D-21),
     * DEUX consoles existent selon le moteur négocié :
     *
     * <ul>
     *   <li>moteur moderne : la coquille n'AFFICHE plus que les lignes de journal
     *       reçues — lignes de tâches, verdict, diagnostics, tout est composé et trié
     *       par le MOTEUR (l'argument {@code consoleLevel}, comme les -q/-i/-d de
     *       Gradle) ; les événements structurés ne servent plus qu'à la barre, à la
     *       ligne vivante et aux boutons ;</li>
     *   <li>moteur plus ancien : la composition locale d'avant (une ligne par tâche
     *       avec son issue, verdict décompté) — le même écran, la même coquille, sans
     *       jamais rien doubler.</li>
     * </ul>
     */
    private void displayEvent(BuildEvent event) {
        if (consoleOfEngine) {
            displayEventConsoleEngine(event);
            return;
        }
        if (event instanceof BuildEvent.LogEvent log) {
            if (levelDisplayed(log.level())) {
                addLine(log.message());
            }
        } else if (event instanceof BuildEvent.DiagnosticEvent diagnostic) {
            addLine(getString(R.string.build_diagnostic_line,
                    diagnostic.file().isEmpty() ? "?" : diagnostic.file(),
                    diagnostic.line(), diagnostic.message()));
        } else if (event instanceof BuildEvent.TaskStateEvent task) {
            displayTask(task);
        } else if (event instanceof BuildEvent.DownloadEvent download) {
            displayDownload(download);
        } else if (event instanceof BuildEvent.HeartbeatEvent heartbeat) {
            displayHeartbeat(heartbeat);
        } else if (event instanceof BuildEvent.ProgressEvent progress) {
            this.progress.setIndeterminate(false);
            this.progress.setMax(Math.max(1, progress.tasksTotal()));
            this.progress.setProgress(Math.min(progress.tasksDone(),
                    progress.tasksTotal()));
        } else if (event instanceof BuildEvent.BuildFinished end) {
            displayEndLegacy(end);
        }
    }

    /**
     * Affichage face à un moteur qui compose sa console (protocole 4) : chaque ligne
     * du journal arrive DÉJÀ rédigée par le moteur (lignes de tâches à l'issue,
     * diagnostics, téléchargements finis, verdict final) et DÉJÀ triée (le niveau de
     * console est un argument du moteur) — la coquille représente, elle ne rédige
     * plus. Les événements structurés gardent leurs rôles : barre de progression,
     * ligne vivante du résumé, verdict pour les boutons.
     */
    private void displayEventConsoleEngine(BuildEvent event) {
        if (event instanceof BuildEvent.LogEvent log) {
            addLine(log.message());
        } else if (event instanceof BuildEvent.ProgressEvent progress) {
            this.progress.setIndeterminate(false);
            this.progress.setMax(Math.max(1, progress.tasksTotal()));
            this.progress.setProgress(Math.min(progress.tasksDone(),
                    progress.tasksTotal()));
        } else if (event instanceof BuildEvent.HeartbeatEvent heartbeat) {
            displayHeartbeat(heartbeat);
        } else if (event instanceof BuildEvent.DownloadEvent download) {
            displayDownloadSummary(download);
        } else if (event instanceof BuildEvent.BuildFinished end) {
            // La ligne de verdict est déjà arrivée par le journal (composée par le
            // moteur) : ici, seuls l'état des boutons et le résumé changent.
            buildInProgress = false; // D-20 : verdict rendu — plus aucune reprise.
            progress.setIndeterminate(false);
            displaySummary(end.message());
            resetButtons();
            installerButton.setEnabled(end.success() && lastApkBuilt() != null);
            submitSafely(this::stopEngineCurrent);
        }
        // TaskStateEvent et DiagnosticEvent : rien à afficher — le moteur a déjà
        // composé leurs lignes ; la structure reste pour l'éditeur (saut à l'erreur).
    }

    /**
     * Verdict en mode composition locale (moteur plus ancien) : le journal doit se
     * terminer par son PROPRE verdict — le rapport appareil du 2026-11-20 a lu
     * « build jamais terminé » sur un build pourtant réussi (le journal s'arrêtait
     * à la dernière tâche, le verdict ne vivait que dans le résumé, effacé par la
     * réimportation des exemples).
     */
    private void displayEndLegacy(BuildEvent.BuildFinished end) {
        buildInProgress = false; // D-20 : verdict rendu — plus aucune reprise.
        progress.setIndeterminate(false);
        String verdict = end.success()
                ? getString(R.string.build_finished_ok,
                        Math.max(1, end.durationMs() / 1000))
                : getString(R.string.build_finished_ko,
                        end.failedTask() == null ? "?" : end.failedTask(),
                        end.message());
        addLine(verdict);
        addLine(end.message());
        displaySummary(verdict + " — " + end.message());
        resetButtons();
        installerButton.setEnabled(end.success() && lastApkBuilt() != null);
        submitSafely(this::stopEngineCurrent);
    }

    /**
     * La verbosité de la coquille, traduite en argument de console du moteur (D-21) :
     * essentiel → console de build classique (lignes de tâches et verdict), détaillé
     * → + informations et téléchargements, tout → + débogage. C'est l'équivalent des
     * choix -q/-i/-d de Gradle : le MOTEUR trie à l'émission, la coquille demande.
     *
     * @param verbosity la verbosité mémorisée.
     * @return le niveau de console à passer à la requête de build.
     */
    private static BuildEvent.LogEvent.LogLevel levelConsoleOf(Verbosity verbosity) {
        return switch (verbosity) {
            case SILENT -> BuildEvent.LogEvent.LogLevel.WARN;
            case ESSENTIAL -> BuildEvent.LogEvent.LogLevel.LIFECYCLE;
            case VERBOSE -> BuildEvent.LogEvent.LogLevel.INFO;
            case ALL -> BuildEvent.LogEvent.LogLevel.DEBUG;
        };
    }

    /**
     * Ligne d'une tâche, à la manière des consoles de build classiques : une ligne
     * par tâche à son issue (rien au démarrage, rien pour une tâche exécutée —
     * l'absence de badge VEUT dire « travail fait »).
     */
    private void displayTask(BuildEvent.TaskStateEvent task) {
        String badge = badgeState(task.state());
        if (task.state() == BuildEvent.TaskState.STARTED) {
            return; // Comme les consoles classiques : rien au démarrage.
        }
        addLine(getString(R.string.build_task_line, task.taskName(),
                badge.isEmpty() ? "" : " " + badge));
    }

    /**
     * Pulsation d'une tâche longue (protocole 3) : la ligne vivante du résumé dit
     * QUELLE tâche tourne, depuis combien de temps et où elle en est (« app:dex —
     * dexage : 12/41 — 1 min 30 s ») — le constat du rapport du 2026-11-21 (des
     * minutes de silence pendant le dexage lues comme un plantage) est refermé. Le
     * journal, lui, reste calme : la pulsation vit dans le résumé.
     */
    private void displayHeartbeat(BuildEvent.HeartbeatEvent heartbeat) {
        long seconds = Math.max(1, heartbeat.elapsedMs() / 1000);
        String duration = seconds < 60
                ? getString(R.string.elapsed_seconds, seconds)
                : getString(R.string.elapsed_minutes, seconds / 60, seconds % 60);
        if (heartbeat.message().isEmpty()) {
            displaySummary(getString(R.string.heartbeat_line,
                    heartbeat.taskName(), duration));
        } else {
            displaySummary(getString(R.string.heartbeat_line_with_progress,
                    heartbeat.taskName(), heartbeat.message(), duration));
        }
    }

    /**
     * Un téléchargement (mode composition locale) : la ligne vivante du résumé suit
     * le fichier en cours (nom, octets reçus sur total), et le journal (niveau
     * détaillé) garde une ligne par fichier terminé — le silence réseau long
     * n'existe plus.
     */
    private void displayDownload(BuildEvent.DownloadEvent download) {
        if (download.done()) {
            if (verbosity != Verbosity.ESSENTIAL) {
                addLine(getString(R.string.download_finished_line,
                        download.resource(), sizeReadable(
                        download.bytesDownloaded())));
            }
            displaySummary(getString(R.string.build_in_progress));
            return;
        }
        displayDownloadSummary(download);
    }

    /**
     * Un téléchargement, côté résumé seul : la ligne vivante suit le fichier en
     * cours (nom, octets reçus sur total). Utilisé seul face à un moteur protocole 4
     * — la ligne de journal du fichier terminé est composée par le moteur.
     */
    private void displayDownloadSummary(BuildEvent.DownloadEvent download) {
        if (download.done()) {
            displaySummary(getString(R.string.build_in_progress));
            return;
        }
        if (!download.resource().isEmpty()) {
            downloadCurrent = download.resource();
        }
        if (downloadCurrent.isEmpty()) {
            return;
        }
        if (download.bytesTotal() >= 0) {
            displaySummary(getString(R.string.download_progress_line,
                    downloadCurrent,
                    sizeReadable(download.bytesDownloaded()),
                    sizeReadable(download.bytesTotal())));
        } else {
            displaySummary(getString(R.string.download_progress_line_unknown,
                    downloadCurrent,
                    sizeReadable(download.bytesDownloaded())));
        }
    }

    /**
     * Badge d'issue d'une tâche (vide pour une tâche exécutée — comme les consoles
     * classiques, l'absence de badge est l'information).
     */
    private String badgeState(BuildEvent.TaskState state) {
        return switch (state) {
            case STARTED, SUCCEEDED -> "";
            case FAILED -> getString(R.string.task_state_failed);
            case SKIPPED -> getString(R.string.task_state_skipped);
            case UP_TO_DATE -> getString(R.string.task_state_up_to_date);
            case FROM_CACHE -> getString(R.string.task_state_from_cache);
            case NO_SOURCE -> getString(R.string.task_state_no_source);
        };
    }

    /**
     * Copie le rapport de diagnostic complet (contexte, journal de build, journal du
     * moteur, dernière trace) dans le presse-papiers.
     */
    private void copyLogs() {
        buttonCopyLogs.setEnabled(false);
        executor.submit(() -> {
            String report = composerReport();
            runOnUiThread(() -> {
                ClipboardManager clipboardPapers = getSystemService(ClipboardManager.class);
                if (clipboardPapers != null) {
                    clipboardPapers.setPrimaryClip(ClipData.newPlainText(
                            getString(R.string.logs_clip_label), report));
                }
                Toast.makeText(this, getString(R.string.logs_copied, report.length()),
                        Toast.LENGTH_SHORT).show();
                buttonCopyLogs.setEnabled(true);
            });
        });
    }

    /**
     * Partage le même rapport par une application au choix (courriel, dépôt de notes,
     * messagerie) — le chemin le plus court pour sortir un journal de l'appareil.
     */
    private void shareLogs() {
        executor.submit(() -> {
            String report = composerReport();
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, report);
                send.putExtra(Intent.EXTRA_TITLE, getString(R.string.logs_share_title));
                startActivity(Intent.createChooser(send,
                        getString(R.string.logs_share_title)));
            });
        });
    }

    /**
     * Assemble le rapport : contexte de l'appareil et des versions, journal de build
     * affiché, journal stderr du moteur capturé, dernière trace JSON du projet.
     */
    private String composerReport() {
        EngineInstaller reader = new EngineInstaller(forgeHome(), null, null);
        InstalledState installed = reader.currentState();
        EngineClient engine = lastClient.get();
        DiagnosticReport.Context context = new DiagnosticReport.Context(
                versionShell(), versionCodeShell(),
                installed == null ? "non installé" : installed.engineVersion(),
                engine == null ? null : engine.codeExited(),
                "Android " + Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
                abiMain(), memoryTotalMo(), Build.MODEL,
                pathProject.getText().toString().trim(),
                summaryBuild.getText().toString());
        List<String> linesBuild = linesOf(logBuild.getText().toString());
        return DiagnosticReport.composer(context, linesBuild,
                logEngine.copy(),
                linesOf(logCrash.copy()),
                lastTrace());
    }

    /**
     * Découpe un texte en lignes sans {@code String.lines()} (API 33+) ni
     * {@code Stream.toList()} (API 34) : la coquille promet minSdk 28, et le
     * rapport de diagnostic doit se composer sur tout appareil compatible.
     *
     * @param texte le texte à découper (fins de ligne CR et CRLF normalisées).
     * @return les lignes, éventuellement vide (jamais null).
     */
    private static List<String> linesOf(String text) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.isEmpty()) {
            return new ArrayList<>();
        }
        return new ArrayList<>(Arrays.asList(normalized.split("\n")));
    }

    /**
     * Dernière trace JSON écrite par le moteur sous {@code <projet>/.forge/traces},
     * la plus récente par date de modification (null si aucune).
     */
    private DiagnosticReport.TraceLast lastTrace() {
        String path = pathProject.getText().toString().trim();
        if (path.isEmpty()) {
            return null;
        }
        Path traces = java.nio.file.Paths.get(path, ".forge", "traces");
        if (!Files.isDirectory(traces)) {
            return null;
        }
        try (var walk = Files.walk(traces, 1)) {
            Path last = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .max(Comparator.comparingLong(p -> p.toFile().lastModified()))
                    .orElse(null);
            if (last == null) {
                return null;
            }
            return new DiagnosticReport.TraceLast(
                    last.getFileName().toString(),
                    new String(Files.readAllBytes(last),
                            java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception failure) {
            return null;
        }
    }

    /**
     * Ajoute une ligne au journal écran — en ATTENTE : les lignes se
     * regroupent, un seul rendu au plus toutes les
     * {@link #LOG_TIMEOUT_MS} millisecondes (R7, constat L-9 : la remise
     * en page ligne à ligne d'un gros build à un niveau bavard coûtait
     * toujours plus cher, sans plafond).
     */
    private void addLine(String line) {
        synchronized (linesInWait) {
            linesInWait.add(line);
        }
        if (!refreshExpected) {
            refreshExpected = true;
            managerLog.postDelayed(this::refreshLog, LOG_TIMEOUT_MS);
        }
    }

    /**
     * Le rafraîchissement groupé : toutes les lignes en attente d'un coup,
     * le tampon borné aux {@link #LOG_MAX_LINES} plus récentes, un
     * seul rendu du texte.
     */
    private void refreshLog() {
        refreshExpected = false;
        java.util.List<String> toAdd;
        synchronized (linesInWait) {
            toAdd = new java.util.ArrayList<>(linesInWait);
            linesInWait.clear();
        }
        for (String line : toAdd) {
            linesLog.addLast(line);
            if (linesLog.size() > LOG_MAX_LINES) {
                linesLog.pollFirst();
            }
        }
        StringBuilder text = new StringBuilder();
        for (String line : linesLog) {
            text.append(line).append('\n');
        }
        logBuild.setText(text);
    }

    private void displaySummary(String text) {
        summaryBuild.setText(text);
    }

    private void resetButtons() {
        buildButton.setEnabled(true);
        synchronizeButton.setEnabled(true);
        cancelButton.setEnabled(false);
    }

    /**
     * Dernier APK signé produit sous la racine du projet courant — sous le
     * dossier {@code build/outputs/apk/} D'UN MODULE (l'arborescence Gradle :
     * chaque module porte son {@code build/}), sans deviner ni le module ni
     * le nom.
     */
    private Path lastApkBuilt() {
        String path = pathProject.getText().toString().trim();
        if (path.isEmpty()) {
            return null;
        }
        Path root = java.nio.file.Paths.get(path);
        if (!Files.isDirectory(root)) {
            return null;
        }
        try (var walk = Files.walk(root, 8)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().contains("build/outputs/apk/")
                            && p.getFileName().toString().endsWith("-debug.apk"))
                    .findFirst().orElse(null);
        } catch (Exception failure) {
            return null;
        }
    }

    private String engineCurrentBuildId() {
        return lastBuildId;
    }

    /** Dernier identifiant de build lancé (pour l'annulation). */
    private volatile String lastBuildId = "";

    private String versionShell() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception absent) {
            return "inconnue";
        }
    }

    private long memoryTotalMo() {
        android.app.ActivityManager manager =
                getSystemService(android.app.ActivityManager.class);
        android.app.ActivityManager.MemoryInfo memory =
                new android.app.ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        return memory.totalMem / (1024 * 1024);
    }

    private String abiMain() {
        return Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "arm64-v8a";
    }
}

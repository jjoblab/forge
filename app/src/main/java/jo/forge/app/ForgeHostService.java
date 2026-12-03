package jo.forge.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

import jo.forge.api.BuildEvent;
import jo.forge.api.Status;
import jo.forge.client.DeviceVmLauncher;
import jo.forge.client.EngineClient;
import jo.forge.setup.install.EngineInstaller;
import jo.forge.setup.install.ForgeHome;
import jo.forge.setup.install.InstalledState;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Service hôte en premier plan : supervise la machine virtuelle du moteur pendant les
 * sessions de build.
 *
 * <p>Rôle (décision D-02) : lancer le moteur installé, répondre à l'interface par des
 * états simples, relancer au besoin, et surtout garder une <em>présence de premier
 * plan</em> pendant les builds (notification obligatoire, atténuation du tueur de
 * processus fantômes d'Android 12+). Aucune logique de build ici : tout part dans le
 * moteur, processus séparé.</p>
 */
public class ForgeHostService extends Service {

    /** Canal de notification du service. */
    private static final String CHANNEL_ID = "forge-hote";

    /** Identifiant de la notification de premier plan. */
    private static final int NOTIFICATION_ID = 1;

    /** État observable par l'interface. */
    public enum HostState {
        /** Le service démarre. */
        STARTUP,
        /** Le moteur tourne et a répondu à la poignée de main. */
        ENGINE_READY,
        /** Le moteur est mort ou injoignable. */
        ENGINE_DIED,
        /** Aucun moteur installé. */
        NONE_ENGINE
    }

    private static volatile HostState state = HostState.STARTUP;
    private static volatile String stateDetail = "";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile EngineClient client;

    /**
     * État courant du service hôte (polling simple par l'interface).
     *
     * @return l'état observable.
     */
    public static HostState hostState() {
        return state;
    }

    /**
     * Détail de l'état courant (version du moteur, message d'erreur).
     *
     * @return le détail, éventuellement vide.
     */
    public static String hostStateDetail() {
        return stateDetail;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIFICATION_ID, notification(
                getString(jo.forge.app.R.string.host_notification_title),
                getString(jo.forge.app.R.string.host_notification_starting)));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        state = HostState.STARTUP;
        stateDetail = "";
        executor.submit(this::startEngine);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        // Arrêt propre du moteur : accusé puis mort naturelle du processus enfant.
        EngineClient engine = client;
        if (engine != null) {
            try {
                engine.shutdown().get(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                engine.kill();
            }
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null; // Service démarré, pas lié.
    }

    /**
     * Lance le moteur installé, ping, publie l'état. Le moteur d'une supervision
     * précédente est arrêté d'abord : chaque test n'ajoute pas une VM de plus sur
     * l'appareil (mémoire saturée = moteur tué au pire moment).
     */
    private void startEngine() {
        stopEngine();
        ForgeHome home = new ForgeHome(getFilesDir().toPath().resolve("forge"));
        EngineInstaller installer = new EngineInstaller(home, null, null);
        InstalledState installed = installer.currentState();
        if (installed == null) {
            state = HostState.NONE_ENGINE;
            stateDetail = getString(R.string.status_engine_missing);
            stopSelf();
            return;
        }
        Consumer<BuildEvent> events = event -> {
            // Les événements de build seront affichés par l'écran de build (Phase 4.11).
        };
        try {
            EngineClient engine = EngineSession.launchInstalled(
                    new DeviceVmLauncher(), home, installed,
                    getVersionName(), events, () -> {
                        state = HostState.ENGINE_DIED;
                        stateDetail = getString(R.string.host_engine_dead);
                    }, false);
            client = engine;
            Status status = engine.status().get(15, TimeUnit.SECONDS);
            state = HostState.ENGINE_READY;
            stateDetail = getString(R.string.host_engine_ready,
                    status.engineVersion());
            notifier(getString(R.string.host_engine_ready, status.engineVersion()));
        } catch (Exception failure) {
            state = HostState.ENGINE_DIED;
            stateDetail = failure.getMessage() == null
                    ? failure.getClass().getSimpleName() : failure.getMessage();
            notifier(stateDetail);
        }
    }

    /**
     * Arrête le moteur supervisé s'il existe (proprement, destruction en secours).
     */
    private void stopEngine() {
        EngineClient engine = client;
        client = null;
        if (engine == null) {
            return;
        }
        try {
            engine.shutdown().get(5, TimeUnit.SECONDS);
        } catch (Exception injoignable) {
            engine.kill();
        }
    }

    /**
     * Version affichable de la coquille (journal côté moteur).
     */
    private String getVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception absent) {
            return "inconnue";
        }
    }

    private void notifier(String text) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID + 1,
                    notification(getString(R.string.host_notification_title), text));
        }
    }

    private Notification notification(String title, String text) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentTitle(title)
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void createChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.host_notification_channel),
                    NotificationManager.IMPORTANCE_LOW);
            manager.createNotificationChannel(channel);
        }
    }
}

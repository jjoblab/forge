package jo.forge.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Mesure mémoire du banc (chantier 0) : un fil qui échantillonne {@code /proc}
 * pendant un scénario — le pic du MOTEUR et ceux de ses ENFANTS (aapt2, et
 * demain le travailleur compilateur du chantier 1).
 *
 * <p>Sémantique, affichée dans le rapport :</p>
 * <ul>
 *   <li>{@code enginePeakMb} : maximum échantillonné de {@code VmRSS} du
 *       processus moteur pendant le scénario (le {@code VmHWM} vital — pic
 *       depuis le lancement — n'isole pas UN scénario quand le moteur vit
 *       plusieurs builds) ;</li>
 *   <li>{@code childPeaksSumMb} : SOMME des pics propres de chaque enfant
 *       vu pendant le scénario ({@code VmHWM} lu tant qu'il vit, sinon
 *       {@code VmRSS}) — une borne haute honnête : deux enfants successifs
 *       s'additionnent même s'ils n'ont jamais cohabité.</li>
 * </ul>
 *
 * <p>Dégradation : sans {@code /proc} lisible (système exotique), les mesures
 * valent {@code -1} et le rapport le dit — jamais de faux zéro.</p>
 */
final class Memory {

    /** Période d'échantillonnage (ms) : attrape les enfants de quelques secondes. */
    private static final long PERIODE_MS = 200;

    private final long enginePid;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final Map<Long, Long> childPeaks = new TreeMap<>();
    private volatile long enginePeakKb = -1;
    private volatile boolean procAvailable = true;
    private Thread thread;

    private Memory(long enginePid) {
        this.enginePid = enginePid;
    }

    /** Résultat de la mesure d'un scénario. */
    record Pic(long enginePeakMb, long childPeaksSumMb) {
    }

    /**
     * Démarre la surveillance d'un processus moteur.
     *
     * @param enginePid le PID du moteur.
     * @return la surveillance démarrée (à clore par {@link #arreter()}).
     */
    static Memory start(long enginePid) {
        Memory memory = new Memory(enginePid);
        memory.active.set(true);
        memory.thread = new Thread(memory::loop, "banc-memoire");
        memory.thread.setDaemon(true);
        memory.thread.start();
        return memory;
    }

    /**
     * Termine la surveillance et retourne les pics du scénario.
     *
     * @return les pics (valeurs {@code -1} si {@code /proc} est illisible).
     */
    Pic stop() {
        active.set(false);
        if (thread != null) {
            try {
                thread.join(PERIODE_MS * 5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!procAvailable) {
            return new Pic(-1, -1);
        }
        long childrenSum = 0;
        synchronized (childPeaks) {
            for (long peak : childPeaks.values()) {
                childrenSum += peak;
            }
        }
        return new Pic(enginePeakKb < 0 ? -1 : enginePeakKb / 1024, childrenSum / 1024);
    }

    private void loop() {
        while (active.get()) {
            try {
                sample();
            } catch (IOException failure) {
                procAvailable = false; // /proc absent ou illisible : on le dit.
                return;
            }
            try {
                Thread.sleep(PERIODE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void sample() throws IOException {
        // Le moteur vit plusieurs scénarios : son VmHWM (pic vital) cumulerait
        // tous les builds — on échantillonne son VmRSS, le pic est celui DU
        // scénario. Les enfants, eux, naissent et meurent DANS le scénario :
        // leur VmHWM est juste (max des deux, par prudence).
        long engine = readValueKb(enginePid, "VmRSS");
        if (engine > enginePeakKb) {
            enginePeakKb = engine;
        }
        for (long child : childrenOf(enginePid)) {
            long rss = readValueKb(child, "VmRSS");
            long hwm = readValueKb(child, "VmHWM");
            long peak = Math.max(rss, hwm);
            if (peak <= 0) {
                continue; // Mort entre la découverte et la lecture : déjà vu ou rien.
            }
            synchronized (childPeaks) {
                childPeaks.merge(child, peak, Math::max);
            }
        }
    }

    /**
     * Les enfants directs d'un PID : le noyau Linux les liste dans
     * {@code /proc/<pid>/task/<tid>/children} (espace séparé) — présent sur
     * Linux et Android (le banc doit rester ART-compatible : pas d'API
     * {@code ProcessHandle}, absente des vieux ART).
     */
    private static List<Long> childrenOf(long pid) {
        java.util.List<Long> children = new java.util.ArrayList<>();
        Path tasks = Path.of("/proc", String.valueOf(pid), "task");
        if (!Files.isDirectory(tasks)) {
            return children;
        }
        try (var tids = Files.list(tasks)) {
            tids.forEach(task -> {
                Path childFile = task.resolve("children");
                if (Files.isRegularFile(childFile)) {
                    try {
                        for (String part : Files.readString(childFile).trim().split("\\s+")) {
                            if (!part.isEmpty()) {
                                children.add(Long.parseLong(part));
                            }
                        }
                    } catch (IOException | NumberFormatException ignored) {
                        // Un fil qui disparaît entre le listage et la lecture : rien.
                    }
                }
            });
        } catch (IOException ignored) {
            // Le moteur vient de mourir : la dernière mesure reste la bonne.
        }
        return children;
    }

    /**
     * Une valeur mémoire d'un PID ({@code VmRSS} ou {@code VmHWM}), en Ko ;
     * -1 si le processus ou la ligne est illisible.
     */
    private static long readValueKb(long pid, String key) throws IOException {
        Path status = Path.of("/proc", String.valueOf(pid), "status");
        if (!Files.isRegularFile(status)) {
            return -1;
        }
        for (String line : Files.readAllLines(status)) {
            if (line.startsWith(key + ":")) {
                String[] parts = line.split("\\s+");
                if (parts.length >= 2) {
                    return Long.parseLong(parts[1]);
                }
            }
        }
        return -1;
    }
}

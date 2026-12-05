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
 *   <li>{@code picMoteurMo} : maximum échantillonné de {@code VmRSS} du
 *       processus moteur pendant le scénario (le {@code VmHWM} vital — pic
 *       depuis le lancement — n'isole pas UN scénario quand le moteur vit
 *       plusieurs builds) ;</li>
 *   <li>{@code sommePicsEnfantsMo} : SOMME des pics propres de chaque enfant
 *       vu pendant le scénario ({@code VmHWM} lu tant qu'il vit, sinon
 *       {@code VmRSS}) — une borne haute honnête : deux enfants successifs
 *       s'additionnent même s'ils n'ont jamais cohabité.</li>
 * </ul>
 *
 * <p>Dégradation : sans {@code /proc} lisible (système exotique), les mesures
 * valent {@code -1} et le rapport le dit — jamais de faux zéro.</p>
 */
final class Memoire {

    /** Période d'échantillonnage (ms) : attrape les enfants de quelques secondes. */
    private static final long PERIODE_MS = 200;

    private final long pidMoteur;
    private final AtomicBoolean actif = new AtomicBoolean(false);
    private final Map<Long, Long> picsEnfants = new TreeMap<>();
    private volatile long picMoteurKo = -1;
    private volatile boolean procDisponible = true;
    private Thread fil;

    private Memoire(long pidMoteur) {
        this.pidMoteur = pidMoteur;
    }

    /** Résultat de la mesure d'un scénario. */
    record Pic(long picMoteurMo, long sommePicsEnfantsMo) {
    }

    /**
     * Démarre la surveillance d'un processus moteur.
     *
     * @param pidMoteur le PID du moteur.
     * @return la surveillance démarrée (à clore par {@link #arreter()}).
     */
    static Memoire demarrer(long pidMoteur) {
        Memoire memoire = new Memoire(pidMoteur);
        memoire.actif.set(true);
        memoire.fil = new Thread(memoire::boucle, "banc-memoire");
        memoire.fil.setDaemon(true);
        memoire.fil.start();
        return memoire;
    }

    /**
     * Termine la surveillance et retourne les pics du scénario.
     *
     * @return les pics (valeurs {@code -1} si {@code /proc} est illisible).
     */
    Pic arreter() {
        actif.set(false);
        if (fil != null) {
            try {
                fil.join(PERIODE_MS * 5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!procDisponible) {
            return new Pic(-1, -1);
        }
        long sommeEnfants = 0;
        synchronized (picsEnfants) {
            for (long pic : picsEnfants.values()) {
                sommeEnfants += pic;
            }
        }
        return new Pic(picMoteurKo < 0 ? -1 : picMoteurKo / 1024, sommeEnfants / 1024);
    }

    private void boucle() {
        while (actif.get()) {
            try {
                echantillonner();
            } catch (IOException echec) {
                procDisponible = false; // /proc absent ou illisible : on le dit.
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

    private void echantillonner() throws IOException {
        // Le moteur vit plusieurs scénarios : son VmHWM (pic vital) cumulerait
        // tous les builds — on échantillonne son VmRSS, le pic est celui DU
        // scénario. Les enfants, eux, naissent et meurent DANS le scénario :
        // leur VmHWM est juste (max des deux, par prudence).
        long moteur = lireValeurKo(pidMoteur, "VmRSS");
        if (moteur > picMoteurKo) {
            picMoteurKo = moteur;
        }
        for (long enfant : enfantsDe(pidMoteur)) {
            long rss = lireValeurKo(enfant, "VmRSS");
            long hwm = lireValeurKo(enfant, "VmHWM");
            long pic = Math.max(rss, hwm);
            if (pic <= 0) {
                continue; // Mort entre la découverte et la lecture : déjà vu ou rien.
            }
            synchronized (picsEnfants) {
                picsEnfants.merge(enfant, pic, Math::max);
            }
        }
    }

    /**
     * Les enfants directs d'un PID : le noyau Linux les liste dans
     * {@code /proc/<pid>/task/<tid>/children} (espace séparé) — présent sur
     * Linux et Android (le banc doit rester ART-compatible : pas d'API
     * {@code ProcessHandle}, absente des vieux ART).
     */
    private static List<Long> enfantsDe(long pid) {
        java.util.List<Long> enfants = new java.util.ArrayList<>();
        Path tasks = Path.of("/proc", String.valueOf(pid), "task");
        if (!Files.isDirectory(tasks)) {
            return enfants;
        }
        try (var tids = Files.list(tasks)) {
            tids.forEach(task -> {
                Path children = task.resolve("children");
                if (Files.isRegularFile(children)) {
                    try {
                        for (String morceau : Files.readString(children).trim().split("\\s+")) {
                            if (!morceau.isEmpty()) {
                                enfants.add(Long.parseLong(morceau));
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
        return enfants;
    }

    /**
     * Une valeur mémoire d'un PID ({@code VmRSS} ou {@code VmHWM}), en Ko ;
     * -1 si le processus ou la ligne est illisible.
     */
    private static long lireValeurKo(long pid, String cle) throws IOException {
        Path status = Path.of("/proc", String.valueOf(pid), "status");
        if (!Files.isRegularFile(status)) {
            return -1;
        }
        for (String ligne : Files.readAllLines(status)) {
            if (ligne.startsWith(cle + ":")) {
                String[] morceaux = ligne.split("\\s+");
                if (morceaux.length >= 2) {
                    return Long.parseLong(morceaux[1]);
                }
            }
        }
        return -1;
    }
}

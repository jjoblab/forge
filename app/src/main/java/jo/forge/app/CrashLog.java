package jo.forge.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Journal des écroulements de la coquille : l'exception non attrapée qui ferme
 * l'application (« force close ») est écrite dans un fichier borné du stockage
 * privé AVANT que le système ne tue le processus.
 *
 * <p>Pourquoi : un « force close » ne dit rien à l'utilisateur — ni la classe
 * fautive, ni la ligne. Sans ce journal, le seul recours est adb logcat, absent
 * sur un appareil de poche. Avec lui, le rapport copiable (« Copier les
 * journaux ») contient la pile d'appels exacte du dernier écroulement.</p>
 *
 * <p>Le gestionnaire délègue toujours au gestionnaire précédent : la boîte de
 * dialogue système « l'application s'est arrêtée » reste affichée, inchangée.
 * L'écriture est un meilleur effort : si elle échoue (disque plein, répertoire
 * illisible), l'écroulement suit son cours normal sans boucle — d'où la garde
 * anti-récursion : un crash pendant l'écriture du journal ne doit pas
 * re-déclencher le journal.</p>
 *
 * <p>Classe volontairement sans dépendance Android (répertoire passé en
 * paramètre) : testable sur JVM comme les autres classes pures de la coquille.</p>
 */
public final class CrashLog {

    /** Nom du fichier journal, sous le répertoire privé de la coquille. */
    public static final String NAME_FILE = "journal-crash.txt";

    /** Taille maximale du fichier (octets) : au-delà, le début est supprimé —
     * les écroulements récents (la fin) sont ceux qui intéressent le débogage. */
    public static final int LIMIT_BYTES = 64 * 1024;

    /** Profondeur maximale de la chaîne de causes parcourue. */
    private static final int DEPTH_CAUSES = 8;

    /** Journal installé pour ce processus (installation unique, idempotente). */
    private static CrashLog installed;

    private static final DateTimeFormatter HORODATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final Path file;

    /** Gestionnaire précédent, rappelé après l'écriture (peut être null). */
    Thread.UncaughtExceptionHandler previous;

    /** Garde anti-récursion : vraie pendant l'écriture d'un écroulement. */
    private boolean inProgress;

    /** Gestionnaire installé : enregistre puis délègue toujours. */
    final Thread.UncaughtExceptionHandler manager = (thread, failure) -> {
        save(thread, failure);
        Thread.UncaughtExceptionHandler before = previous;
        if (before != null) {
            before.uncaughtException(thread, failure);
        }
    };

    /** Construction directe (tests du même paquet) ; l'installation passe par
     * {@link #installer(Path)}. */
    CrashLog(Path file) {
        this.file = file;
    }

    /**
     * Installe le journal du processus (une seule fois) : exceptions non
     * attrapées de tous les fils écrites sous {@code répertoire}.
     *
     * <p>À appeler le plus tôt possible de l'ouverture — avant le gonflement de
     * l'interface : la v0.2.2 a planté à l'ouverture sans laisser de trace,
     * faute d'avoir installé ce journal avant le branchement des vues.</p>
     *
     * @param répertoire stockage privé de la coquille (getFilesDir()).
     * @return le journal du processus (le même à chaque appel).
     */
    public static synchronized CrashLog installer(Path directory) {
        if (installed == null) {
            CrashLog log = new CrashLog(directory.resolve(NAME_FILE));
            log.previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(log.manager);
            installed = log;
        }
        return installed;
    }

    /**
     * Écrit un écroulement (horodatage, fil, exception, pile, causes) puis
     * borne le fichier. Ne lève jamais : la panne éventuelle du journal ne doit
     * pas masquer l'écroulement d'origine.
     *
     * @param fil   le fil mort.
     * @param échec l'exception non attrapée.
     */
    public void save(Thread thread, Throwable failure) {
        synchronized (this) {
            if (inProgress) {
                return; // écroulement PENDANT l'écriture : on ne boucle pas.
            }
            inProgress = true;
        }
        try {
            Files.createDirectories(file.getParent());
            // Files.writeString n'existe pas avant l'API 35 : la coquille promet
            // minSdk 28, donc écriture d'octets — disponible depuis l'API 26.
            Files.write(file, entered(thread, failure).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            bound();
        } catch (Exception failureWriting) {
            // Meilleur effort assumé : le processus meurt de toute façon.
        } finally {
            synchronized (this) {
                inProgress = false;
            }
        }
    }

    /**
     * Contenu du journal (vide si aucun écroulement ou fichier illisible) —
     * section « Écroulements de la coquille » du rapport de diagnostic.
     *
     * @return le texte du journal, jamais null.
     */
    public String copy() {
        try {
            // Files.readString : API 35 — remplacé par la lecture d'octets (API 26).
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (Exception absent) {
            return "";
        }
    }

    /** Fichier du journal (test). */
    Path file() {
        return file;
    }

    /**
     * Texte d'une entrée : exception, pile, puis chaîne de causes.
     */
    private static String entered(Thread thread, Throwable failure) {
        StringBuilder text = new StringBuilder();
        text.append("\n=== ").append(LocalDateTime.now().format(HORODATE))
                .append(" — fil « ").append(thread.getName()).append(" » ===\n");
        stack(text, failure);
        Throwable cause = failure.getCause();
        int depth = 0;
        while (cause != null && depth++ < DEPTH_CAUSES) {
            text.append("causée par : ").append(cause).append('\n');
            stack(text, cause);
            cause = cause.getCause();
        }
        return text.toString();
    }

    private static void stack(StringBuilder text, Throwable failure) {
        text.append(failure).append('\n');
        for (StackTraceElement frame : failure.getStackTrace()) {
            text.append("    à ").append(frame).append('\n');
        }
    }

    /**
     * Borne le fichier : au-delà de {@link #LIMITE_OCTETS}, le début est
     * supprimé (la moitié de la limite est conservée, coupée au premier
     * retour à la ligne pour garder des entrées entières).
     */
    private void bound() throws IOException {
        if (Files.size(file) <= LIMIT_BYTES) {
            return;
        }
        String content = new String(Files.readAllBytes(file),
                StandardCharsets.UTF_8);
        int cuts = Math.max(0, content.length() - LIMIT_BYTES / 2);
        int start = content.indexOf('\n', cuts);
        String guard = start >= 0 ? content.substring(start + 1) : content;
        Files.write(file,
                ("… (journal borné à " + LIMIT_BYTES + " octets : "
                        + "le début a été supprimé)\n" + guard)
                        .getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }
}

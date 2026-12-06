package jo.forge.engine.pipeline.java;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Le canal PRIVÉ du travailleur chaud (chantier 1 de la feuille de route) :
 * des trames longueur-préfixées sur les flux standards du processus enfant.
 *
 * <p><b>Pourquoi un format privé</b> : ce canal relie le moteur à SON
 * travailleur de compilation — il n'a rien à voir avec le contrat public
 * moteur ↔ coquille ({@code api}), qui a ses propres trames et ses versions
 * de protocole. Le format privé peut évoluer librement : les deux bouts
 * vivent, changent et sont livrés ENSEMBLE.</p>
 *
 * <p><b>Format</b> : {@code [int32 longueur][int8 genre][charge UTF-8]}, où
 * {@code longueur} compte le genre et la charge ({@code 1 + charge}). Les
 * charges sont des documents TEXTE en lignes — exactement les formats du
 * fourche ({@link HeadlessCompilerFork} : arguments, résultats), éprouvés par
 * ses tests aller-retour. La longueur évite tout ambiguïté de découpage, le
 * genre dit ce que la charge raconte.</p>
 *
 * <p><b>Sûr sur ART (API 28)</b> : lecture par {@code DataInputStream}
 * tamponnée, aucune API récente. Le travailleur ne JAMAIS écrire sur stdout
 * hors de ce canal — son {@code main} détourne {@code System.out} vers stderr
 * AVANT tout travail (motif {@code EngineMain}, constat d8 du chantier 0 :
 * un outil bavard sur stdout corrompt le canal longueur-préfixée).</p>
 */
final class WorkerChannel {

    /** Le plafond d'une trame (32 Mo) : des diagnostics par centaines tiennent. */
    private static final int MAX_FRAME = 32 * 1024 * 1024;

    /** Requête de compilation Java — charge : document d'arguments du fourche. */
    static final byte JAVA_REQ = 1;

    /** Réponse de compilation — charge : document de résultat + ligne stats W. */
    static final byte JAVA_RES = 2;

    /** Sonde de vie — charge vide. */
    static final byte PING = 3;

    /** Réponse à la sonde — charge : un texte de statistiques. */
    static final byte PONG = 4;

    /** Arrêt propre demandé par le moteur — le travailleur meurt de lui-même. */
    static final byte STOP = 5;

    /** Vidage des caches (pression mémoire relayée) — charge vide. */
    static final byte FLUSH_CACHES = 6;

    /** Le travailleur décline une requête (mémoire…) — charge : la raison. */
    static final byte DECLINED = 7;

    /** Requête de compilation Kotlin — charge : document d'arguments Kotlin. */
    static final byte KOTLIN_REQ = 8;

    /** Réponse Kotlin — charge : document de résultat + ligne de stats W. */
    static final byte KOTLIN_RES = 9;

    /** Requête de passage KSP — charge : document d'arguments KSP. */
    static final byte KSP_REQ = 10;

    /** Réponse KSP — charge : document de résultat KSP + ligne de stats W. */
    static final byte KSP_RES = 11;

    /** La raison d'un déclin : l'enfant a manqué de mémoire. */
    static final String REASON_MEMORY = "memory";

    private final DataInputStream in;
    private final DataOutputStream out;
    private final Object lock = new Object();
    private volatile boolean closed;

    /**
     * Crée le canal sur les flux du processus.
     *
     * @param entree ce que le pair écrit (souvent {@code stdin} de l'enfant).
     * @param sortie où écrire au pair (souvent {@code stdout} de l'enfant).
     */
    WorkerChannel(InputStream in, OutputStream out) {
        this.in = new DataInputStream(
                new BufferedInputStream(in, 32 * 1024));
        this.out = new DataOutputStream(
                new BufferedOutputStream(out, 32 * 1024));
    }

    /**
     * Une trame lue : son genre et sa charge (jamais nulle, éventuellement
     * vide).
     */
    record Frame(byte kind, String payload) {
    }

    /**
     * Écrit une trame et la purge — atomique : jamais de trame visible à
     * moitié chez le pair.
     *
     * @param genre  le genre de la trame.
     * @param charge la charge (le document texte, éventuellement vide).
     * @throws IOException si l'écriture échoue (pair mort le plus souvent).
     */
    void write(byte kind, String payload) throws IOException {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        if (1 + bytes.length > MAX_FRAME) {
            throw new IOException("trame du travailleur trop grande : "
                    + bytes.length + " octets");
        }
        synchronized (lock) {
            if (closed) {
                throw new IOException("canal du travailleur déjà fermé");
            }
            out.writeInt(1 + bytes.length);
            out.writeByte(kind);
            out.write(bytes);
            out.flush();
        }
    }

    /**
     * Lit la prochaine trame, en bloquant si nécessaire.
     *
     * @return la trame, ou {@code null} si le pair a fermé proprement le
     *         canal (EOF exactement entre deux trames : le travailleur est
     *         parti de lui-même — inactivité, arrêt demandé).
     * @throws EOFException   si le flux s'est coupé AU MILIEU d'une trame
     *                        (l'enfant est mort en pleine écriture).
     * @throws IOException    si la longueur annoncée est folle (canal
     *                        corrompu) ou si la lecture échoue.
     */
    Frame read() throws IOException {
        int length;
        try {
            length = in.readInt();
        } catch (EOFException finFranche) {
            // EOF avant même la longueur : fermeture propre du pair.
            return null;
        }
        if (length < 1 || length > MAX_FRAME) {
            throw new IOException("longueur de trame du travailleur invalide : "
                    + length);
        }
        byte kind = in.readByte();
        byte[] payload = new byte[length - 1];
        in.readFully(payload);
        return new Frame(kind, new String(payload, StandardCharsets.UTF_8));
    }

    /**
     * Ferme les deux sens : le pair verra EOF (et mourra proprement s'il
     * écoute — le travailleur s'arrête quand son canal se ferme).
     */
    void close() {
        closed = true;
        try {
            in.close();
        } catch (IOException ignored) {
            // Déjà mort : fermer au mieux.
        }
        try {
            out.close();
        } catch (IOException ignored) {
            // Déjà mort : fermer au mieux.
        }
    }
}

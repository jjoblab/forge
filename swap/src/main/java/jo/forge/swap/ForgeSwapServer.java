package jo.forge.swap;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Le SERVEUR d'échange (chantier 9, étape 2, D-40) : un fil d'écoute sur une
 * socket locale ABSTRAITE nommée par le PAQUET — {@code forgeswap-<paquet>}.
 * L'espace des noms abstraits est COMMUN à l'appareil : la coquille (une
 * AUTRE application) s'y connecte ; le nom porte le paquet pour qu'une autre
 * application construite ne soit jamais confondue.
 *
 * <p>Séquentiel assumé : UNE connexion à la fois (la coquille est l'unique
 * cliente — elle se connecte, envoie, lit, ferme). Une connexion qui traîne
 * bloque les suivantes : le geste appareil tranchera si un garde-fou
 * (délai de lecture) s'impose.</p>
 *
 * <p>Le démarrage ne FAIT RIEN d'observable : pas d'attache JVMTI (elle ne
 * vient qu'au PREMIER échange, voir {@link ForgeSwapAgent}), pas de délai au
 * lancement de l'application — un fil et une socket, rien de plus. Une
 * application NON débogable ne démarre rien du tout (le fournisseur regarde
 * avant d'appeler).</p>
 */
public final class ForgeSwapServer {

    /** Le préfixe du nom de la socket (suivi du paquet). */
    static final String SOCKET_PREFIX = "forgeswap-";

    /** Le tag des rares messages de l'échange (logcat filtrable). */
    private static final String TAG = "ForgeSwap";

    /** Le garde anti-double-démarrage (le fournisseur peut être recréé). */
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);

    private ForgeSwapServer() {
        // Un serveur statique : le process porte l'écoute.
    }

    /**
     * Démarre l'écoute si elle n'est pas déjà en cours — appelé par le
     * FOURNISSEUR au démarrage de l'application (seul geste possible pour
     * démarrer du code dans un processus qui ne connaît pas Forge).
     *
     * @param context le contexte de l'application hôte.
     */
    public static void start(Context context) {
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final String socketName = SOCKET_PREFIX + app.getPackageName();
        final ClassLoader loader = app.getClassLoader();
        Thread listener = new Thread(() -> listen(app, socketName, loader),
                "forge-swap");
        listener.setDaemon(true);
        listener.start();
    }

    /**
     * La boucle d'écoute : accepter, servir, fermer — pour toujours. Une
     * erreur de CONNEXION ne tue jamais la boucle (la connexion suivante
     * repart) ; la mort de la SOCKET elle-même est consignée et l'écoute
     * s'arrête (redémarrage de l'application pour revenir).
     */
    private static void listen(Context app, String socketName,
                               ClassLoader loader) {
        try (LocalServerSocket server = new LocalServerSocket(socketName)) {
            Log.i(TAG, "serveur d'échange prêt sur " + socketName);
            while (true) {
                LocalSocket client = server.accept();
                try (client) {
                    serve(app, loader, client);
                } catch (IOException | RuntimeException failure) {
                    // La connexion meurt, pas l'écoute : la suivante repart.
                    Log.w(TAG, "connexion d'échange échouée : " + failure);
                }
            }
        } catch (IOException dead) {
            Log.w(TAG, "l'écoute d'échange s'arrête : " + dead);
        }
    }

    /**
     * Sert UNE connexion : la session (pure, testée sur JVM) entre le
     * résolveur du chargeur de l'application et la passerelle d'agent —
     * l'attache se fait ICI, à la première demande, jamais au démarrage.
     */
    private static void serve(Context app, ClassLoader loader,
                              LocalSocket client) throws IOException {
        try (InputStream in = client.getInputStream();
             OutputStream out = client.getOutputStream()) {
            // L'attache au PREMIER échange (pareille) : son échec rend une
            // réponse d'erreur PROPRE — la coquille retombe sur la
            // réinstallation, l'application hôte ne meurt jamais.
            SwapSession.Redefiner redefiner;
            try {
                ForgeSwapAgent.ensureAttached(app);
                redefiner = ForgeSwapAgent::redefine;
            } catch (IOException | RuntimeException attachFailed) {
                SwapWire.writeResponse(out, new SwapResponse(
                        SwapResponse.Status.ERROR, 0, java.util.List.of(),
                        "l'agent d'échange n'a pas pu être attaché : "
                                + attachFailed.getMessage()));
                return;
            }
            SwapSession.handle(in, out, name -> {
                try {
                    return Class.forName(name, false, loader);
                } catch (LinkageError broken) {
                    // Une classe qui ne LIE pas ne peut pas être redéfinie :
                    // le verdict ABSENT la sort du lot, honnêtement.
                    throw new ClassNotFoundException(name
                            + " (liaison impossible : " + broken + ")");
                }
            }, redefiner);
        }
    }
}

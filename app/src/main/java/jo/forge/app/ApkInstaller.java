package jo.forge.app;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.os.Build;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * L'installation des APK produits par le moteur, par session
 * {@link PackageInstaller} (chantier 9, étape 1 : la réinstallation SANS
 * dialogue quand le système l'accorde).
 *
 * <p><b>Le résultat n'est plus un trou noir</b> : le statut du système arrive
 * à une {@link Listener} — succès (l'instantané d'index se pose), échec (le
 * message dit pourquoi), ou {@code PENDING_USER_ACTION} (le dialogue système
 * se lance, la réponse finale suit au même récepteur).</p>
 *
 * <p><b>La voie silencieuse</b> (Android 12+, API 31) : la session demande
 * {@code setRequireUserAction(false)} — le système l'accorde quand la coquille
 * est l'INSTALLEUR D'ENREGISTREMENT de l'application (elle l'a installée une
 * première fois, dialogue compris) et que la permission
 * {@code UPDATE_PACKAGES_WITHOUT_USER_ACTION} est déclarée. Le système reste
 * l'arbitre : une première installation, un autre installeur, une signature
 * changée — le dialogue revient ({@code PENDING_USER_ACTION}), jamais
 * contourné. Avant Android 12 : le dialogue, comme toujours.</p>
 *
 * <p>Constat B-4 préservé : une session ouverte qui échoue (ouverture,
 * écriture, commit) est ABANDONNÉE — {@code close()} ne suffit pas, elle
 * restait ouverte côté système et accumulait les sessions fantômes.</p>
 */
public final class ApkInstaller {

    /** Le code des PendingIntents d'installation (distinct des autres usages). */
    private static final int CODE_CONFIRMATION = 49001;

    /** L'action du récepteur de statut (locale au paquet). */
    private static final String ACTION_STATUS =
            ApkInstaller.class.getName() + ".STATUS";

    /**
     * L'écoute du résultat final d'installation.
     */
    public interface Listener {

        /**
         * Appelée UNE fois, au statut final (thread principal).
         *
         * @param success vrai si l'application est installée à la version
         *                demandée — l'instantané d'index peut se poser.
         * @param message le message du système (échec : pourquoi ; succès :
         *                le paquet).
         */
        void onInstallResult(boolean success, String message);
    }

    /**
     * Installe (ou réinstalle) un APK : session complète, voie silencieuse
     * demandée quand le système l'accorde, dialogue sinon.
     *
     * @param context  le contexte de la coquille.
     * @param apk      l'APK signé à installer.
     * @param listener l'écoute du résultat final.
     * @throws IOException si la session ne s'ouvre ni ne s'écrit.
     */
    public static void installer(Context context, Path apk, Listener listener)
            throws IOException {
        PackageInstaller installer = context.getPackageManager()
                .getPackageInstaller();
        PackageInstaller.Session session = null;
        int identifier = -1;
        try {
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            // Android 12+ : demander SANS action utilisateur — le système
            // arbitre (installeur d'enregistrement + permission déclarée) ;
            // sinon le dialogue suit, comme toujours.
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(
                        PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            }
            identifier = installer.createSession(params);
            session = installer.openSession(identifier);
            try (InputStream stream = Files.newInputStream(apk)) {
                try (var exited = session.openWrite("forge-apk", 0,
                        Files.size(apk))) {
                    // Copie manuelle (8 Kio) : InputStream.transferTo exige l'API 33 —
                    // la coquille promet minSdk 28, la méthode manquait sur l'appareil
                    // (plantage NoSuchMethodError à l'installation, bloqué par lint).
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = stream.read(buffer)) >= 0) {
                        exited.write(buffer, 0, read);
                    }
                }
            }
            // Le statut final (ou l'exigence de dialogue) part au récepteur —
            // l'IntentSender est MUTABLE sous Android 12+ : le système y écrit
            // son statut, la boucle se referme chez la coquille.
            BroadcastReceiver receiver = new StatusReceiver(installer,
                    identifier, listener);
            IntentFilter filter = new IntentFilter(ACTION_STATUS);
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter,
                        Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            Intent status = new Intent(ACTION_STATUS).setPackage(
                    context.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            session.commit(PendingIntent.getBroadcast(context, CODE_CONFIRMATION,
                    status, flags).getIntentSender());
        } catch (IOException failure) {
            abandonner(installer, identifier);
            throw failure;
        } catch (RuntimeException failure) {
            abandonner(installer, identifier);
            throw failure;
        } finally {
            if (session != null) {
                session.close();
            }
        }
    }

    /**
     * Le récepteur du statut : le système y répond au commit — soit le
     * dialogue à lancer ({@code PENDING_USER_ACTION} : le récepteur reste
     * inscrit, la réponse finale suit), soit le statut final (l'écoute est
     * appelée, le récepteur se désinscrit).
     */
    private static final class StatusReceiver extends BroadcastReceiver {

        private final PackageInstaller installer;
        private final int identifier;
        private final Listener listener;

        StatusReceiver(PackageInstaller installer, int identifier,
                       Listener listener) {
            this.installer = installer;
            this.identifier = identifier;
            this.listener = listener;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE);
            String message = intent.getStringExtra(
                    PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                // Le système exige le geste : le dialogue se lance, la réponse
                // FINALE reviendra à CE récepteur (il reste inscrit).
                Intent confirmation = parcelableIntent(intent);
                if (confirmation != null) {
                    confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(confirmation);
                    return;
                }
                // Sans intention de dialogue (anormal) : échec franc.
            }
            boolean success = status == PackageInstaller.STATUS_SUCCESS;
            try {
                context.unregisterReceiver(this);
            } catch (RuntimeException alreadyGone) {
                // Déjà désinscrit : le statut final ne vient qu'une fois.
            }
            listener.onInstallResult(success,
                    message == null ? Integer.toString(status) : message);
        }
    }

    /**
     * L'intention de dialogue portée par le statut (typée sous Android 13+,
     * l'ancienne forme sinon — la coquille promet minSdk 28).
     */
    private static Intent parcelableIntent(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_INTENT);
    }

    /**
     * Abandonne une session d'installation en échec — au mieux : si le système l'a
     * déjà fermée, l'échec d'origine prime (constat B-4). Jamais appelée après un
     * commit réussi : abandonner une session commitée annulerait l'installation.
     */
    private static void abandonner(PackageInstaller installer, int identifier) {
        if (identifier < 0) {
            return; // La session n'a jamais été créée.
        }
        try {
            installer.abandonSession(identifier);
        } catch (RuntimeException sessionAlreadyDead) {
            // Rien à faire : l'échec d'origine est le message utile.
        }
    }

    private ApkInstaller() {
        // Une méthode statique seulement.
    }
}

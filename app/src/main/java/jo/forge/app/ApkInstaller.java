package jo.forge.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Installation d'un APK construit par le moteur, via le {@link PackageInstaller} de la
 * plate-forme (parité avec le pipeline de la référence ; l'installation reste un acte
 * de la COQUILLE, jamais du moteur).
 *
 * <p>L'installation passe par une session et demande la confirmation de l'utilisateur
 * — le système affiche sa propre boîte de dialogue : jamais d'installation silencieuse.
 * Non vérifié sur appareil réel à ce jour (consigné dans
 * {@code docs/limites-et-suite.md}).</p>
 */
public final class ApkInstaller {

    /** Code de la confirmation d'installation. */
    private static final int CODE_CONFIRMATION = 7001;

    private ApkInstaller() {
    }

    /**
     * Installe (ou met à jour) un APK.
     *
     * @param contexte contexte d'application.
     * @param apk      chemin de l'APK signé construit par le moteur.
     * @throws IOException en cas d'échec d'ouverture du fichier ou de session.
     */
    public static void installer(Context context, Path apk) throws IOException {
        PackageInstaller installer = context.getPackageManager()
                .getPackageInstaller();
        PackageInstaller.Session session = null;
        int identifier = -1;
        try {
            identifier = installer.createSession(
                    new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL));
            session = installer.openSession(identifier);
            try (InputStream stream = Files.newInputStream(apk)) {
                try (var exited = session.openWrite("forge-apk", 0, Files.size(apk))) {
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
            // La confirmation système suit : jamais d'installation silencieuse.
            Intent confirmation = new Intent(context, MainActivity.class)
                    .setAction(Intent.ACTION_VIEW);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            session.commit(PendingIntent.getActivity(context, CODE_CONFIRMATION,
                    confirmation, flags).getIntentSender());
        } catch (IOException failure) {
            // Constat B-4 : une session ouverte qui échoue (ouverture, écriture,
            // commit) doit être ABANDONNÉE — close() ne suffit pas, elle restait
            // ouverte côté système et accumulait les sessions fantômes.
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
}

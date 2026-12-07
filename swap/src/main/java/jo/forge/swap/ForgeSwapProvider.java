package jo.forge.swap;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;

/**
 * Le FOURNISSEUR d'échange (chantier 9, étape 2, D-40) — le composant du
 * manifeste fusionné qui DÉMARRE le serveur dans le processus hôte, la seule
 * façon de lancer du code dans un processus qui ne connaît pas Forge (le
 * geste d'AGP pour les amorceurs).
 *
 * <p>Injecté par le MOTEUR aux empaquetages DEBUG seulement (décision D-40) :
 * jamais dans une variante release. Le garde reste honnête — une application
 * non débogable ne démarre RIEN (le drapeau lu au démarrage), et le
 * fournisseur ne renvoie AUCUNE donnée (le composant est un point d'entrée
 * de cycle de vie, pas un service de contenu).</p>
 *
 * <p>L'autorité : {@code <paquet>.forgeswap} — le paquet de l'application
 * hôte, jamais une constante qui se battrait avec un autre processus.</p>
 */
public final class ForgeSwapProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        Context context = getContext();
        if (context == null) {
            return true; // Sans contexte : rien à démarrer, jamais d'écrou.
        }
        if ((context.getApplicationInfo().flags
                & ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            // Non débogable (un re-paquetage, une variante release) : le
            // JVMTI serait refusé de toute façon — ne rien démarrer.
            return true;
        }
        try {
            ForgeSwapServer.start(context);
        } catch (RuntimeException failure) {
            // L'écoute est un CONfort, jamais une obligation : l'application
            // hôte démarre quoi qu'il arrive.
            android.util.Log.w("ForgeSwap",
                    "le serveur d'échange n'a pas démarré : " + failure);
        }
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null; // Aucune donnée : le composant est un amorceur.
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}

package jo.forge.swap;

import android.content.Context;
import android.os.Build;
import android.os.Debug;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * L'AGENT côté Java (chantier 9, étape 2, décision D-40) : charger
 * {@code libforgeswap.so}, attacher le JVMTI, passer le lot à
 * {@code RedefineClasses}.
 *
 * <p>L'ordre est le CŒUR du geste : {@code System.load} d'ABORD (le
 * {@code JNI_OnLoad} de l'agent enregistre la méthode native avec le chargeur
 * de l'APPLICATION — l'appelant vit dans son monde ; sur un fil attaché par
 * l'agent, la résolution passerait par le chargeur système et échouerait),
 * PUIS {@code Debug.attachJvmtiAgent} sur le MÊME fichier (le chargeur
 * d'agents rend le MÊME descripteur — une copie en mémoire, deux points
 * d'entrée : {@code JNI_OnLoad} l'enregistrement, {@code Agent_OnAttach} la
 * capacité {@code can_redefine_classes}).</p>
 *
 * <p>L'attache est PARESSEUSE — elle ne se fait qu'au PREMIER échange
 * demandé, jamais au démarrage : ajouter les capacités JVMTI fait renoncer
 * ART à des optimisations (c'est le prix d'Apply Changes, payé par la
 * boucle de développement, pas par chaque lancement de l'application).</p>
 *
 * <p>L'agent exige une application DÉBOGABLE (le système refuse sinon) et
 * Android 9 ({@code attachJvmtiAgent} est publique depuis l'API 28 — vérifié
 * dans les tables publiques, pas de mémoire).</p>
 */
public final class ForgeSwapAgent {

    /** Échec propre : l'agent natif n'est pas encore attaché. */
    static final int NOT_ATTACHED = -1;

    /** Échec propre : tableaux de tailles incohérentes. */
    static final int SHAPE = -2;

    /** Échec propre : allocation du lot impossible. */
    static final int MEMORY = -3;

    /** Le nom de la bibliothèque native dans l'APK (lib/<abi>/). */
    private static final String LIBRARY = "libforgeswap.so";

    /** État de l'attache (0 vierge, 1 attachée). */
    private static volatile boolean attached = false;

    private ForgeSwapAgent() {
        // Agent statique : pas d'instanciation.
    }

    /**
     * Attache l'agent si ce n'est pas déjà fait — idempotent, sans tempête de
     * tentatives (chaque appel coûte au plus un test).
     *
     * @param context le contexte de l'application hôte.
     * @throws IOException l'attache a échoué : le message dit la cause
     *                     (appareil trop ancien, application non débogable,
     *                     bibliothèque introuvable, débogueur connecté).
     */
    public static synchronized void ensureAttached(Context context)
            throws IOException {
        if (attached) {
            return;
        }
        if (Build.VERSION.SDK_INT < 28) {
            throw new IOException("l'échange à chaud exige Android 9 (API 28) "
                    + "— Debug.attachJvmtiAgent y est publique ; l'appareil "
                    + "en court " + Build.VERSION.SDK_INT);
        }
        // Les candidats, du plus probable au repli : la bibliothèque extraite
        // à l'installation (extractNativeLibs par défaut), puis DANS l'APK
        // (extractNativeLibs=false : les .so non compressés y restent, la
        // syntaxe apk!/lib/<abi>/ est celle du chargeur du système). L'ABI de
        // l'APK est la première que l'appareil préfère (l'APK les porte
        // toutes, le système installe la préférée).
        File extracted = new File(context.getApplicationInfo().nativeLibraryDir,
                LIBRARY);
        String inApk = context.getApplicationInfo().sourceDir != null
                && Build.SUPPORTED_ABIS.length > 0
                ? context.getApplicationInfo().sourceDir + "!/lib/"
                        + Build.SUPPORTED_ABIS[0] + "/" + LIBRARY
                : null;
        // 1. L'enregistrement de la méthode native (le chargeur de l'app) —
        //    un candidat qui ne charge pas (architectures dépareillées)
        //    laisse la main au suivant.
        File loaded = null;
        IOException last = null;
        for (String candidate : inApk != null
                ? new String[] {extracted.getPath(), inApk}
                : new String[] {extracted.getPath()}) {
            try {
                System.load(candidate);
                loaded = new File(candidate);
                break;
            } catch (UnsatisfiedLinkError | SecurityException failure) {
                last = new IOException("chargement impossible : " + candidate
                        + " — " + failure.getMessage(), failure);
            }
        }
        if (loaded == null) {
            throw new IOException("libforgeswap.so introuvable ou "
                    + "inchargeable (extraite attendue en "
                    + context.getApplicationInfo().nativeLibraryDir
                    + ") — la bibliothèque d'échange est injectée par le "
                    + "moteur à l'empaquetage debug",
                    last);
        }
        // 2. L'attache JVMTI (le même .so — descripteur déjà en mémoire).
        try {
            Debug.attachJvmtiAgent(loaded.getPath(), null,
                    context.getClassLoader());
        } catch (IOException | RuntimeException failure) {
            throw new IOException("l'attache JVMTI a échoué : "
                    + (failure.getMessage() == null
                       ? failure.getClass().getSimpleName()
                       : failure.getMessage())
                    + " — application débogable exigée, et aucun débogueur "
                    + "ne doit être connecté", failure);
        }
        attached = true;
    }

    /**
     * La passerelle vers l'agent natif (enregistrée par {@code JNI_OnLoad}) :
     * redéfinit le lot en UN appel atomique.
     *
     * @param classes les classes résolues.
     * @param dexes   le dex porteur de chaque classe (même ordre).
     * @return 0 au succès, sinon le code JVMTI ou un code négatif d'agent
     *         ({@link #describe} le traduit).
     */
    public static int redefine(Class<?>[] classes, byte[][] dexes) {
        if (!attached) {
            return NOT_ATTACHED;
        }
        return nativeRedefine(classes, dexes);
    }

    /** La méthode native de libforgeswap.so (enregistrée par JNI_OnLoad). */
    private static native int nativeRedefine(Class<?>[] classes, byte[][] dexes);

    /** Les messages des codes JVMTI qui parlent à un développeur. */
    private static final Map<Integer, String> MESSAGES = messages();

    private static Map<Integer, String> messages() {
        Map<Integer, String> told = new LinkedHashMap<>();
        told.put(0, "réussite");
        told.put(NOT_ATTACHED, "l'agent n'est pas attaché (l'attache a "
                + "échoué ou n'a pas eu lieu)");
        told.put(SHAPE, "lot incohérent (classes et dex de tailles "
                + "différentes)");
        told.put(MEMORY, "mémoire insuffisante pour le lot");
        told.put(21, "classe invalide (fermée au chargeur)");
        told.put(60, "format de dex invalide");
        told.put(61, "définition circulaire de classes");
        told.put(62, "le dex échoue à la vérification");
        told.put(63, "une MÉTHODE a été AJOUTÉE — corps de méthode seulement "
                + "(la limite d'Apply Changes) : réinstallez");
        told.put(64, "le SCHÉMA de la classe a changé (champs) — la limite "
                + "d'Apply Changes : réinstallez");
        told.put(65, "état de type invalide");
        told.put(66, "la HIÉRARCHIE de la classe a changé — la limite "
                + "d'Apply Changes : réinstallez");
        told.put(67, "une MÉTHODE a été RETIRÉE — la limite d'Apply "
                + "Changes : réinstallez");
        told.put(68, "version non prise en charge");
        told.put(69, "les noms ne correspondent pas");
        told.put(70, "les MODIFICATEURS de la classe ont changé — la limite "
                + "d'Apply Changes : réinstallez");
        told.put(71, "les MODIFICATEURS d'une méthode ont changé — la limite "
                + "d'Apply Changes : réinstallez");
        told.put(72, "un ATTRIBUT de la classe a changé — la limite "
                + "d'Apply Changes : réinstallez");
        told.put(79, "classe non modifiable");
        told.put(98, "capacité indisponible");
        told.put(100, "pointeur nul");
        told.put(110, "mémoire épuisée");
        told.put(112, "mauvaise phase JVMTI");
        told.put(113, "erreur interne JVMTI");
        return told;
    }

    /**
     * Traduit un code de redéfinition en message lisible.
     *
     * @param code le code (JVMTI positif, agent négatif).
     * @return le message, jamais null.
     */
    public static String describe(int code) {
        String told = MESSAGES.get(code);
        return told != null ? told
                : "échec de la redéfinition (code " + code + ")";
    }
}

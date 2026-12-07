/*
 * forgeswap.c — l'agent JVMTI de l'échange à chaud (chantier 9, étape 2,
 * décision D-40, docs/conception.md).
 *
 * Volontairement MINIMAL : c'est le seul morceau de l'échange à chaud qui doit
 * vivre en natif, parce que JVMTI n'est accessible QUE par là. Tout le reste —
 * la socket, le protocole, la résolution des classes par le chargeur de
 * l'application — vit dans la bibliothèque Java injectée (jo.forge.swap),
 * maintenable et débogable ; l'agent garde :
 *
 *   - Agent_OnAttach : l'attache (Debug.attachJvmtiAgent, API 28+) demande la
 *     capacité can_redefine_classes — c'est elle qui déclenche le renoncement
 *     aux optimisations que JVMTI interdit, et c'est pour ça qu'elle ne se
 *     fait qu'À LA DEMANDE (premier échange), jamais au démarrage ;
 *   - JNI_OnLoad : l'enregistrement de l'UNIQUE méthode native — le même
 *     fichier .so est chargé d'abord par System.load (l'enregistrement, avec
 *     le chargeur de la classe appelante : celui de l'APPLICATION), puis par
 *     l'attache de l'agent (le dlopen du chargeur d'agents rend le MÊME
 *     descripteur — une seule copie en mémoire, deux points d'entrée) ;
 *   - nativeRedefine : la passerelle vers RedefineClasses, un seul appel
 *     ATOMIQUE pour tout le lot — la sémantique d'Apply Changes.
 *
 * ZÉRO dépendance libc : les lots sont alloués par JVMTI lui-même
 * (Allocate/Deallocate), aucun en-tête au-delà de jni.h et jvmti.h — ceux du
 * JDK SUFFISENT (l'interface JNI/JVMTI est identique sur ART), le .so n'a
 * AUCUNE bibliothèque nécessaire (nostdlib) : il ne peut pas se casser sur un
 * appareil parce qu'un symbole libc manquerait. Compilé pour android21 (le
 * plus bas niveau d'API des applications cibles), les quatre ABI usuelles,
 * segments LOAD alignés 16 KiB (les appareils à pages de 16 KiB refusent un
 * .so aligné 4 Ko — la leçon du prébuilt aapt2, voir engine/build.gradle).
 */

#include <jni.h>
#include <jvmti.h>

/* L'environnement JVMTI, posé par Agent_OnAttach (null avant). */
static jvmtiEnv *g_jvmti = NULL;

/* Codes d'échec PROPRES à l'agent (négatifs — la JVMTI est positive). */
#define FORGESWAP_NOT_ATTACHED (-1) /* l'attache n'a pas eu lieu            */
#define FORGESWAP_SHAPE (-2)        /* tableaux de tailles incohérentes     */
#define FORGESWAP_MEMORY (-3)       /* allocation du lot impossible         */

/* La capacité NULLE : une structure statique const est zéro-initialisée par
 * le C standard — le remplacement de memset sans string.h. */
static const jvmtiCapabilities FORGESWAP_NO_CAPABILITY;

/*
 * Le lot : classes[i] redéfinie par le dex dexes[i] (ART accepte le format
 * dex en « octets de classe » — la documentation JVMTI d'ART ; le dex peut
 * définir d'autres classes, seule celle nommée dans la paire compte).
 * Un SEUL appel RedefineClasses pour tout le lot : la redéfinition est
 * atomique, tout ou rien. Les lots vivent dans la mémoire de JVMTI
 * (Allocate/Deallocate) — aucune allocation libc dans l'agent.
 */
static jint forgeswap_redefine(JNIEnv *env, jobjectArray classes,
                               jobjectArray dexes) {
    jvmtiClassDefinition *definitions = NULL;
    jbyte **buffers = NULL;
    jsize count;
    jsize i;
    jint verdict = JVMTI_ERROR_NONE;

    if (g_jvmti == NULL) {
        return FORGESWAP_NOT_ATTACHED;
    }
    count = (*env)->GetArrayLength(env, classes);
    if (count == 0) {
        return JVMTI_ERROR_NONE; /* Un lot vide ne définit rien : réussite. */
    }
    if (count != (*env)->GetArrayLength(env, dexes)) {
        return FORGESWAP_SHAPE;
    }
    if ((*g_jvmti)->Allocate(g_jvmti,
            (jlong) sizeof(jvmtiClassDefinition) * (jlong) count,
            (unsigned char **) &definitions) != JVMTI_ERROR_NONE) {
        return FORGESWAP_MEMORY;
    }
    if ((*g_jvmti)->Allocate(g_jvmti, (jlong) sizeof(jbyte *) * (jlong) count,
            (unsigned char **) &buffers) != JVMTI_ERROR_NONE) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) definitions);
        return FORGESWAP_MEMORY;
    }
    /* Zéro-initialisation manuelle (Allocate ne le fait pas — pas de calloc). */
    for (i = 0; i < count; i++) {
        buffers[i] = NULL;
        definitions[i].klass = NULL;
        definitions[i].class_bytes = NULL;
        definitions[i].class_byte_count = 0;
    }
    for (i = 0; i < count; i++) {
        jobject dex = (*env)->GetObjectArrayElement(env, dexes, i);
        if (dex == NULL) {
            verdict = FORGESWAP_SHAPE;
            goto release;
        }
        buffers[i] = (*env)->GetByteArrayElements(env, dex, NULL);
        if (buffers[i] == NULL) {
            verdict = FORGESWAP_MEMORY;
            goto release;
        }
        definitions[i].klass = (jclass) (*env)->GetObjectArrayElement(
                env, classes, i);
        definitions[i].class_byte_count =
                (jint) (*env)->GetArrayLength(env, dex);
        definitions[i].class_bytes = (const unsigned char *) buffers[i];
    }
    verdict = (*g_jvmti)->RedefineClasses(g_jvmti, (jint) count, definitions);

release:
    for (i = 0; i < count; i++) {
        if (buffers[i] != NULL) {
            /* JNI_ABORT : copie de lecture seule, rien à réécrire. */
            (*env)->ReleaseByteArrayElements(env,
                    (*env)->GetObjectArrayElement(env, dexes, i),
                    buffers[i], JNI_ABORT);
        }
    }
    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) definitions);
    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) buffers);
    return verdict;
}

/*
 * La méthode native enregistrée par JNI_OnLoad :
 *   static native int nativeRedefine(Class<?>[] classes, byte[][] dexes);
 * (jo.forge.swap.ForgeSwapAgent — le code d'erreur est traduit côté Java.)
 */
static jint JNICALL forgeswap_native_redefine(JNIEnv *env, jclass ignored,
                                              jobjectArray classes,
                                              jobjectArray dexes) {
    (void) ignored;
    return forgeswap_redefine(env, classes, dexes);
}

/*
 * Chargement JNI (System.load depuis ForgeSwapAgent) : enregistre la méthode
 * native. FindClass réussit ICI parce que l'appelant vit dans le chargeur de
 * l'APPLICATION — sur un fil attaché par l'agent, la résolution passerait par
 * le chargeur système et la classe serait introuvable (la raison pour laquelle
 * l'enregistrement vit dans JNI_OnLoad et non dans l'agent).
 */
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = NULL;
    jclass agent;
    JNINativeMethod methods[1];
    (void) reserved;

    if ((*vm)->GetEnv(vm, (void **) &env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    agent = (*env)->FindClass(env, "jo/forge/swap/ForgeSwapAgent");
    if (agent == NULL) {
        return JNI_ERR;
    }
    methods[0].name = "nativeRedefine";
    methods[0].signature = "([Ljava/lang/Class;[[B)I";
    methods[0].fnPtr = (void *) forgeswap_native_redefine;
    if ((*env)->RegisterNatives(env, agent, methods, 1) != JNI_OK) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

/*
 * L'attache (Debug.attachJvmtiAgent, applications DÉBOGABLES seulement — le
 * système le refuse sinon, SecurityException côté Java). Le renoncement aux
 * optimisations vient de l'AJOUT DES CAPACITÉS : c'est pourquoi il ne se fait
 * qu'au premier échange demandé, jamais au démarrage du processus.
 */
JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM *vm, char *options,
                                      void *reserved) {
    jvmtiEnv *jvmti = NULL;
    jvmtiCapabilities capabilities;
    jint verdict;
    (void) options;
    (void) reserved;

    if ((*vm)->GetEnv(vm, (void **) &jvmti, JVMTI_VERSION_1_2) != JNI_OK
            || jvmti == NULL) {
        return JNI_ERR;
    }
    /* Copie de la structure NULLE (zéro-initialisée), puis l'UNIQUE capacité
     * demandée : can_redefine_classes. */
    capabilities = FORGESWAP_NO_CAPABILITY;
    capabilities.can_redefine_classes = 1;
    verdict = (*jvmti)->AddCapabilities(jvmti, &capabilities);
    if (verdict != JVMTI_ERROR_NONE) {
        return verdict;
    }
    g_jvmti = jvmti;
    return JNI_OK;
}

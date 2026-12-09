package ksp.com.intellij.util.containers;

import java.lang.reflect.Field;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * OMBRE Forge du conteneur {@code Unsafe} du FRONTAL KSP (symbol-processing-aa-embeddable
 * 2.2.10-2.0.2, relocalisé par shading sous {@code ksp.}) — même paquet, même nom, même
 * API publique EXACTE (les dix méthodes statiques, vérifiées par balayage de TOUS les
 * sites d'appel du jar), mais qui SURVIT À ART.
 *
 * <p><b>Le problème</b> (rapport appareil du 2026-12-09, 17:32, SM-A235M Android 14,
 * projet kotlin-hilt) : {@code di:kspDebugKotlin} meurt par
 * {@code java.lang.Error: NoSuchMethodException: copyMemory [Object, long, Object,
 * long, long]} — la MÊME maladie que le compilateur en v0.2.12, mais dans la copie du
 * cœur IntelliJ que l'embarquable du frontal porte sous un paquet RELOCALISÉ :
 * l'initialiseur avide de {@code ksp.com.intellij.util.containers.Unsafe} résout dix
 * handles de {@code sun.misc.Unsafe}, {@code copyMemory} y est une API cachée d'ART,
 * et sa mort enveloppée en {@code Error} emporte {@code ConcurrentLongObjectHashMap}
 * → {@code CoreProgressManager} → tout le frontal. L'ombre v0.2.13 couvre le paquet
 * {@code org.jetbrains.kotlin.com.intellij...} du compilateur — pas celui-ci, que le
 * shading renomme : le correctif ne pouvait PAS l'atteindre.</p>
 *
 * <p><b>La solution</b> (le geste v0.2.13, répété pour le deuxième paquet) : chaque
 * recherche devient TOLÉRANTE (un handle introuvable vaut {@code null}, jamais un
 * {@code Error}), et les méthodes publiques se replient honnêtement quand leur handle
 * manque — {@code getAndAddInt} par une boucle CAS sur
 * {@code getIntVolatile}/{@code compareAndSwapInt}, {@code copyMemory} par
 * {@code System.arraycopy} pour des tableaux de même type. Balayage des sites d'appel
 * du jar (javap) : {@code ConcurrentLongObjectHashMap} et ses voisins n'invoquent que
 * les dix méthodes publiques, l'API est épinglée à cette forme.</p>
 *
 * <p><b>Le mécanisme de l'ombre</b> : la classe vit dans {@code engine.jar}, qui
 * PRÉCÈDE {@code lib/ksp.jar} (le composant du frontal, jar dexé unique que la session
 * pose au classpath de la VM moteur) — le chargeur d'ART résout la première définition,
 * la nôtre. Le composant ksp reste octet pour octet identique (économie de données :
 * seul le cœur re-descend, jamais les ~10 Mo du frontal).</p>
 *
 * <p><b>Contrat de maintenance</b> : toute montée de version du frontal (l'embarquable
 * KSP suit la version du compilateur) doit re-balayer les sites d'appel (javap, cible
 * {@code ksp/com/intellij/util/containers/Unsafe.}) et ré-auditer cette ombre — le
 * champ {@link #SHADOW_FORGE} permet au moteur de VÉRIFIER sur ART que c'est bien
 * l'ombre qui est chargée (garde franche dans {@code KspRunner}, échec nommé sinon).
 * Aucune référence de COMPILATION à {@code sun.misc} : tout par réflexion, le dexage
 * reste propre.</p>
 */
public final class Unsafe {

    /**
     * Marqueur d'ombre Forge : absent de la classe originale, lu par le moteur sur ART
     * pour prouver que c'est cette classe (tolérante) que le chargeur a retenue.
     */
    public static final String SHADOW_FORGE = "0.4.15";

    private static final MethodHandle putObjectVolatile =
            find("putObjectVolatile", void.class, Object.class, long.class, Object.class);

    private static final MethodHandle getObjectVolatile =
            find("getObjectVolatile", Object.class, Object.class, long.class);

    private static final MethodHandle compareAndSwapObject = find("compareAndSwapObject",
            boolean.class, Object.class, long.class, Object.class, Object.class);

    private static final MethodHandle compareAndSwapInt = find("compareAndSwapInt",
            boolean.class, Object.class, long.class, int.class, int.class);

    private static final MethodHandle compareAndSwapLong = find("compareAndSwapLong",
            boolean.class, Object.class, long.class, long.class, long.class);

    private static final MethodHandle getAndAddInt =
            find("getAndAddInt", int.class, Object.class, long.class, int.class);

    private static final MethodHandle getIntVolatile =
            find("getIntVolatile", int.class, Object.class, long.class);

    private static final MethodHandle objectFieldOffset =
            find("objectFieldOffset", long.class, Field.class);

    private static final MethodHandle arrayIndexScale =
            find("arrayIndexScale", int.class, Class.class);

    private static final MethodHandle arrayBaseOffset =
            find("arrayBaseOffset", int.class, Class.class);

    private static final MethodHandle copyMemory = find("copyMemory", void.class,
            Object.class, long.class, Object.class, long.class, long.class);

    private Unsafe() {
    }

    /**
     * Le {@code sun.misc.Unsafe} de la plate-forme, par réflexion pure (aucune référence
     * de compilation : le dexage ne voit jamais {@code sun.*}).
     *
     * @return l'instance, ou {@code null} si le runtime ne l'expose pas.
     */
    private static Object sunUnsafe() {
        try {
            Class<?> clazz = Class.forName("sun.misc.Unsafe");
            Field field = clazz.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return field.get(null);
        } catch (Throwable absent) {
            return null;
        }
    }

    /**
     * Recherche TOLÉRANTE d'un handle : introuvable (API cachée d'ART, runtime
     * restreint) vaut {@code null} — jamais un {@code java.lang.Error} comme la classe
     * originale, dont l'initialiseur avide tuait tout le frontal pour UNE méthode
     * que rien sur le chemin de génération n'appelle.
     */
    private static MethodHandle find(String name, Class<?> returned, Class<?>... parameters) {
        try {
            Object unsafe = sunUnsafe();
            if (unsafe == null) {
                return null;
            }
            return MethodHandles.publicLookup()
                    .findVirtual(unsafe.getClass(), name,
                            MethodType.methodType(returned, parameters))
                    .bindTo(unsafe);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /**
     * Lecture volatile d'un champ objet.
     */
    public static Object getObjectVolatile(Object object, long offset) {
        if (getObjectVolatile == null) {
            throw unavailable("getObjectVolatile");
        }
        try {
            return getObjectVolatile.invokeExact(object, offset);
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Écriture volatile d'un champ objet.
     */
    public static void putObjectVolatile(Object object, long offset, Object value) {
        if (putObjectVolatile == null) {
            throw unavailable("putObjectVolatile");
        }
        try {
            putObjectVolatile.invokeExact(object, offset, value);
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Comparer-et-échanger un champ objet.
     */
    public static boolean compareAndSwapObject(
            Object object, long offset, Object expected, Object newly) {
        if (compareAndSwapObject == null) {
            throw unavailable("compareAndSwapObject");
        }
        try {
            return (boolean) compareAndSwapObject.invokeExact(object, offset, expected, newly);
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Comparer-et-échanger un champ int.
     */
    public static boolean compareAndSwapInt(
            Object object, long offset, int expected, int newly) {
        if (compareAndSwapInt == null) {
            throw unavailable("compareAndSwapInt");
        }
        try {
            return (boolean) compareAndSwapInt.invokeExact(object, offset, expected, newly);
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Comparer-et-échanger un champ long.
     */
    public static boolean compareAndSwapLong(
            Object object, long offset, long expected, long newly) {
        if (compareAndSwapLong == null) {
            throw unavailable("compareAndSwapLong");
        }
        try {
            return (boolean) compareAndSwapLong.invokeExact(object, offset, expected, newly);
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Ajout atomique à un champ int. Le handle natif manque sur certains runtimes
     * ({@code max-target-r} : API cachée refusée selon le {@code targetSdk}) — le
     * repli est une boucle CAS sur {@code getIntVolatile} et
     * {@code compareAndSwapInt}, eux toujours autorisés ; le déverrouillage lecture
     * des bins d'arbres des maps concurrentes en dépend, il doit rester correct.
     */
    public static int getAndAddInt(Object object, long offset, int delta) {
        if (getAndAddInt != null) {
            try {
                return (int) getAndAddInt.invokeExact(object, offset, delta);
            } catch (Throwable failure) {
                throw new RuntimeException(failure);
            }
        }
        return getAndAddIntPerLoopCase(object, offset, delta);
    }

    /**
     * Boucle CAS d'ajout atomique (repli) : relit volatile, tente l'échange,
     * réessaie tant qu'un autre fil a gagné.
     */
    static int getAndAddIntPerLoopCase(Object object, long offset, int delta) {
        if (getIntVolatile == null || compareAndSwapInt == null) {
            throw unavailable("getAndAddInt");
        }
        while (true) {
            int current;
            try {
                current = (int) getIntVolatile.invokeExact(object, offset);
            } catch (Throwable failure) {
                throw new RuntimeException(failure);
            }
            int following = current + delta;
            try {
                if ((boolean) compareAndSwapInt.invokeExact(object, offset, current, following)) {
                    return current;
                }
            } catch (Throwable failure) {
                throw new RuntimeException(failure);
            }
        }
    }

    /**
     * Décalage mémoire d'un champ (pour les opérations ci-dessus).
     */
    public static long objectFieldOffset(Field field) {
        if (objectFieldOffset == null) {
            throw unavailable("objectFieldOffset");
        }
        try {
            return (long) objectFieldOffset.invokeExact(field);
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Taille d'élément d'un type de tableau.
     */
    public static int arrayIndexScale(Class<?> type) {
        if (arrayIndexScale == null) {
            throw unavailable("arrayIndexScale");
        }
        try {
            return (int) arrayIndexScale.invokeExact(type);
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Décalage de base d'un type de tableau.
     */
    public static int arrayBaseOffset(Class<?> type) {
        if (arrayBaseOffset == null) {
            throw unavailable("arrayBaseOffset");
        }
        try {
            return (int) arrayBaseOffset.invokeExact(type);
        } catch (Throwable failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Copie mémoire brute. Le handle manque sur ART (API cachée — le crash du rapport
     * appareil du 2026-12-09) : repli par {@code System.arraycopy} pour des tableaux
     * de MÊME type, décalages reconvertis en indices par les accès publiés ci-dessus ;
     * sinon échec franc.
     */
    public static void copyMemory(
            Object source, long offsetSource, Object destination, long offsetDestination,
            long bytes) {
        if (copyMemory != null) {
            try {
                copyMemory.invokeExact(source, offsetSource, destination,
                        offsetDestination, bytes);
                return;
            } catch (Throwable failure) {
                throw new RuntimeException(failure);
            }
        }
        copyMemoryPerTables(source, offsetSource, destination, offsetDestination, bytes);
    }

    /**
     * Repli tableau de {@link #copyMemory} : indices retrouvés par base et échelle du
     * type, bornes vérifiées — honnête même pour un appel inattendu.
     */
    static void copyMemoryPerTables(
            Object source, long offsetSource, Object destination, long offsetDestination,
            long bytes) {
        if (source != null && destination != null && source.getClass().isArray()
                && destination.getClass() == source.getClass()) {
            int scale = arrayIndexScale(source.getClass());
            if (scale > 0) {
                long base = arrayBaseOffset(source.getClass());
                long indexSource = (offsetSource - base) / scale;
                long indexDestination = (offsetDestination - base) / scale;
                long elements = bytes / scale;
                int lengthSource = java.lang.reflect.Array.getLength(source);
                int lengthDestination = java.lang.reflect.Array.getLength(destination);
                if (indexSource >= 0 && indexDestination >= 0 && elements >= 0
                        && indexSource + elements <= lengthSource
                        && indexDestination + elements <= lengthDestination) {
                    System.arraycopy(source, (int) indexSource, destination,
                            (int) indexDestination, (int) elements);
                    return;
                }
            }
        }
        throw unavailable("copyMemory");
    }

    /** Message franc d'une primitive indisponible sur ce runtime. */
    private static UnsupportedOperationException unavailable(String name) {
        return new UnsupportedOperationException("sun.misc.Unsafe." + name
                + " n'est pas accessible sur ce runtime (API cachée ou absente)"
                + " — primitive du conteneur Unsafe indisponible");
    }
}

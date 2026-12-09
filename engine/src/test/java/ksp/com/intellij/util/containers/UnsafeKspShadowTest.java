package ksp.com.intellij.util.containers;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de la SECONDE ombre Forge du conteneur {@code Unsafe} — celle du
 * FRONTAL KSP (le paquet RELOCALISÉ {@code ksp.com.intellij...} de
 * symbol-processing-aa-embeddable), correctif v0.4.15 du crash appareil du
 * 2026-12-09 : {@code di:kspDebugKotlin} mourait par
 * {@code java.lang.Error: NoSuchMethodException: copyMemory} — l'initialiseur
 * avide de la classe originale (celle de l'embarquable, relocalisée sous
 * {@code ksp/} par le shading) enveloppait la recherche de l'API cachée
 * {@code sun.misc.Unsafe.copyMemory} dans un {@code Error} qui tuait
 * {@code CoreProgressManager} et tout le frontal. L'ombre v0.2.13 couvrait le
 * paquet du COMPILATEUR ({@code org.jetbrains.kotlin.com.intellij...}), pas
 * celui-ci : le shading le renomme, le correctif ne pouvait pas l'atteindre.
 *
 * <p>La classe testée est celle que le moteur charge DÉSORMAIS (engine.jar
 * précède le jar du frontal sur le classpath) : les suites KSP existantes
 * ({@code ExamplesBuildTest} kotlin-ksp et kotlin-hilt) génèrent donc AUSSI à
 * travers elle — la présente classe couvre ce qu'elles ne peuvent pas : le
 * repli CAS, le repli tableau de {@code copyMemory}, et la preuve d'ordre.</p>
 */
class UnsafeKspShadowTest {

    /** Champ cible (INSTANCE : sun.misc.Unsafe.objectFieldOffset refuse les
     * champs statiques sur les JDK modernes — les appelants réels du jar
     * n'utilisent que des champs d'instance). */
    private volatile int counter;

    private volatile Object witness;

    /** Décalage du champ compteur, par la primitive elle-même. */
    private long offsetCounter() throws Exception {
        Field field = UnsafeKspShadowTest.class.getDeclaredField("counter");
        return Unsafe.objectFieldOffset(field);
    }

    @Test
    void shadowIsWellClazzLoaded() throws Exception {
        // La classe résolue par NOM est la nôtre (marqueur absent de l'originale) :
        // c'est la preuve que l'ombre précède le jar du frontal sur le classpath.
        Class<?> loaded = Class.forName(
                "ksp.com.intellij.util.containers.Unsafe");
        assertSame(Unsafe.class, loaded,
                "l'ombre Forge du frontal doit être la définition retenue sur le"
                        + " classpath de test");
        assertEquals("0.4.15", Unsafe.SHADOW_FORGE);
    }

    @Test
    void comparisonAndExchangeIntFonctionne() throws Exception {
        counter = 41;
        long offset = offsetCounter();
        assertTrue(Unsafe.compareAndSwapInt(this, offset, 41, 42),
                "l'échange depuis la valeur attendue réussit");
        assertEquals(42, counter);
        assertFalse(Unsafe.compareAndSwapInt(this, offset, 41, 0),
                "l'échange depuis une valeur périmée échoue");
        assertEquals(42, counter);
    }

    @Test
    void readAndWritingVolatilesFonctionnent() throws Exception {
        long offset = Unsafe.objectFieldOffset(
                UnsafeKspShadowTest.class.getDeclaredField("witness"));
        Unsafe.putObjectVolatile(this, offset, "a");
        assertEquals("a", Unsafe.getObjectVolatile(this, offset));
    }

    @Test
    void additionAtomicPerHandleAndPerLoopCaseSAccordent() throws Exception {
        long offset = offsetCounter();
        counter = 10;
        assertEquals(10, Unsafe.getAndAddInt(this, offset, 5),
                "l'ajout atomique retourne l'ANCIENNE valeur");
        assertEquals(15, counter);

        // Le repli CAS (chemin ART quand le handle natif est caché) doit s'accorder.
        counter = 100;
        assertEquals(100, Unsafe.getAndAddIntPerLoopCase(this, offset, 7));
        assertEquals(107, counter);
    }

    @Test
    void loopCaseSurvivesAtConcurrencyReal() throws Exception {
        // Huit fils, mille incréments chacun : la boucle CAS ne doit rien perdre.
        int threads = 8;
        int perThread = 1000;
        counter = 0;
        long offset = offsetCounter();
        CountDownLatch departure = new CountDownLatch(1);
        AtomicInteger failures = new AtomicInteger();
        Thread[] stack = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            stack[i] = new Thread(() -> {
                try {
                    departure.await();
                    for (int j = 0; j < perThread; j++) {
                        Unsafe.getAndAddIntPerLoopCase(this, offset, 1);
                    }
                } catch (Exception failure) {
                    failures.incrementAndGet();
                }
            });
            stack[i].start();
        }
        departure.countDown();
        for (Thread thread : stack) {
            thread.join(10000);
        }
        assertEquals(0, failures.get());
        assertEquals(threads * perThread, counter,
                "aucun incrément perdu : la boucle CAS est atomique");
    }

    @Test
    void offsetsOfTablesAreConsistent() {
        int base = Unsafe.arrayBaseOffset(byte[].class);
        int scale = Unsafe.arrayIndexScale(byte[].class);
        assertTrue(base >= 0);
        assertEquals(1, scale, "l'échelle d'un byte[] vaut un octet");
        assertNotEquals(1, Unsafe.arrayIndexScale(long[].class),
                "l'échelle d'un long[] dépasse un octet");
    }

    @Test
    void repliTableOfCopyMemoryCopyExactly() {
        // Le chemin ART : le handle copyMemory vaut null, le repli par System.arraycopy.
        byte[] source = "Forge sur ART".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] destination = new byte[source.length + 4];
        long base = Unsafe.arrayBaseOffset(byte[].class);
        Unsafe.copyMemoryPerTables(source, base + 0, destination, base + 2,
                source.length);
        for (int i = 0; i < source.length; i++) {
            assertEquals(source[i], destination[i + 2],
                    "l'octet " + i + " doit atterrir à l'indice décalé");
        }
        assertEquals(0, destination[0]);
    }
}

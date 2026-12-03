package jo.forge.engine.deps;

import jo.forge.engine.model.DependencyScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du cache de résultat de résolution (décision D-13) : empreinte stable et
 * sensible aux entrées, aller-retour d'écriture/lecture, invalidation par empreinte
 * différente, fichier illisible traité en échec de cache, racines SNAPSHOT
 * non mémorisables.
 */
class ResolutionResultCacheTest {

    @TempDir
    Path temporary;

    private static List<DependencyResolver.RootDependency> roots(String version) {
        return List.of(new DependencyResolver.RootDependency(
                new Coordinate("com.exemple", "bibli", version), DependencyScope.API));
    }

    @Test
    void fingerprintStableAndSensitiveAtEntries() {
        List<String> repositories = List.of("https://repo.exemple/maven2");
        String base = ResolutionResultCache.fingerprint(roots("1.0"), repositories, true, 34,
                ConflictPolicy.NEWEST);
        assertEquals(base, ResolutionResultCache.fingerprint(roots("1.0"), repositories, true,
                34, ConflictPolicy.NEWEST));
        // Version différente, portée différente, cible différente, dépôt différent,
        // médiation différente : autant d'empreintes distinctes.
        assertNotEquals(base, ResolutionResultCache.fingerprint(roots("1.1"), repositories,
                true, 34, ConflictPolicy.NEWEST));
        assertNotEquals(base, ResolutionResultCache.fingerprint(
                List.of(new DependencyResolver.RootDependency(
                        new Coordinate("com.exemple", "bibli", "1.0"),
                        DependencyScope.IMPLEMENTATION)),
                repositories, true, 34, ConflictPolicy.NEWEST));
        assertNotEquals(base, ResolutionResultCache.fingerprint(roots("1.0"), repositories,
                false, 34, ConflictPolicy.NEWEST));
        assertNotEquals(base, ResolutionResultCache.fingerprint(roots("1.0"),
                List.of("https://autre.exemple/maven2"), true, 34,
                ConflictPolicy.NEWEST));
        assertNotEquals(base, ResolutionResultCache.fingerprint(roots("1.0"), repositories,
                true, 34, ConflictPolicy.FAIL_ON_CONFLICT));
    }

    @Test
    void roundTripWritingRead() {
        ResolutionResultCache cache = new ResolutionResultCache(temporary);
        List<ResolutionResultCache.EnteredCached> compile = List.of(
                new ResolutionResultCache.EnteredCached(
                        new Coordinate("com.exemple", "a", "1.0"), "jar"),
                new ResolutionResultCache.EnteredCached(
                        new Coordinate("com.exemple", "b", "2.0"), "aar"));
        cache.write("app", "emp", compile, compile);
        Optional<ResolutionResultCache.Memory> read = cache.read("app", "emp");
        assertTrue(read.isPresent());
        assertEquals(compile, read.get().compile());
        assertEquals(compile, read.get().runtime());
    }

    @Test
    void fingerprintDifferentOrModuleDifferentInvalid() {
        ResolutionResultCache cache = new ResolutionResultCache(temporary);
        List<ResolutionResultCache.EnteredCached> entries = List.of(
                new ResolutionResultCache.EnteredCached(
                        new Coordinate("com.exemple", "a", "1.0"), "jar"));
        cache.write("app", "emp1", entries, entries);
        assertTrue(cache.read("app", "emp1").isPresent());
        assertFalse(cache.read("app", "emp2").isPresent(), "empreinte différente");
        assertFalse(cache.read("autre", "emp1").isPresent(), "module différent");
    }

    @Test
    void fileUnreadableIsFailureOfCacheStepOfBuild() throws Exception {
        ResolutionResultCache cache = new ResolutionResultCache(temporary);
        Files.createDirectories(temporary);
        Files.writeString(temporary.resolve(
                hex("app") + ".json"), "{ceci n'est pas du json");
        assertFalse(cache.read("app", "emp").isPresent());
    }

    @Test
    void rootsSnapshotNoCacheable() {
        assertTrue(ResolutionResultCache.cacheable(roots("1.0.0")));
        assertFalse(ResolutionResultCache.cacheable(roots("1.0.0-SNAPSHOT")));
        assertFalse(ResolutionResultCache.cacheable(List.of(
                new DependencyResolver.RootDependency(
                        new Coordinate("com.exemple", "a", "1.0.0"),
                        DependencyScope.API),
                new DependencyResolver.RootDependency(
                        new Coordinate("com.exemple", "b", "2.0-SNAPSHOT"),
                        DependencyScope.RUNTIME_ONLY))));
    }

    /** Encodage hexadécimal d'un nom de module (même règle que le cache). */
    private static String hex(String module) {
        StringBuilder text = new StringBuilder();
        for (byte octet : module.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            text.append(Character.forDigit((octet >> 4) & 0xF, 16));
            text.append(Character.forDigit(octet & 0xF, 16));
        }
        return text.toString();
    }
}

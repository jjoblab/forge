package jo.forge.engine.deps;

import jo.forge.engine.model.DependencyScope;
import jo.forge.engine.testutil.LocalRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cache négatif et rafraîchissement (constats C1-C2 du rapport d'analyse) :
 * le marqueur « introuvable » est LIÉ à la liste des dépôts (en ajouter un
 * débloque immédiatement), vit 24 heures (l'alignement du moteur de
 * référence), et {@code --refresh-dependencies} l'ignore — chaque absence est
 * re-sondée, chaque artefact en cache re-vérifié.
 */
class NegativeCacheTest {

    @TempDir
    Path temporary;

    private static final Coordinate DEMO = new Coordinate("demo", "lib-a", "1.0");

    /** Un marqueur ne lie que SA liste de dépôts : en ajouter un débloque (C1). */
    @Test
    void markerIsBoundToItsRepositoryList() {
        ResolverCache cache = new ResolverCache(temporary);
        cache.markIntrouvable(DEMO, "pom", List.of("https://repo.maven.apache.org/maven2"));

        assertTrue(cache.markedIntrouvableRecently(DEMO, "pom",
                        List.of("https://repo.maven.apache.org/maven2")),
                "même liste de dépôts : le marqueur tient");
        assertFalse(cache.markedIntrouvableRecently(DEMO, "pom",
                        List.of("https://repo.maven.apache.org/maven2",
                                "https://jitpack.io")),
                "un dépôt AJOUTÉ débloque immédiatement — le marqueur d'une autre "
                        + "liste ne se lit pas");
        assertFalse(cache.markedIntrouvableRecently(DEMO, "pom", List.of()),
                "une liste réduite ne lit pas non plus le marqueur d'avant");
    }

    /** L'ordre des dépôts ne compte pas : une liste réordonnée est la même (C1). */
    @Test
    void markerIgnoresRepositoryOrder() {
        ResolverCache cache = new ResolverCache(temporary);
        cache.markIntrouvable(DEMO, "jar",
                List.of("https://a.exemple.com/maven", "https://b.exemple.com/maven"));
        assertTrue(cache.markedIntrouvableRecently(DEMO, "jar",
                        List.of("https://b.exemple.com/maven", "https://a.exemple.com/maven")),
                "réordonner les dépôts reste la MÊME résolution");
    }

    /** Le marqueur vit 24 heures (C1 : 7 jours laissaient un dépôt ajouté inopérant). */
    @Test
    void markerExpiresAfter24Hours() throws Exception {
        ResolverCache cache = new ResolverCache(temporary);
        cache.markIntrouvable(DEMO, "pom", List.of("https://depot.exemple.com/maven"));
        // Un marqueur écrit « il y a 25 heures » : expiré, on retente.
        Path marker = cache.directoryOf(DEMO).resolve("introuvable-pom");
        String empreinte = Files.readString(marker).split("\n").length >= 2
                ? Files.readString(marker).split("\n")[1] : "";
        Files.writeString(marker,
                Instant.now().minusSeconds(25 * 3600).toEpochMilli() + "\n" + empreinte);
        assertFalse(cache.markedIntrouvableRecently(DEMO, "pom",
                        List.of("https://depot.exemple.com/maven")),
                "un marqueur de plus de 24 h est expiré");
    }

    /** Les marqueurs de l'ancien format (une ligne, sans empreinte) restent lus. */
    @Test
    void legacyMarkerWithoutFingerprintStillHolds() {
        ResolverCache cache = new ResolverCache(temporary);
        cache.markIntrouvable(DEMO, "module");
        assertTrue(cache.markedIntrouvableRecently(DEMO, "module", List.of()),
                "le marqueur hérité (sans empreinte) bloque comme avant");
    }

    /**
     * C1-C2 bout en bout : la dépendance manque, le marqueur se pose ; on la
     * PUBLIE ; sans rafraîchissement le marqueur refuse encore ; AVEC
     * (--refresh-dependencies) la résolution re-sonde et réussit.
     */
    @Test
    void refreshDependenciesReprobesTheMarkedAbsence() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            // Premier passage : la dépendance manque → échec propre, marqueur posé.
            Path racineCache = temporary.resolve("cache");
            try {
                new DependencyResolver(List.of(repository.url()),
                        new ResolverCache(racineCache), false,
                        warning -> { }, false, -1,
                        new ResolutionResultCache(temporary.resolve("résolutions")),
                        null, new DownloadProgress() { })
                        .resolve("app", List.of(new DependencyResolver.RootDependency(
                                DEMO, DependencyScope.IMPLEMENTATION)), ConflictPolicy.NEWEST);
                throw new AssertionError("la dépendance absente doit échouer");
            } catch (ResolverException expected) {
                // La forme honnête de l'absence partout.
            }

            // Elle est publiée entre-temps…
            repository.publishPom(DEMO, "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">"
                    + "<modelVersion>4.0.0</modelVersion>"
                    + "<groupId>demo</groupId><artifactId>lib-a</artifactId>"
                    + "<version>1.0</version></project>");
            repository.publishJar(DEMO, new byte[] {1, 2, 3});

            // …mais la MÊME liste de dépôts reste bloquée par le marqueur récent.
            assertFalse(resolveQuietly(racineCache, repository, false),
                    "sans rafraîchissement, le marqueur récent tient");

            // --refresh-dependencies : le marqueur est ignoré, l'absence re-sondée.
            assertTrue(resolveQuietly(racineCache, repository, true),
                    "avec --refresh-dependencies, la dépendance publiée est trouvée");
        }
    }

    /** Une résolution silencieuse : vrai si elle réussit, faux si elle échoue. */
    private boolean resolveQuietly(Path racineCache, LocalRepository repository,
                                   boolean refresh) {
        try {
            new DependencyResolver(List.of(repository.url()),
                    new ResolverCache(racineCache), false,
                    warning -> { }, false, -1,
                    new ResolutionResultCache(temporary.resolve("résolutions")),
                    null, new DownloadProgress() { }, refresh)
                    .resolve("app", List.of(new DependencyResolver.RootDependency(
                            DEMO, DependencyScope.IMPLEMENTATION)), ConflictPolicy.NEWEST);
            return true;
        } catch (Exception failure) {
            return false;
        }
    }
}

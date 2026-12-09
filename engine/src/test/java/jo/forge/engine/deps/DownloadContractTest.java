package jo.forge.engine.deps;

import jo.forge.engine.model.DependencyScope;
import jo.forge.engine.testutil.LocalRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrat de progression des téléchargements (constats B1-B3 du rapport
 * d'analyse) : chaque transfert est IDENTIFIÉ (id unique, ressource TOUJOURS
 * remplie, coordonnée et dépôt portés), et tout téléchargement DÉBUTÉ a
 * exactement une issue — {@code end} en succès, {@code failed} sinon. La
 * cadence des avancements est bornée dans le TEMPS (B5 : 250 ms), pas en octets.
 */
class DownloadContractTest {

    @TempDir
    Path temporary;

    /** Une progression qui enregistre TOUT, ids compris. */
    private static final class ContractSaved implements DownloadProgress {

        // Les vagues parallèles (rapport v0.4.12) émettent depuis PLUSIEURS
        // fils : l'enregistreur du contrat doit être thread-safe — le run
        // main du 2026-12-09 a perdu des fins de téléchargement sur des
        // ArrayList nues (le même commit passait sur le run du tag : course).
        final List<String> events = java.util.Collections.synchronizedList(
                new ArrayList<>());
        final List<Long> started = java.util.Collections.synchronizedList(
                new ArrayList<>());
        final List<Long> ended = java.util.Collections.synchronizedList(
                new ArrayList<>());
        final List<Long> failedIds = java.util.Collections.synchronizedList(
                new ArrayList<>());

        @Override
        public void start(Download download) {
            started.add(download.id());
            events.add("début " + download.id() + " " + download.resource()
                    + " coord=" + download.coordinate()
                    + " dépôt=" + download.repository());
        }

        @Override
        public void ahead(Download download, long read) {
            events.add("avance " + download.id() + " " + download.resource()
                    + " " + read + "/" + download.totalExpected());
        }

        @Override
        public void end(Download download, long bytes) {
            ended.add(download.id());
            events.add("fin " + download.id() + " " + download.resource());
        }

        @Override
        public void failed(Download download, long read, String cause) {
            failedIds.add(download.id());
            events.add("échec " + download.id() + " " + download.resource()
                    + " cause=" + cause);
        }
    }

    private DependencyResolver resolverOf(LocalRepository repository,
                                          DownloadProgress progress) {
        return new DependencyResolver(List.of(repository.url()),
                new ResolverCache(temporary.resolve("cache")), false,
                warning -> { }, false, -1,
                new ResolutionResultCache(temporary.resolve("résolutions")),
                null, progress);
    }

    /**
     * B1-B2 : chaque événement porte sa ressource remplie, sa coordonnée et son
     * dépôt ; les ids des téléchargements sont uniques — deux transferts
     * parallèles (app et core) se rattachent sans ambiguïté.
     */
    @Test
    void chaqueTelechargementIdentifiedByResourceCoordinateAndId() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, a, pomOf("demo", "lib-a", "1.0", null));
            publish(repository, b, pomOf("demo", "lib-b", "1.0", null));
            repository.publishJar(a, new byte[] {1, 2, 3});
            repository.publishJar(b, new byte[] {4, 5, 6});

            ContractSaved progress = new ContractSaved();
            resolverOf(repository, progress).resolve("app",
                    List.of(new DependencyResolver.RootDependency(a,
                                    DependencyScope.IMPLEMENTATION),
                            new DependencyResolver.RootDependency(b,
                                    DependencyScope.IMPLEMENTATION)),
                    ConflictPolicy.NEWEST);

            assertFalse(progress.started.isEmpty(), "des téléchargements ont eu lieu");
            Set<Long> ids = new HashSet<>(progress.started);
            assertEquals(progress.started.size(), ids.size(),
                    "chaque téléchargement a un id UNIQUE : " + progress.events);
            for (String event : progress.events) {
                assertFalse(event.contains("null"), "aucun champ vide : " + event);
            }
            assertTrue(progress.events.stream()
                            .anyMatch(e -> e.contains("coord=demo:lib-a:1.0")),
                    "la coordonnée accompagne le transfert : " + progress.events);
            assertTrue(progress.events.stream()
                            .anyMatch(e -> e.contains("dépôt=http://127.0.0.1")),
                    "le dépôt est rempli (URL du dépôt d'origine) : "
                            + progress.events);
            // Chaque début a SON issue (B3) : started = ended + failed.
            assertEquals(progress.started.size(),
                    progress.ended.size() + progress.failedIds.size(),
                    "tout téléchargement débuté est clos : " + progress.events);
        }
    }

    /**
     * B3 : intégrité refusée — le téléchargement qui DÉBUTE puis échoue émet
     * {@code failed} avec sa cause ; plus jamais de barre orpheline.
     */
    @Test
    void sumRefusedEmitsFailedWithCause() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            publish(repository, a, pomOf("demo", "lib-a", "1.0",
                    dependency("demo", "lib-b", "1.0", null)));
            repository.publishJar(a, new byte[] {1, 2, 3});
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, b, pomOf("demo", "lib-b", "1.0", null));
            repository.publishJar(b, new byte[] {4, 5, 6, 4});
            repository.corrompreSumJar(b);

            ContractSaved progress = new ContractSaved();
            assertThrows(ResolverException.class, () ->
                    resolverOf(repository, progress).resolve("app",
                            List.of(new DependencyResolver.RootDependency(a,
                                    DependencyScope.IMPLEMENTATION)),
                            ConflictPolicy.NEWEST),
                    "la somme fausse échoue la résolution");

            assertFalse(progress.failedIds.isEmpty(),
                    "l'échec est un ÉVÉNEMENT, pas un silence : " + progress.events);
            assertTrue(progress.events.stream().anyMatch(e ->
                            e.startsWith("échec ") && e.contains("cause=Intégrité refusée")),
                    "la cause dit le refus d'intégrité : " + progress.events);
            // Le POM (somme juste) est clos en succès ; le jar, en échec.
            assertEquals(progress.started.size(),
                    progress.ended.size() + progress.failedIds.size(),
                    "tout début a exactement une issue : " + progress.events);
        }
    }

    private static void publish(LocalRepository repository, Coordinate c, String pomXml) {
        repository.publishPom(c, pomXml);
    }

    private static String pomOf(String group, String artifact, String version,
                                String dependencyXml) {
        return "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">"
                + "<modelVersion>4.0.0</modelVersion>"
                + "<groupId>" + group + "</groupId>"
                + "<artifactId>" + artifact + "</artifactId>"
                + "<version>" + version + "</version>"
                + (dependencyXml == null ? "" : "<dependencies>" + dependencyXml + "</dependencies>")
                + "</project>";
    }

    private static String dependency(String group, String artifact, String version,
                                     String scope) {
        return "<dependency><groupId>" + group + "</groupId>"
                + "<artifactId>" + artifact + "</artifactId>"
                + "<version>" + version + "</version>"
                + (scope == null ? "" : "<scope>" + scope + "</scope>")
                + "</dependency>";
    }
}

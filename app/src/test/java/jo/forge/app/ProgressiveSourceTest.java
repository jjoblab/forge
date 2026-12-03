package jo.forge.app;

import jo.forge.setup.download.CancellationToken;
import jo.forge.setup.download.Downloader;
import jo.forge.setup.install.ComponentSource;
import jo.forge.setup.manifest.ComponentManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests de la progression globale de l'installation : les octets des composants
 * terminés s'additionnent, la progression ne recule jamais, le total annoncé est la
 * somme des tailles des composants applicables.
 */
class ProgressiveSourceTest {

    @TempDir
    Path temporary;

    /** Source factice : chaque octet du composant est « reçu » d'un bloc. */
    private static final class SourceFake implements ComponentSource {
        private final Path directory;

        private SourceFake(Path directory) {
            this.directory = directory;
        }

        @Override
        public Path fetch(ComponentManifest component, Downloader.ProgressListener progress,
                          CancellationToken cancel) {
            try {
                Path archive = directory.resolve(component.id() + ".zip");
                Files.write(archive, new byte[(int) component.size()]);
                if (progress != null) {
                    progress.onProgress(component.size(), component.size());
                }
                return archive;
            } catch (IOException ioError) {
                throw new IllegalStateException(ioError);
            }
        }
    }

    private static ComponentManifest component(String id, long size) {
        return new ComponentManifest(id, "0.2.0", size, "a".repeat(64),
                List.of("https://exemple.fr/" + id + ".zip"), List.of("all"), 1,
                List.of());
    }

    @Test
    void progressGlobaleCumuleComponentsFinished() throws IOException {
        List<ComponentManifest> components = List.of(
                component("engine-core", 100), component("java-compiler", 300));
        List<long[]> reports = new ArrayList<>();
        Files.createDirectories(temporary);
        ProgressiveSource source = new ProgressiveSource(
                new SourceFake(temporary), components,
                (received, total) -> reports.add(new long[]{received, total}));

        source.fetch(components.get(0), null, new CancellationToken());
        source.fetch(components.get(1), null, new CancellationToken());

        // Deux rapports par composant : les octets reçus, puis le composant compté
        // complet (utile quand une archive est validée d'emblée, reprise incluse).
        assertEquals(4, reports.size());
        assertEquals(100, reports.get(0)[0]);
        assertEquals(400, reports.get(0)[1], "total global = somme des tailles");
        assertEquals(100, reports.get(1)[0], "composant 1 complet : 100 octets");
        assertEquals(400, reports.get(2)[0], "composant 2 : octets reçus cumulés");
        assertEquals(400, reports.get(3)[0], "composant 2 complet : 400 octets");
        assertEquals(400, reports.get(3)[1]);
    }

    @Test
    void componentsInCacheExcludedOfTotalAnnounced() throws IOException {
        // v0.2.9 : platform-34 est en cache local — il ne traverse pas le réseau,
        // le total annoncé ne compte que ce qui sera réellement téléchargé.
        List<ComponentManifest> components = List.of(
                component("engine-core", 100), component("platform-34", 900));
        List<long[]> reports = new ArrayList<>();
        Files.createDirectories(temporary);
        ProgressiveSource source = new ProgressiveSource(
                new SourceFake(temporary), components,
                java.util.Set.of("platform-34"),
                (received, total) -> reports.add(new long[]{received, total}));

        // Seul engine-core est demandé (le cache sert platform-34).
        source.fetch(components.get(0), null, new CancellationToken());

        assertEquals(100, reports.get(reports.size() - 1)[0]);
        assertEquals(100, reports.get(reports.size() - 1)[1],
                "le total global exclut les composants servis par le cache");
    }

    @Test
    void listenerNoneAcceptedWithoutFailure() throws IOException {
        List<ComponentManifest> components = List.of(component("engine-core", 50));
        Files.createDirectories(temporary);
        ProgressiveSource source = new ProgressiveSource(
                new SourceFake(temporary), components, null);
        assertEquals(temporary.resolve("engine-core.zip"),
                source.fetch(components.get(0), null, new CancellationToken()));
    }
}

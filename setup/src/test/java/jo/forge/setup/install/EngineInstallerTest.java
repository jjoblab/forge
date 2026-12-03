package jo.forge.setup.install;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jo.forge.setup.download.CancellationToken;
import jo.forge.setup.download.Downloader;
import jo.forge.setup.download.InstallCancelledException;
import jo.forge.setup.download.InstallException;
import jo.forge.setup.manifest.ComponentManifest;
import jo.forge.setup.manifest.EngineManifest;
import jo.forge.setup.manifest.ContentFingerprint;
import jo.forge.setup.util.Files2;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de l'installateur : installation complète, ordre des dépendances, atomicité,
 * mise à jour, corruption + réparation, désinstallation, installation interrompue
 * puis reprise (vrai serveur HTTP local), installation hors ligne.
 */
class EngineInstallerTest {

    @TempDir
    Path tempDir;

    private ForgeHome home;
    private Path packagesDir;
    private HttpServer server;

    @BeforeEach
    void prepare() throws IOException {
        home = new ForgeHome(tempDir.resolve("forge"));
        packagesDir = tempDir.resolve("paquets");
        Files.createDirectories(packagesDir);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    // ---- Fabriques ----------------------------------------------------------

    /**
     * Construit une archive de composant sur disque et retourne sa description
     * (sans empreinte : manifestes antérieurs à v0.2.9).
     */
    private ComponentManifest componentLocal(String id, String version,
                                             List<String> depends, String... files)
            throws IOException {
        return component(id, version, depends, null, files);
    }

    /**
     * Construit une archive de composant AVEC empreinte de contenu (manifestes
     * v0.2.9+) — la même archive donne la même empreinte (réutilisation).
     */
    private ComponentManifest componentWithFingerprint(String id, String version,
                                                     List<String> depends,
                                                     String... files)
            throws IOException {
        return component(id, version, depends, "", files);
    }

    private ComponentManifest component(String id, String version, List<String> depends,
                                         String fingerprintOrNull, String... files)
            throws IOException {
        Path archive = packagesDir.resolve(id + "-" + version + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (String file : files) {
                zip.putNextEntry(new ZipEntry(file));
                zip.write(("contenu de " + file).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return new ComponentManifest(id, version, Files.size(archive),
                Files2.sha256(archive),
                List.of("http://127.0.0.1:" + server.getAddress().getPort() + "/" + id),
                List.of("all"), 1, depends,
                fingerprintOrNull == null ? null : ContentFingerprint.ofArchive(archive));
    }

    /** Source qui compte ses téléchargements (économie de données). */
    private static final class SourceCounted implements ComponentSource {
        private final ComponentSource delegate;
        final List<String> downloaded = new ArrayList<>();

        SourceCounted(ComponentSource delegate) {
            this.delegate = delegate;
        }

        @Override
        public Path fetch(ComponentManifest component, Downloader.ProgressListener progress,
                         CancellationToken cancel) {
            downloaded.add(component.id());
            return delegate.fetch(component, progress, cancel);
        }
    }

    private EngineManifest manifest(String version, List<ComponentManifest> components) {
        return new EngineManifest(1, version, 1, "2026-11-20T00:00:00Z", components);
    }

    private EngineInstaller installerLocal() {
        return new EngineInstaller(home,
                new ComponentSource.LocalDirectory(packagesDir), new ArchiveExtractor());
    }

    // ---- Scénarios ----------------------------------------------------------

    @Test
    void installationCompleteWithDependenciesInOrder() throws IOException {
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar", "lib/ecj.jar");
        ComponentManifest platform = componentLocal("platform-34", "1.0.0",
                List.of("engine-core"), "android-34.jar");
        InstalledState state = installerLocal().install(
                manifest("0.1.0", List.of(platform, core)), "arm64-v8a", null,
                new CancellationToken()).state();

        assertEquals("0.1.0", state.engineVersion());
        // engine-core (dépendance) précède platform-34 dans l'état installé.
        assertEquals("engine-core", state.components().get(0).id());
        assertEquals("platform-34", state.components().get(1).id());

        Path engine = home.engineDir("0.1.0");
        assertTrue(Files.exists(engine.resolve("engine.jar")));
        assertTrue(Files.exists(engine.resolve("android-34.jar")));

        // Lecture seule posée (exigence ART pour le code chargé).
        assertFalse(engine.resolve("engine.jar").toFile().canWrite(),
                "les fichiers du moteur doivent être en lecture seule");

        // Vérification d'intégrité : rien d'altéré.
        assertTrue(installerLocal().verify().isEmpty());

        // Pas d'archive ni de staging résiduel.
        assertFalse(Files.exists(home.downloads()), "les archives sont purgées");
        try (var paths = Files.list(home.engines())) {
            assertTrue(paths.filter(p -> p.getFileName().toString()
                            .startsWith(".staging")).findAny().isEmpty(),
                    "aucun staging résiduel");
        }
    }

    @Test
    void failureOfAeDependencyLeavesStateIntact() throws IOException {
        // engine-core valide, platform corrompue : somme ne correspondra pas.
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        ComponentManifest platform = componentLocal("platform-34", "1.0.0",
                List.of("engine-core"), "android-34.jar");
        // Altération de l'archive locale après calcul de la somme.
        Path archive = packagesDir.resolve("platform-34-1.0.0.zip");
        Files.write(archive, "contenu falsifié".getBytes(StandardCharsets.UTF_8));

        assertThrows(InstallException.class, () -> installerLocal().install(
                manifest("0.1.0", List.of(platform, core)), "arm64-v8a", null,
                new CancellationToken()));
        assertNull(installerLocal().currentState(),
                "aucun état ne doit exister après échec");
        assertFalse(Files.exists(home.engineDir("0.1.0")),
                "aucun moteur ne doit être visible après échec");
    }

    @Test
    void archiveWhoseFingerprintDivergesOfManifestRefused() throws IOException {
        // Régression v0.2.20 (rapport appareil v0.2.19) : la chaîne de publication
        // signait pour kotlin-compiler une empreinte de contenu SANS le jar du
        // plugin Compose tandis que l'archive publiée le portait. Un appareil sans
        // cache échouait sur la somme ; un appareil AVEC cache servait
        // silencieusement le contenu périmé — plugin jamais installé, bouton
        // Réparer impuissant. Ici la SOMME est honnête mais l'EMPREINTE ment :
        // l'installateur doit refuser nommément, AVANT extraction, état intact.
        Path archive = packagesDir.resolve("kotlin-compiler-0.2.20.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("lib/kotlin-compiler.jar"));
            zip.write("dex du compilateur".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("lib/compose-compiler.jar"));
            zip.write("dex du plugin".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        // Le contenu périmé : l'archive sans le plugin, celle que l'empreinte des
        // manifestes v0.2.15–v0.2.19 décrivait.
        Path expired = packagesDir.resolve("kotlin-compiler-perime.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(expired))) {
            zip.putNextEntry(new ZipEntry("lib/kotlin-compiler.jar"));
            zip.write("dex du compilateur".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        ComponentManifest lying = new ComponentManifest("kotlin-compiler", "0.2.20",
                Files.size(archive), Files2.sha256(archive),
                List.of("http://127.0.0.1:" + server.getAddress().getPort()
                        + "/kotlin-compiler"),
                List.of("all"), 1, List.of(), ContentFingerprint.ofArchive(expired));

        EngineInstaller installer = installerLocal();
        InstallException refusal = assertThrows(InstallException.class,
                () -> installer.install(manifest("0.2.20", List.of(lying)),
                        "arm64-v8a", null, new CancellationToken()));
        assertTrue(refusal.getMessage().contains("empreinte"),
                "le refus nomme l'empreinte : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("kotlin-compiler"),
                "le refus nomme le composant : " + refusal.getMessage());
        assertNull(installer.currentState(), "aucun état après refus");
        assertFalse(Files.exists(home.engineDir("0.2.20")),
                "aucun moteur visible après refus");
    }

    @Test
    void updateReplacesLancienEngine() throws IOException {
        ComponentManifest v1 = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        installerLocal().install(manifest("0.1.0", List.of(v1)), "arm64-v8a", null,
                new CancellationToken());

        ComponentManifest v2 = componentLocal("engine-core", "0.2.0", List.of(),
                "engine.jar", "lib/nouveaute.jar");
        InstalledState state = installerLocal().install(
                manifest("0.2.0", List.of(v2)), "arm64-v8a", null,
                new CancellationToken()).state();

        assertEquals("0.2.0", state.engineVersion());
        assertFalse(Files.exists(home.engineDir("0.1.0")),
                "l'ancien moteur est supprimé après la mise à jour");
        assertTrue(Files.exists(home.engineDir("0.2.0").resolve("lib/nouveaute.jar")));
    }

    @Test
    void corruptionDetectedThenRepair() throws IOException {
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        EngineInstaller installer = installerLocal();
        installer.install(manifest("0.1.0", List.of(core)), "arm64-v8a", null,
                new CancellationToken());

        // Falsification d'un fichier du moteur installé (droits réactivés pour le test).
        Path file = home.engineDir("0.1.0").resolve("engine.jar");
        file.toFile().setWritable(true);
        Files.write(file, "code falsifié".getBytes(StandardCharsets.UTF_8));

        List<String> altered = installer.verify();
        assertEquals(1, altered.size(), "la corruption doit être détectée");

        // Réparation : réinstallation complète de la même version.
        installer.install(manifest("0.1.0", List.of(core)), "arm64-v8a", null,
                new CancellationToken());
        assertTrue(installer.verify().isEmpty(), "après réparation, tout est sain");
    }

    @Test
    void uninstall() throws IOException {
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        EngineInstaller installer = installerLocal();
        installer.install(manifest("0.1.0", List.of(core)), "arm64-v8a", null,
                new CancellationToken());

        assertTrue(installer.uninstall());
        assertNull(installer.currentState());
        assertFalse(Files.exists(home.engineDir("0.1.0")));
        assertFalse(installer.uninstall(), "une seconde désinstallation ne fait rien");
    }

    @Test
    void installationInterruptedThenResume() throws IOException {
        // Le serveur servira exactement les octets de cette archive.
        Path archiveZip = tempDir.resolve("engine.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archiveZip))) {
            zip.putNextEntry(new ZipEntry("engine.jar"));
            zip.write(new byte[8192]);
            zip.closeEntry();
        }
        final byte[] contenu = Files.readAllBytes(archiveZip);

        // Requête 1 : corps annoncé complet, coupure à 4 096 octets → l'installation
        // échoue proprement ; appel suivant : reprise Range puis installation complète.
        AtomicInteger state = new AtomicInteger(0);
        server.createContext("/engine-core", exchange -> {
            String range = exchange.getRequestHeaders().getFirst("Range");
            int call = state.getAndIncrement();
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            if (range == null && call == 0) {
                // Annonce la taille complète puis coupe à mi-corps (vrai arrêt réseau).
                exchange.sendResponseHeaders(200, contenu.length);
                try (OutputStream exited = exchange.getResponseBody()) {
                    exited.write(contenu, 0, 4096);
                    exited.flush();
                }
                exchange.close();
                return;
            }
            long start = range == null ? 0
                    : Long.parseLong(range.substring("bytes=".length()).replace("-", ""));
            if (range != null) {
                exchange.getResponseHeaders().set("Content-Range",
                        "bytes " + start + "-" + (contenu.length - 1) + "/" + contenu.length);
            }
            exchange.sendResponseHeaders(range == null ? 200 : 206,
                    contenu.length - start);
            try (OutputStream exited = exchange.getResponseBody()) {
                exited.write(contenu, (int) start, (int) (contenu.length - start));
            }
        });

        ComponentManifest component = new ComponentManifest("engine-core", "0.1.0",
                contenu.length, Files2.sha256(archiveZip),
                List.of("http://127.0.0.1:" + server.getAddress().getPort()
                        + "/engine-core"), List.of("all"), 1, List.of());

        Downloader downloader = new Downloader(home.downloads(),
                java.util.Set.of("http", "https"));
        EngineInstaller installer = new EngineInstaller(home,
                new ComponentSource.Network(downloader), new ArchiveExtractor());

        // Première tentative : coupure réseau à mi-téléchargement → échec propre,
        // aucun moteur visible, partiel conservé.
        assertThrows(InstallException.class, () -> installer.install(
                manifest("0.1.0", List.of(component)), "arm64-v8a", null,
                new CancellationToken()));
        assertNull(installer.currentState());
        assertTrue(Files.exists(home.downloads().resolve("engine-core-0.1.0.zip.part")),
                "le partiel est conservé pour la reprise");

        // Seconde tentative : reprise (Range bytes=4096-) puis installation complète.
        installer.install(manifest("0.1.0", List.of(component)), "arm64-v8a", null,
                new CancellationToken());
        assertNotNull(installer.currentState());
        assertTrue(installer.verify().isEmpty());
        assertEquals(2, state.get(), "la reprise ne repart pas de zéro");
    }

    @Test
    void cancellationDuringLinstallation() throws IOException {
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        CancellationToken token = new CancellationToken();
        token.cancel();
        assertThrows(InstallCancelledException.class, () -> installerLocal().install(
                manifest("0.1.0", List.of(core)), "arm64-v8a", null, token));
        assertNull(installerLocal().currentState());
    }

    @Test
    void filterAbiRespects() throws IOException {
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        // Composant aapt2 pour une autre ABI : ne doit pas être installé.
        Path archive = packagesDir.resolve("aapt2-x86_64-1.0.0.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("bin/aapt2"));
            zip.write("binaire".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        ComponentManifest aapt2X86 = new ComponentManifest("aapt2-x86_64", "1.0.0",
                Files.size(archive), Files2.sha256(archive), List.of("https://x.fr/a"),
                List.of("x86_64"), 1, List.of());

        InstalledState state = installerLocal().install(
                manifest("0.1.0", List.of(core, aapt2X86)), "arm64-v8a", null,
                new CancellationToken()).state();
        assertNull(state.component("aapt2-x86_64"),
                "le composant d'une autre ABI n'est pas installé");
        assertFalse(Files.exists(home.engineDir("0.1.0").resolve("bin/aapt2")));
    }

    @Test
    void updateWithoutRedownloadComponentsUnchanged() throws IOException {
        // v1 : deux composants AVEC empreinte (manifeste v0.2.9+).
        ComponentManifest coreV1 = componentWithFingerprint("engine-core", "0.1.0",
                List.of(), "engine.jar");
        ComponentManifest platform = componentWithFingerprint("platform-34", "34.0.0",
                List.of("engine-core"), "components/platform-34/android.jar");
        SourceCounted source = new SourceCounted(
                new ComponentSource.LocalDirectory(packagesDir));
        EngineInstaller installer = new EngineInstaller(home, source,
                new ArchiveExtractor());
        installer.install(manifest("0.1.0", List.of(coreV1, platform)),
                "arm64-v8a", null, new CancellationToken());
        assertEquals(List.of("engine-core", "platform-34"), source.downloaded,
                "la première installation télécharge tout");

        // v2 : le moteur change, la plate-forme est IDENTIQUE (même archive).
        ComponentManifest coreV2 = componentWithFingerprint("engine-core", "0.2.0",
                List.of(), "engine.jar", "lib/nouveaute.jar");
        EngineInstaller.ResultInstallation result = installer.install(
                manifest("0.2.0", List.of(coreV2, platform)),
                "arm64-v8a", null, new CancellationToken());

        assertEquals(List.of("platform-34"), result.componentsReused(),
                "la plate-forme inchangée est servie par le cache");
        assertEquals(3, source.downloaded.size(),
                "seul le nouveau moteur est téléchargé");
        assertEquals(platform.size(), result.bytesAvoided(),
                "les octets évités valent la taille du composant réutilisé");
        assertTrue(installer.verify().isEmpty(),
                "le moteur assemblé depuis le cache est intègre");
        assertFalse(Files.exists(home.engineDir("0.1.0")), "l'ancien moteur part");
    }

    @Test
    void bootstrapSinceEngineWithoutFingerprint() throws IOException {
        // Génération v0.2.8 : manifeste SANS empreinte (les composants sont alors
        // toujours téléchargés, même identiques).
        ComponentManifest coreOld = componentLocal("engine-core", "0.2.8",
                List.of(), "engine.jar");
        ComponentManifest platformOld = componentLocal("platform-34", "0.2.8",
                List.of("engine-core"), "components/platform-34/android.jar");
        SourceCounted source = new SourceCounted(
                new ComponentSource.LocalDirectory(packagesDir));
        EngineInstaller installer = new EngineInstaller(home, source,
                new ArchiveExtractor());
        installer.install(
                manifest("0.2.8", List.of(coreOld, platformOld)),
                "arm64-v8a", null, new CancellationToken());

        // Génération v0.2.9 : empreintes au manifeste, MÊME contenu de plate-forme
        // (fichiers identiques → même empreinte que l'état installé).
        ComponentManifest coreBrandnew = componentWithFingerprint("engine-core", "0.2.9",
                List.of(), "engine.jar", "lib/nouveaute.jar");
        ComponentManifest platformBrandnew = componentWithFingerprint("platform-34",
                "34.0.0.abcdef01", List.of("engine-core"),
                "components/platform-34/android.jar");
        EngineInstaller.ResultInstallation result = installer.install(
                manifest("0.2.9", List.of(coreBrandnew, platformBrandnew)),
                "arm64-v8a", null, new CancellationToken());

        // La plate-forme a été AMORCÉE depuis le moteur 0.2.8 : aucun octet réseau.
        assertEquals(List.of("platform-34"), result.componentsReused());
        assertEquals(3, source.downloaded.size(),
                "seul engine-core a été re-téléchargé (2 installs + 1 moteur)");
        assertTrue(installer.verify().isEmpty());
    }

    @Test
    void cacheAlteredRedownloadsAndRepairs() throws IOException {
        ComponentManifest core = componentWithFingerprint("engine-core", "0.1.0",
                List.of(), "engine.jar");
        SourceCounted source = new SourceCounted(
                new ComponentSource.LocalDirectory(packagesDir));
        EngineInstaller installer = new EngineInstaller(home, source,
                new ArchiveExtractor());
        installer.install(manifest("0.1.0", List.of(core)),
                "arm64-v8a", null, new CancellationToken());

        // Désinstallation : le moteur part, l'ÉTAT part, le cache RESTE (c'est son
        // but) — l'amorçage ne pourra donc pas masquer l'altération qui suit.
        installer.uninstall();

        // Altération du fichier caché : l'entrée ne doit plus être servie.
        Path fileHidden = home.cacheComponents()
                .resolve(core.fingerprint()).resolve("contenu").resolve("engine.jar");
        assertTrue(Files.isRegularFile(fileHidden), "le composant est en cache");
        fileHidden.toFile().setWritable(true, true);
        Files.write(fileHidden, "falsifié".getBytes(StandardCharsets.UTF_8));
        assertFalse(installer.componentInCache(core),
                "une entrée altérée n'est plus réutilisable");

        // L'installation re-télécharge le composant altéré et répare le cache :
        // un cache douteux ne doit JAMAIS contaminer le moteur installé.
        ComponentManifest sameContenu = componentWithFingerprint("engine-core", "0.2.0",
                List.of(), "engine.jar");
        EngineInstaller.ResultInstallation result = installer.install(
                manifest("0.2.0", List.of(sameContenu)), "arm64-v8a", null,
                new CancellationToken());
        assertTrue(result.componentsReused().isEmpty(),
                "rien n'est réutilisé depuis une entrée altérée");
        assertEquals(2, source.downloaded.size(),
                "le composant altéré a été re-téléchargé");
        assertTrue(installer.componentInCache(sameContenu),
                "le composant re-téléchargé a repeuplé le cache");
        assertTrue(installer.verify().isEmpty());
    }

    @Test
    void repairCompleteWithoutNetwork() throws IOException {
        // Installation initiale (remplit le cache)…
        ComponentManifest core = componentWithFingerprint("engine-core", "0.1.0",
                List.of(), "engine.jar");
        ComponentManifest platform = componentWithFingerprint("platform-34", "34.0.0",
                List.of("engine-core"), "components/platform-34/android.jar");
        EngineInstaller installer = installerLocal();
        installer.install(manifest("0.1.0", List.of(core, platform)),
                "arm64-v8a", null, new CancellationToken());

        // …puis RÉPARATION (même version) avec une source qui échoue toujours :
        // le cache couvre tout, aucun réseau n'est nécessaire.
        ComponentSource sourceDead = (component, progress, cancel) -> {
            throw new InstallException("réseau coupé : " + component.id());
        };
        EngineInstaller offline = new EngineInstaller(home, sourceDead,
                new ArchiveExtractor());
        EngineInstaller.ResultInstallation result = offline.install(
                manifest("0.1.0", List.of(platform, core)), "arm64-v8a", null,
                new CancellationToken());

        assertEquals(List.of("engine-core", "platform-34"),
                result.componentsReused(), "tout vient du cache");
        assertEquals(core.size() + platform.size(), result.bytesAvoided());
        assertTrue(offline.verify().isEmpty(), "le moteur réparé est intègre");
    }

    @Test
    void uninstallKeptCacheAndPurgeRemoved() throws IOException {
        ComponentManifest core = componentWithFingerprint("engine-core", "0.1.0",
                List.of(), "engine.jar");
        EngineInstaller installer = installerLocal();
        installer.install(manifest("0.1.0", List.of(core)),
                "arm64-v8a", null, new CancellationToken());

        installer.uninstall();
        assertTrue(installer.componentInCache(core),
                "la désinstallation ne touche pas au cache (économie conservée)");
        assertTrue(installer.sizeCache() > 0);

        assertTrue(installer.purgeCache());
        assertFalse(installer.componentInCache(core),
                "après purge, le composant n'est plus en cache");
        assertEquals(0, installer.sizeCache());
    }

    /**
     * Constat M-1 : une réinstallation tuée entre la mise à l'écart de l'ancien
     * moteur ({@code .old-<uuid>}) et l'arrivée du nouveau laissait l'état pointer
     * sur un répertoire ABSENT — plus de moteur, sans retour arrière. Le démarrage
     * rétablit désormais l'ancien automatiquement.
     */
    @Test
    void reinstallInterruptedRepairedAtStartup() throws IOException {
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        EngineInstaller installer = installerLocal();
        installer.install(manifest("0.1.0", List.of(core)),
                "all", null, new CancellationToken());
        Path engine = home.engineDir("0.1.0");

        // Simuler le meurtre : l'ancien moteur mis à l'écart, jamais remplacé.
        Path gap = home.engines().resolve(".old-simulé");
        Files.move(engine, gap);
        assertFalse(Files.exists(engine), "précondition : le moteur est absent");

        assertTrue(installer.restoreIfInterrupted(),
                "l'ancien moteur doit être rétabli");
        assertTrue(Files.exists(engine), "le moteur est de retour à sa place");
        assertTrue(installer.verify().isEmpty(), "le moteur rétabli est sain");
        assertFalse(Files.exists(gap), "la mise à l'écart est consommée");
    }

    /**
     * Constat M-1 : les préparations ({@code .staging-*}) et mises à l'écart
     * ({@code .old-*}) orphelines d'installations mortes avant le basculement
     * d'état sont purgées au démarrage — et un moteur sain en place n'est jamais
     * touché par ce nettoyage.
     */
    @Test
    void interruptedOrphelinsPurgedAtStartup() throws IOException {
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        EngineInstaller installer = installerLocal();
        installer.install(manifest("0.1.0", List.of(core)),
                "all", null, new CancellationToken());

        Path staging = home.engines().resolve(".staging-orphelin");
        Path old = home.engines().resolve(".old-orphelin");
        Files.createDirectories(staging);
        Files.createDirectories(old);
        Files.writeString(staging.resolve("bidule"), "restes");

        assertFalse(installer.restoreIfInterrupted(),
                "un moteur en place n'a rien à rétablir");
        assertFalse(Files.exists(staging), "le staging orphelin est purgé");
        assertFalse(Files.exists(old), "le .old orphelin est purgé");
        assertTrue(installer.verify().isEmpty(), "le moteur en place est intact");
    }

    /**
     * Constat M-2 : un manifeste signé mais ANCIEN — rejoué par un miroir périmé ou
     * un canal compromis — est refusé dès qu'une séquence plus récente est installée.
     * La réparation (même séquence) et la mise à jour (plus récente) passent ; un
     * manifeste sans séquence est refusé quand le recul devient indéterminable.
     */
    @Test
    void rejeuOfManifestOldRefusedAntiRollback() throws IOException {
        ComponentManifest core = componentLocal("engine-core", "0.1.0", List.of(),
                "engine.jar");
        EngineInstaller installer = installerLocal();

        // État antérieur au mécanisme (séquence 0) : rien n'est refusé.
        installer.install(manifest("0.1.0", List.of(core)),
                "all", null, new CancellationToken());
        assertNull(installer.refusalAntiRollback(
                new EngineManifest(1, "0.2.0", 1, "date", List.of(core))),
                "sans verrou posé, aucun refus");

        // Installation séquencée : le verrou est mémorisé dans l'état.
        installer.install(new EngineManifest(1, "0.2.0", 1, "date",
                List.of(core), 42), "all", null, new CancellationToken());
        assertEquals(42, installer.currentState().lastSequence(),
                "la séquence installée est mémorisée");

        // Rejeu d'un manifeste plus ancien : refusé.
        assertNotNull(installer.refusalAntiRollback(new EngineManifest(1, "0.3.0", 1,
                "date", List.of(core), 41)), "le recul est refusé");
        // Manifeste sans séquence : refusé aussi (recul indéterminable).
        assertNotNull(installer.refusalAntiRollback(
                new EngineManifest(1, "0.3.0", 1, "date", List.of(core))),
                "sans séquence, le recul est indéterminable : refusé");
        // Réinstallation de la MÊME séquence (réparation) : acceptée.
        assertNull(installer.refusalAntiRollback(new EngineManifest(1, "0.2.0", 1,
                "date", List.of(core), 42)), "la réparation passe");
        // Mise à jour plus récente : acceptée.
        assertNull(installer.refusalAntiRollback(new EngineManifest(1, "0.3.0", 1,
                "date", List.of(core), 43)), "la mise à jour passe");

        // L'échappatoire volontaire : la désinstallation efface l'état ET le verrou.
        installer.uninstall();
        assertNull(installer.refusalAntiRollback(new EngineManifest(1, "0.1.0", 1,
                "date", List.of(core))), "après désinstallation, plus de verrou");
    }

    private void write(HttpExchange exchange, byte[] contenu, long start, long end,
                        int code) throws IOException {
        exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
        if (code == 206) {
            exchange.getResponseHeaders().set("Content-Range",
                    "bytes " + start + "-" + (end - 1) + "/" + contenu.length);
        }
        exchange.sendResponseHeaders(code, end - start);
        try (OutputStream exited = exchange.getResponseBody()) {
            exited.write(contenu, (int) start, (int) (end - start));
        }
    }
}

package jo.forge.engine.deps;

import jo.forge.engine.model.DependencyScope;
import jo.forge.engine.testutil.LocalRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du résolveur sur un vrai dépôt HTTP local : transitivité, portées, médiation
 * (trois politiques), nomenclatures importées, propriétés, exclusions, optionnelles,
 * relogements, intégrité, cache négatif, hors ligne, bornes.
 */
class DependencyResolverTest {

    @TempDir
    Path temporary;

    // --- Fabrication de POM ---------------------------------------------------------------

    private static String pom(String groupe, String artefact, String version,
                              String... blocks) {
        StringBuilder xml = new StringBuilder("<project>");
        xml.append("<groupId>").append(groupe).append("</groupId>");
        xml.append("<artifactId>").append(artefact).append("</artifactId>");
        xml.append("<version>").append(version).append("</version>");
        for (String block : blocks) {
            xml.append(block);
        }
        return xml.append("</project>").toString();
    }

    private static String dependency(String g, String a, String v, String carried,
                                     String... extra) {
        StringBuilder xml = new StringBuilder("<dependency><groupId>").append(g)
                .append("</groupId><artifactId>").append(a).append("</artifactId>");
        if (v != null) {
            xml.append("<version>").append(v).append("</version>");
        }
        if (carried != null) {
            xml.append("<scope>").append(carried).append("</scope>");
        }
        for (String fragment : extra) {
            xml.append(fragment);
        }
        return xml.append("</dependency>").toString();
    }

    private static String management(String g, String a, String v, String carried) {
        return "<dependencyManagement><dependencies>" + dependency(g, a, v, carried)
                + "</dependencies></dependencyManagement>";
    }

    private static String deps(String... dependencies) {
        return "<dependencies>" + String.join("", dependencies) + "</dependencies>";
    }

    private static byte[] jarFake() {
        return new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x01, 0x02};
    }

    private static void publish(LocalRepository repository, Coordinate c, String pomXml) {
        repository.publishPom(c, pomXml);
        repository.publishJar(c, jarFake());
    }

    private DependencyResolver resolver(LocalRepository repository, boolean offline,
                                         List<String> warnings) {
        return new DependencyResolver(List.of(repository.url()),
                new ResolverCache(temporary.resolve("cache")), offline,
                warnings::add);
    }

    // --- Transitivité et portées ----------------------------------------------------------

    @Test
    void transitivityCompileAndRuntime() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate root = new Coordinate("demo", "app", "1.0");
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, root, pom("demo", "app", "1.0",
                    deps(dependency("demo", "lib-a", "1.0", null))));
            publish(repository, a, pom("demo", "lib-a", "1.0",
                    deps(dependency("demo", "lib-b", "1.0", null))));
            publish(repository, b, pom("demo", "lib-b", "1.0"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            root, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertEquals(List.of("demo:app:1.0", "demo:lib-a:1.0", "demo:lib-b:1.0"),
                    result.compileClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    "une racine api expose sa fermeture compile+runtime");
        }
    }

    @Test
    void implementationExposedClosingASonCleanModule() throws Exception {
        // Correction v0.2.15 (parité Gradle) : une dépendance implementation
        // met SA fermeture compile sur le classpath de compilation du module
        // QUI LA DÉCLARE — sans quoi le code d'une application compose ne
        // résout pas les types que sa bibliothèque expose en api
        // (@Composable vient du runtime exposé par ui). La différence avec api
        // vit à l'EXPORT (modules frères), pas dans le propre classpath du
        // module — voir ResolveDependenciesTaskTest.racinesDe.
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0",
                    deps(dependency("demo", "lib-b", "1.0", null))));
            publish(repository, b, pom("demo", "lib-b", "1.0"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            a, DependencyScope.IMPLEMENTATION)), ConflictPolicy.NEWEST);

            assertEquals(List.of("demo:lib-a:1.0", "demo:lib-b:1.0"),
                    result.compileClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    "implementation : la fermeture au classpath de compilation "
                            + "du module déclarant (parité Gradle, v0.2.15)");
            assertEquals(List.of("demo:lib-a:1.0", "demo:lib-b:1.0"),
                    result.runtimeClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    "…et sa fermeture complète à l'exécution");
        }
    }

    @Test
    void providedAndOptionalNoTransitive() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate provided = new Coordinate("demo", "lib-fourni", "1.0");
            Coordinate optional = new Coordinate("demo", "lib-opt", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0", deps(
                    dependency("demo", "lib-fourni", "1.0", "provided"),
                    dependency("demo", "lib-opt", "1.0", null, "<optional>true</optional>"))));
            publish(repository, provided, pom("demo", "lib-fourni", "1.0"));
            publish(repository, optional, pom("demo", "lib-opt", "1.0"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            a, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertEquals(List.of("demo:lib-a:1.0"),
                    result.compileClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    "provided et optionnelles ne traversent jamais");
        }
    }

    @Test
    void exclusionsApplied() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            Coordinate c = new Coordinate("demo", "lib-c", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0", deps(
                    dependency("demo", "lib-b", "1.0", null,
                            "<exclusions><exclusion><groupId>demo</groupId>"
                                    + "<artifactId>lib-c</artifactId></exclusion>"
                                    + "</exclusions>"))));
            publish(repository, b, pom("demo", "lib-b", "1.0",
                    deps(dependency("demo", "lib-c", "1.0", null))));
            publish(repository, c, pom("demo", "lib-c", "1.0"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            a, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertEquals(List.of("demo:lib-a:1.0", "demo:lib-b:1.0"),
                    result.compileClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    "lib-c est exclue du sous-arbre de lib-a");
        }
    }

    // --- Médiation ------------------------------------------------------------------------

    @Test
    void mediationPlusRecentPerDefault() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate app = new Coordinate("demo", "app", "1.0");
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate c = new Coordinate("demo", "lib-c", "1.0");
            publish(repository, app, pom("demo", "app", "1.0", deps(
                    dependency("demo", "lib-a", "1.0", null),
                    dependency("demo", "lib-c", "1.0", null))));
            publish(repository, a, pom("demo", "lib-a", "1.0",
                    deps(dependency("demo", "lib-b", "1.0", null))));
            publish(repository, c, pom("demo", "lib-c", "1.0",
                    deps(dependency("demo", "lib-b", "2.0", null))));
            publish(repository, new Coordinate("demo", "lib-b", "1.0"),
                    pom("demo", "lib-b", "1.0"));
            publish(repository, new Coordinate("demo", "lib-b", "2.0"),
                    pom("demo", "lib-b", "2.0"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            app, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertTrue(result.compileClasspath().stream()
                            .anyMatch(jar -> jar.coordinate().toString()
                                    .equals("demo:lib-b:2.0")),
                    "la plus récente gagne : " + result.compileClasspath());
            assertTrue(result.compileClasspath().stream().noneMatch(jar ->
                            jar.coordinate().toString().equals("demo:lib-b:1.0")),
                    "la version perdante n'apparaît pas");
        }
    }

    @Test
    void conflictRefusedWithPaths() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate app = new Coordinate("demo", "app", "1.0");
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            publish(repository, app, pom("demo", "app", "1.0", deps(
                    dependency("demo", "lib-a", "1.0", null),
                    dependency("demo", "lib-b", "1.0", null))));
            publish(repository, a, pom("demo", "lib-a", "1.0",
                    deps(dependency("demo", "lib-b", "2.0", null))));
            publish(repository, new Coordinate("demo", "lib-b", "1.0"),
                    pom("demo", "lib-b", "1.0"));
            publish(repository, new Coordinate("demo", "lib-b", "2.0"),
                    pom("demo", "lib-b", "2.0"));

            ResolverException conflict = assertThrows(ResolverException.class, () ->
                    resolver(repository, false, new ArrayList<>()).resolve(
                            List.of(new DependencyResolver.RootDependency(
                                    app, DependencyScope.API)),
                            ConflictPolicy.FAIL_ON_CONFLICT));
            assertTrue(conflict.getMessage().contains("demo:lib-b"),
                    "le message cite l'identité en conflit : " + conflict.getMessage());
            assertTrue(conflict.getMessage().contains("→"),
                    "le message cite les chemins de demande : "
                            + conflict.getMessage());
        }
    }

    @Test
    void PlusNearWinsInModeNearest() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate app = new Coordinate("demo", "app", "1.0");
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            publish(repository, app, pom("demo", "app", "1.0", deps(
                    dependency("demo", "lib-b", "1.0", null),
                    dependency("demo", "lib-a", "1.0", null))));
            publish(repository, a, pom("demo", "lib-a", "1.0",
                    deps(dependency("demo", "lib-b", "2.0", null))));
            publish(repository, new Coordinate("demo", "lib-b", "1.0"),
                    pom("demo", "lib-b", "1.0"));
            publish(repository, new Coordinate("demo", "lib-b", "2.0"),
                    pom("demo", "lib-b", "2.0"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            app, DependencyScope.API)), ConflictPolicy.NEAREST);

            assertTrue(result.compileClasspath().stream()
                            .anyMatch(jar -> jar.coordinate().toString()
                                    .equals("demo:lib-b:1.0")),
                    "la plus proche de la racine gagne : " + result.compileClasspath());
            assertTrue(result.compileClasspath().stream().noneMatch(jar ->
                            jar.coordinate().toString().equals("demo:lib-b:2.0")));
        }
    }

    // --- Gestion, nomenclatures, propriétés, relogement ------------------------------------

    @Test
    void versionPerManagementAndProperties() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate app = new Coordinate("demo", "app", "1.0");
            Coordinate lib = new Coordinate("demo", "lib-x", "9.9");
            publish(repository, app, pom("demo", "app", "1.0",
                    "<properties><v.lib>9.9</v.lib></properties>",
                    management("demo", "lib-x", "${v.lib}", null),
                    deps(dependency("demo", "lib-x", null, null))));
            publish(repository, lib, pom("demo", "lib-x", "9.9"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            app, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertTrue(result.compileClasspath().stream()
                            .anyMatch(jar -> jar.coordinate().toString()
                                    .equals("demo:lib-x:9.9")),
                    "la version vient de la gestion (substituée par propriété) : "
                            + result.compileClasspath());
        }
    }

    @Test
    void nomenclatureImportedFournitVersion() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate app = new Coordinate("demo", "app", "1.0");
            Coordinate bom = new Coordinate("demo", "nomenclature", "1.0");
            publish(repository, app, pom("demo", "app", "1.0",
                    management("demo", "nomenclature", "1.0", "import"),
                    deps(dependency("demo", "lib-y", null, null))));
            publish(repository, bom, pom("demo", "nomenclature", "1.0",
                    management("demo", "lib-y", "4.2", null)));
            publish(repository, new Coordinate("demo", "lib-y", "4.2"),
                    pom("demo", "lib-y", "4.2"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            app, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertTrue(result.compileClasspath().stream()
                            .anyMatch(jar -> jar.coordinate().toString()
                                    .equals("demo:lib-y:4.2")),
                    "la version 4.2 vient de la nomenclature importée : "
                            + result.compileClasspath());
        }
    }

    @Test
    void relocationFollowed() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate old = new Coordinate("demo", "vieux", "1.0");
            Coordinate brandnew = new Coordinate("demo", "neuf", "2.0");
            publish(repository, old, pom("demo", "vieux", "1.0",
                    "<distributionManagement><relocation><groupId>demo</groupId>"
                            + "<artifactId>neuf</artifactId><version>2.0</version>"
                            + "</relocation></distributionManagement>"));
            publish(repository, brandnew, pom("demo", "neuf", "2.0"));

            DependencyResolver.Result result = resolver(repository, false, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            old, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertTrue(result.compileClasspath().stream()
                            .anyMatch(jar -> jar.coordinate().toString()
                                    .equals("demo:neuf:2.0")),
                    "le relogement remplace la coordonnée : "
                            + result.compileClasspath());
        }
    }

    // --- Sécurité et cache ----------------------------------------------------------------

    @Test
    void sumFausseRejected() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0"));
            repository.corrompreSumJar(a);

            ResolverException rejection = assertThrows(ResolverException.class, () ->
                    resolver(repository, false, new ArrayList<>()).resolve(
                            List.of(new DependencyResolver.RootDependency(
                                    a, DependencyScope.API)), ConflictPolicy.NEWEST));
            assertTrue(rejection.getMessage().contains("Intégrité refusée"),
                    "une somme publiée fausse doit rejeter le téléchargement : "
                            + rejection.getMessage());
        }
    }

    @Test
    void httpOutsideLoopLocaleRefused() {
        assertThrows(ResolverException.class, () ->
                new HttpTransport(message -> { }).verifyUrlRepository("http://exemple.fr/maven"));
        assertThrows(ResolverException.class, () ->
                new HttpTransport(message -> { }).verifyUrlRepository("ftp://exemple.fr"));
        // Les formes autorisées ne lèvent pas.
        new HttpTransport(message -> { }).verifyUrlRepository("https://repo.maven.apache.org/maven2");
        new HttpTransport(message -> { }).verifyUrlRepository("http://127.0.0.1:8080/maven");
        new HttpTransport(message -> { }).verifyUrlRepository("http://localhost:8080/maven");
    }

    @Test
    void notFoundMessageClearAndCacheNegative() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "fantome", "1.0"); // nom ASCII (URL)
            publish(repository, new Coordinate("demo", "app", "1.0"), pom("demo", "app", "1.0"));
            repository.publishPom(new Coordinate("demo", "app", "1.0"),
                    pom("demo", "app", "1.0", deps(
                            dependency("demo", "fantome", "1.0", null))));

            DependencyResolver resolver = resolver(repository, false, new ArrayList<>());
            ResolverException error = assertThrows(ResolverException.class, () ->
                    resolver.resolve(List.of(new DependencyResolver.RootDependency(
                            new Coordinate("demo", "app", "1.0"),
                            DependencyScope.API)), ConflictPolicy.NEWEST));
            assertTrue(error.getMessage().contains("demo:fantome:1.0"),
                    "le message cite la coordonnée introuvable : " + error.getMessage());

            int requestsPom = repository.requestsFor(LocalRepository.path(a, ".pom"));
            assertTrue(requestsPom >= 1, "le POM introuvable a bien été demandé");
            // Seconde tentative : le cache négatif évite de réinterroger le dépôt.
            assertThrows(ResolverException.class, () ->
                    resolver.resolve(List.of(new DependencyResolver.RootDependency(
                            new Coordinate("demo", "app", "1.0"),
                            DependencyScope.API)), ConflictPolicy.NEWEST));
            assertEquals(requestsPom, repository.requestsFor(LocalRepository.path(a, ".pom")),
                    "le cache négatif évite une nouvelle requête POM");
        }
    }

    @Test
    void pomDownloadedButInvalidStepAnnouncedNotFound() throws Exception {
        // Honnêteté du diagnostic (constat v0.2.9 sur ART) : un POM
        // TÉLÉCHARGÉ mais rejeté (DOCTYPE ici) doit être dit INVALIDE —
        // « introuvable » envoyait sur une piste réseau erronée — et ne
        // doit pas rester en cache.
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate c = new Coordinate("demo", "piege", "1.0"); // nom ASCII (URL)
            repository.publishPom(c, "<!DOCTYPE project><project><groupId>demo</groupId>"
                    + "<artifactId>piege</artifactId><version>1.0</version></project>");
            repository.publishJar(c, jarFake());

            DependencyResolver resolver = resolver(repository, false, new ArrayList<>());
            ResolverException failure = assertThrows(ResolverException.class, () ->
                    resolver.resolve(List.of(new DependencyResolver.RootDependency(
                            c, DependencyScope.IMPLEMENTATION)), ConflictPolicy.NEWEST));
            assertTrue(failure.getMessage().contains("POM invalide"),
                    "le POM téléchargé mais rejeté est dit invalide : "
                            + failure.getMessage());
            assertTrue(!failure.getMessage().startsWith("POM introuvable"),
                    "pas de fausse piste réseau : " + failure.getMessage());
        }
    }

    @Test
    void offlineCacheThenFailureClear() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0"));

            // Premier passage en ligne : remplit le cache.
            resolver(repository, false, new ArrayList<>()).resolve(
                    List.of(new DependencyResolver.RootDependency(
                            a, DependencyScope.API)), ConflictPolicy.NEWEST);

            // Hors ligne avec cache : fonctionne.
            DependencyResolver.Result reread = resolver(repository, true, new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            a, DependencyScope.API)), ConflictPolicy.NEWEST);
            assertEquals(1, reread.compileClasspath().size());
        }
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate b = new Coordinate("demo", "jamais-vu", "1.0");
            // Cache vide (autre répertoire de test ? non : même temporaire — on utilise
            // une coordonnée jamais résolue, donc absente du cache).
            ResolverException error = assertThrows(ResolverException.class, () ->
                    resolver(repository, true, new ArrayList<>()).resolve(
                            List.of(new DependencyResolver.RootDependency(
                                    b, DependencyScope.API)), ConflictPolicy.NEWEST));
            assertTrue(error.getMessage().contains("hors ligne"),
                    "le message cite le mode hors ligne : " + error.getMessage());
        }
    }

    @Test
    void boundedOfDepthFailsWithDiagnostic() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            // Chaîne de profondeur > BORNE_PROFONDEUR (noms ASCII : les URL de
            // ressources Maven n'encodent pas les accents).
            int length = DependencyResolver.BOUNDED_DEPTH + 5;
            for (int i = 0; i < length; i++) {
                Coordinate current = new Coordinate("demo", "chaine-" + i, "1.0");
                String deps = i == length - 1 ? ""
                        : deps(dependency("demo", "chaine-" + (i + 1), "1.0", null));
                publish(repository, current, pom("demo", "chaine-" + i, "1.0", deps));
            }
            ResolverException bounded = assertThrows(ResolverException.class, () ->
                    resolver(repository, false, new ArrayList<>()).resolve(
                            List.of(new DependencyResolver.RootDependency(
                                    new Coordinate("demo", "chaine-0", "1.0"),
                                    DependencyScope.API)), ConflictPolicy.NEWEST));
            assertTrue(bounded.getMessage().contains("profondeur"),
                    "le diagnostic cite la borne de profondeur : " + bounded.getMessage());
        }
    }

    // --- AAR et métadonnées Gradle (v0.2.15, prérequis Compose) ---------------------------

    /** Fabrique un AAR minimal : manifeste (paquet), classes.jar, res/. */
    private static byte[] aar(String pkg) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip =
                     new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("AndroidManifest.xml"));
            zip.write(("<manifest package=\"" + pkg + "\"/>")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry("classes.jar"));
            java.io.ByteArrayOutputStream jarEmpty = new java.io.ByteArrayOutputStream();
            new java.util.zip.ZipOutputStream(jarEmpty).close();
            zip.write(jarEmpty.toByteArray());
            zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry("res/values/values.xml"));
            zip.write("<resources/>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    @Test
    void aarResolvedAndExplainedInCache() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate lib = new Coordinate("demo", "lib-android", "1.0");
            repository.publishPom(lib, pom("demo", "lib-android", "1.0")
                    .replace("<version>1.0</version>",
                            "<version>1.0</version><packaging>aar</packaging>"));
            repository.publishAar(lib, aar("demo.lib"));

            DependencyResolver.Result result = resolver(repository, false,
                            new ArrayList<>())
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            lib, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertEquals(1, result.compileClasspath().size());
            DependencyResolver.ResolvedJar resolved = result.compileClasspath().get(0);
            assertEquals("aar", resolved.packaging(),
                    "l'empaquetage est porté par l'artefact résolu");
            assertTrue(resolved.jar().endsWith("classes.jar"),
                    "l'entrée de classpath est le classes.jar explosé : "
                            + resolved.jar());
            assertTrue(Files.isDirectory(resolved.exploded().resolve("res")),
                    "le répertoire d'explosion porte res/ pour la chaîne Android");
            assertTrue(Files.isRegularFile(
                    resolved.exploded().resolve("AndroidManifest.xml")),
                    "…et le manifeste de la bibliothèque pour la fusion");
        }
    }

    @Test
    void aarExigeantMinCompileSdkRefusedNettement() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate lib = new Coordinate("demo", "lib-exigeante", "1.0");
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipOutputStream zip =
                         new java.util.zip.ZipOutputStream(bytes)) {
                zip.putNextEntry(new java.util.zip.ZipEntry("AndroidManifest.xml"));
                zip.write("<manifest package=\"demo.lib\"/>".getBytes(
                        java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new java.util.zip.ZipEntry(
                        "META-INF/com/android/build/gradle/aar-metadata.properties"));
                zip.write("minCompileSdk=35\n".getBytes(
                        java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            repository.publishPom(lib, pom("demo", "lib-exigeante", "1.0")
                    .replace("<version>1.0</version>",
                            "<version>1.0</version><packaging>aar</packaging>"));
            repository.publishAar(lib, bytes.toByteArray());

            DependencyResolver resolver = new DependencyResolver(
                    List.of(repository.url()), new ResolverCache(temporary.resolve("c2")),
                    false, message -> { }, true, 34);
            ResolverException refusal = assertThrows(ResolverException.class, () ->
                    resolver.resolve(List.of(new DependencyResolver.RootDependency(
                            lib, DependencyScope.API)), ConflictPolicy.NEWEST));
            assertTrue(refusal.getMessage().contains("35")
                            && refusal.getMessage().contains("targetSdk"),
                    "la borne minCompileSdk de l'AAR est un échec de BUILD, pas "
                            + "d'exécution : " + refusal.getMessage());
        }
    }

    @Test
    void metadataGradleRedirigentToVariantAndroid() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate root = new Coordinate("demo", "lib", "1.0");
            Coordinate android = new Coordinate("demo", "lib-android", "1.0");
            Coordinate other = new Coordinate("demo", "autre", "1.0");
            // Racine KMP : les POMs pont androidx portent des versions
            // placeholder — c'est le .module qui dit quoi suivre.
            repository.publishPom(root, pom("demo", "lib", "1.0"));
            repository.publishModule(root, """
                    { "component": { "group": "demo", "module": "lib", "version": "1.0" },
                      "variants": [
                        { "name": "releaseApiElements-published",
                          "attributes": { "org.gradle.category": "library",
                                          "org.gradle.usage": "java-api",
                                          "org.jetbrains.kotlin.platform.type": "androidJvm" },
                          "available-at": { "group": "demo", "module": "lib-android",
                                            "version": "1.0" } },
                        { "name": "jvmApiElements-published",
                          "attributes": { "org.gradle.category": "library",
                                          "org.gradle.usage": "java-api",
                                          "org.jetbrains.kotlin.platform.type": "jvm" },
                          "available-at": { "group": "demo", "module": "lib-jvm",
                                            "version": "9.9" } }
                      ] }
                    """);
            // Le module porteur : fichier de VARIANTE (nom non conventionnel),
            // dépendance api, contrainte d'alignement.
            repository.publishPom(android, pom("demo", "lib-android", "1.0"));
            repository.publishModule(android, """
                    { "component": { "group": "demo", "module": "lib-android", "version": "1.0" },
                      "variants": [
                        { "name": "releaseApiElements-published",
                          "attributes": { "org.gradle.category": "library",
                                          "org.gradle.usage": "java-api",
                                          "org.jetbrains.kotlin.platform.type": "androidJvm",
                                          "org.gradle.jvm.environment": "android" },
                          "dependencies": [
                            { "group": "demo", "module": "autre",
                              "version": { "requires": "1.0" } } ],
                          "dependencyConstraints": [
                            { "group": "demo", "module": "autre",
                              "version": { "requires": "1.0.5" } } ],
                          "files": [ { "name": "lib-release.aar", "url": "lib-release.aar" } ] }
                      ] }
                    """);
            repository.publishFile("/demo/lib-android/1.0/lib-release.aar",
                    aar("demo.lib"));
            // La contrainte aligne "autre" vers 1.0.5 : les DEUX versions sont
            // publiées, NEWEST ne doit pas trancher au hasard.
            repository.publishPom(other, pom("demo", "autre", "1.0"));
            repository.publishJar(other, jarFake());
            Coordinate otherRecent = new Coordinate("demo", "autre", "1.0.5");
            repository.publishPom(otherRecent, pom("demo", "autre", "1.0.5"));
            repository.publishJar(otherRecent, jarFake());

            DependencyResolver.Result result = new DependencyResolver(
                    List.of(repository.url()), new ResolverCache(temporary.resolve("gmm")),
                    false, message -> { }, true, -1)
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            root, DependencyScope.API)), ConflictPolicy.NEWEST);

            List<String> compile = result.compileClasspath().stream()
                    .map(jar -> jar.coordinate().toString()).toList();
            assertTrue(compile.contains("demo:lib-android:1.0"),
                    "la racine KMP est résolue par sa variante -android : " + compile);
            assertTrue(compile.stream().noneMatch(c -> c.contains("lib-jvm")),
                    "la variante -jvm n'est JAMAIS tirée pour une cible Android");
            assertTrue(compile.contains("demo:autre:1.0.5"),
                    "la contrainte d'alignement Gradle aligne la version : " + compile);
            assertTrue(result.compileClasspath().get(0).jar()
                            .endsWith("classes.jar"),
                    "l'artefact (publié SOUS LE NOM DE VARIANTE lib-release.aar) est "
                            + "téléchargé puis explosé — le classes.jar sert de "
                            + "classpath : " + result.compileClasspath().get(0).jar());
        }
    }

    @Test
    void conflictOfCapabilitiesGatewayAgainstVariant() throws Exception {
        // La famille {famille, famille-jvm} : 1.2.0 demandé par un POM (sans
        // métadonnées Gradle), 1.8.0 par une variante Gradle (relogée vers
        // famille-jvm). UN SEUL artefact doit sortir : famille-jvm:1.8.0 —
        // sinon les classes en double tuent le dexage.
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate root = new Coordinate("demo", "app", "1.0");
            Coordinate pomLib = new Coordinate("demo", "pom-lib", "1.0");
            Coordinate gmmLib = new Coordinate("demo", "gmm-lib", "1.0");
            Coordinate family = new Coordinate("demo", "famille", "1.0");
            Coordinate family12 = new Coordinate("demo", "famille", "1.2.0");
            Coordinate family18 = new Coordinate("demo", "famille", "1.8.0");
            Coordinate familyJvm = new Coordinate("demo", "famille-jvm", "1.8.0");

            publish(repository, root, pom("demo", "app", "1.0", deps(
                    dependency("demo", "pom-lib", "1.0", null),
                    dependency("demo", "gmm-lib", "1.0", null))));
            publish(repository, pomLib, pom("demo", "pom-lib", "1.0", deps(
                    dependency("demo", "famille", "1.2.0", null))));
            // gmm-lib : métadonnées Gradle exigeant famille 1.8.0.
            repository.publishPom(gmmLib, pom("demo", "gmm-lib", "1.0"));
            repository.publishJar(gmmLib, jarFake());
            repository.publishModule(gmmLib, """
                    { "component": { "group": "demo", "module": "gmm-lib", "version": "1.0" },
                      "variants": [
                        { "name": "releaseApiElements-published",
                          "attributes": { "org.gradle.category": "library",
                                          "org.gradle.usage": "java-api",
                                          "org.jetbrains.kotlin.platform.type": "jvm" },
                          "dependencies": [
                            { "group": "demo", "module": "famille",
                              "version": { "requires": "1.8.0" } } ] }
                      ] }
                    """);
            // famille 1.2.0 : SANS métadonnées Gradle (chemin POM, comme les
            // vieux artefacts androidx).
            publish(repository, family12, pom("demo", "famille", "1.2.0"));
            // famille 1.8.0 : passerelle KMP redirigeant vers famille-jvm.
            repository.publishPom(family18, pom("demo", "famille", "1.8.0"));
            repository.publishModule(family18, """
                    { "component": { "group": "demo", "module": "famille", "version": "1.8.0" },
                      "variants": [
                        { "name": "releaseApiElements-published",
                          "attributes": { "org.gradle.category": "library",
                                          "org.gradle.usage": "java-api",
                                          "org.jetbrains.kotlin.platform.type": "jvm" },
                          "available-at": { "group": "demo", "module": "famille-jvm",
                                            "version": "1.8.0" } }
                      ] }
                    """);
            // famille (toute version) : les coordonnées INCONNUES ne doivent pas
            // sortir — seul 1.8.0 est publié en plus de 1.2.0.
            publish(repository, familyJvm, pom("demo", "famille-jvm", "1.8.0"));
            repository.publishModule(familyJvm, """
                    { "component": { "group": "demo", "module": "famille-jvm", "version": "1.8.0" },
                      "variants": [
                        { "name": "releaseApiElements-published",
                          "attributes": { "org.gradle.category": "library",
                                          "org.gradle.usage": "java-api",
                                          "org.jetbrains.kotlin.platform.type": "jvm" },
                          "files": [ { "name": "famille-jvm-1.8.0.jar",
                                       "url": "famille-jvm-1.8.0.jar" } ] }
                      ] }
                    """);

            DependencyResolver.Result result = new DependencyResolver(
                    List.of(repository.url()), new ResolverCache(temporary.resolve("cap")),
                    false, message -> { }, false, -1)
                    .resolve(List.of(new DependencyResolver.RootDependency(
                            root, DependencyScope.API)), ConflictPolicy.NEWEST);

            List<String> compile = result.compileClasspath().stream()
                    .map(jar -> jar.coordinate().toString()).toList();
            assertTrue(compile.contains("demo:famille-jvm:1.8.0"),
                    "la version la plus récente de la FAMILLE gagne, portée par sa "
                            + "variante : " + compile);
            assertTrue(compile.stream().noneMatch(c -> c.startsWith("demo:famille:")),
                    "la passerelle ne sort JAMAIS comme artefact (sinon doublon de "
                            + "classes au dexage) : " + compile);
            assertEquals(4, compile.size(),
                    "app, pom-lib, gmm-lib, famille-jvm — rien d'autre : " + compile);
        }
    }

    @Test
    void plageExactReducedAndPlageOpenRefused() {
        assertEquals("1.9.2", DependencyResolver.versionExact("[1.9.2]", jo.forge.engine.text.Texts.FRENCH),
                "le pont exact des éditeurs Gradle vaut la version délimitée");
        assertEquals("1.0", DependencyResolver.versionExact("1.0", jo.forge.engine.text.Texts.FRENCH));
        ResolverException refusal = assertThrows(ResolverException.class,
                () -> DependencyResolver.versionExact("[1.0,2.0)",
                        jo.forge.engine.text.Texts.FRENCH));
        assertTrue(refusal.getMessage().contains("[1.0,2.0)"),
                "une vraie plage est refusée nommément : " + refusal.getMessage());
    }

    // --- Cache de résolution, annulation, progression (v0.2.21) ---------------------------

    /** Résolveur complet : cache de résolution + annulation + progression branchés. */
    private DependencyResolver resolverComplete(LocalRepository repository, boolean offline,
                                                List<String> warnings,
                                                java.util.function.BooleanSupplier cancellation,
                                                DownloadProgress progress) {
        return new DependencyResolver(List.of(repository.url()),
                new ResolverCache(temporary.resolve("cache")), offline,
                warnings::add, false, -1,
                new ResolutionResultCache(temporary.resolve("résolutions")),
                cancellation, progress);
    }

    /** Une progression qui enregistre tout (les téléchargements vus passer). */
    private static final class ProgressSaved implements DownloadProgress {

        final List<String> events = new ArrayList<>();
        int finished;
        int failed;

        @Override
        public void start(Download download) {
            events.add("début " + download.resource() + " total=" + download.totalExpected()
                    + " coord=" + download.coordinate());
        }

        @Override
        public void end(Download download, long bytes) {
            finished++;
            events.add("fin " + download.resource() + " octets=" + bytes);
        }

        @Override
        public void failed(Download download, long read, String cause) {
            failed++;
            events.add("échec " + download.resource() + " cause=" + cause);
        }
    }

    @Test
    void cacheOfResolutionReluWithoutWalkWithoutNetwork() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0",
                    deps(dependency("demo", "lib-b", "1.0", null))));
            publish(repository, b, pom("demo", "lib-b", "1.0"));

            // Premier passage : marche complète, téléchargements visibles.
            ProgressSaved firstProgress = new ProgressSaved();
            DependencyResolver.Result first = resolverComplete(repository, false,
                    new ArrayList<>(), null, firstProgress)
                    .resolve("app", List.of(new DependencyResolver.RootDependency(
                            a, DependencyScope.API)), ConflictPolicy.NEWEST);
            assertFalse(first.compileClasspath().isEmpty());
            assertTrue(firstProgress.finished > 0, "la première résolution télécharge");

            // Second passage, dépôt ARRÊTÉ : seule la relecture du cache de
            // résolution peut répondre — zéro marche, zéro réseau.
            ProgressSaved second = new ProgressSaved();
            DependencyResolver resolver = resolverComplete(repository, true,
                    new ArrayList<>(), null, second);
            DependencyResolver.Result reread = resolver.resolve("app",
                    List.of(new DependencyResolver.RootDependency(
                            a, DependencyScope.API)), ConflictPolicy.NEWEST);
            assertTrue(resolver.lastSinceCache(),
                    "le résultat vient du cache de résolution, pas de la marche");
            assertEquals(
                    first.compileClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    reread.compileClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    "même classpath que la marche complète");
            assertEquals(0, second.finished,
                    "aucun téléchargement pendant la relecture");
        }
    }

    @Test
    void cacheOfResolutionInvalidAtEntriesDifferent() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0"));
            publish(repository, b, pom("demo", "lib-b", "1.0"));

            List<DependencyResolver.RootDependency> rootSingle = List.of(
                    new DependencyResolver.RootDependency(a, DependencyScope.API));
            resolverComplete(repository, false, new ArrayList<>(), null,
                    new ProgressSaved())
                    .resolve("app", rootSingle, ConflictPolicy.NEWEST);

            // Ajout d'une racine : l'empreinte change, la marche REPART.
            DependencyResolver resolver = resolverComplete(repository, false,
                    new ArrayList<>(), null, new ProgressSaved());
            DependencyResolver.Result result = resolver.resolve("app",
                    List.of(new DependencyResolver.RootDependency(a, DependencyScope.API),
                            new DependencyResolver.RootDependency(b, DependencyScope.API)),
                    ConflictPolicy.NEWEST);
            assertFalse(resolver.lastSinceCache(),
                    "des entrées différentes re-marchent");
            assertEquals(2, result.compileClasspath().size());
        }
    }

    @Test
    void cancellationBeforeResolutionIsClean() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0"));

            DependencyResolver resolver = resolverComplete(repository, false,
                    new ArrayList<>(), () -> true, new ProgressSaved());
            assertThrows(jo.forge.engine.tasks.TaskCancelledException.class,
                    () -> resolver.resolve("app",
                            List.of(new DependencyResolver.RootDependency(
                                    a, DependencyScope.API)),
                            ConflictPolicy.NEWEST),
                    "l'annulation déjà posée coupe avant toute marche");
        }
    }

    @Test
    void cancellationDuringDownloadCutsTransfer() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0",
                    deps(dependency("demo", "lib-b", "1.0", null))));
            publish(repository, b, pom("demo", "lib-b", "1.0"));

            // L'annulation se pose au PREMIER octet téléchargé : le transfert en
            // cours doit être coupé au tampon suivant, pas attendre son délai.
            java.util.concurrent.atomic.AtomicBoolean cancelled =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            DownloadProgress hourglass = new DownloadProgress() {
                @Override
                public void start(Download download) {
                    cancelled.set(true);
                }
            };
            DependencyResolver resolver = resolverComplete(repository, false,
                    new ArrayList<>(), cancelled::get, hourglass);
            assertThrows(jo.forge.engine.tasks.TaskCancelledException.class,
                    () -> resolver.resolve("app",
                            List.of(new DependencyResolver.RootDependency(
                                    a, DependencyScope.API)), ConflictPolicy.NEWEST),
                    "un téléchargement annulé coupe la résolution, pas le build entier");
        }
    }

    @Test
    void progressVoitEachFilePass() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0"));

            ProgressSaved progress = new ProgressSaved();
            resolverComplete(repository, false, new ArrayList<>(), null, progress)
                    .resolve("app", List.of(new DependencyResolver.RootDependency(
                            a, DependencyScope.API)), ConflictPolicy.NEWEST);

            assertTrue(progress.events.stream().anyMatch(e -> e.startsWith("début ")),
                    "chaque téléchargement commence visible : " + progress.events);
            assertTrue(progress.finished >= 2,
                    "POM et jar vus finir (au moins 2 fichiers) : "
                            + progress.events);
        }
    }

    // --- Vagues parallèles (rapport appareil v0.4.12) ----------------------------

    /**
     * La marche charge les descripteurs d'une même vague EN PARALLÈLE : deux
     * racines indépendantes, leurs POM servis SEULEMENT si les deux requêtes
     * coïncident (barrière du dépôt local). Une marche séquentielle laisse la
     * première requête seule devant la barrière — elle expire et le build
     * échoue ; des vagues les jumellent aussitôt. L'ordre des classpaths reste
     * celui de la déclaration.
     */
    @Test
    void vagueParalleleChargeLesDescripteursEnMemeTemps() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0"));
            publish(repository, b, pom("demo", "lib-b", "1.0"));
            repository.gateOn(List.of(LocalRepository.path(a, ".pom"),
                    LocalRepository.path(b, ".pom")), 2);

            DependencyResolver.Result result = resolver(repository, false,
                            new ArrayList<>())
                    .resolve(List.of(
                            new DependencyResolver.RootDependency(
                                    a, DependencyScope.API),
                            new DependencyResolver.RootDependency(
                                    b, DependencyScope.API)),
                            ConflictPolicy.NEWEST);

            assertEquals(List.of("demo:lib-a:1.0", "demo:lib-b:1.0"),
                    result.compileClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    "l'ordre des classpaths reste celui de la déclaration, "
                            + "vagues ou pas");
        }
    }

    /**
     * Les artefacts retenus se téléchargent EN PARALLÈLE : la même barrière,
     * sur les DEUX jars — séquentiel, le premier jar attendrait seul devant
     * la barrière et la résolution échouerait.
     */
    @Test
    void artefactsRetenusTelechargesEnParallele() throws Exception {
        try (LocalRepository repository = LocalRepository.start()) {
            Coordinate a = new Coordinate("demo", "lib-a", "1.0");
            Coordinate b = new Coordinate("demo", "lib-b", "1.0");
            publish(repository, a, pom("demo", "lib-a", "1.0"));
            publish(repository, b, pom("demo", "lib-b", "1.0"));
            repository.gateOn(List.of(LocalRepository.path(a, ".jar"),
                    LocalRepository.path(b, ".jar")), 2);

            DependencyResolver.Result result = resolver(repository, false,
                            new ArrayList<>())
                    .resolve(List.of(
                            new DependencyResolver.RootDependency(
                                    a, DependencyScope.API),
                            new DependencyResolver.RootDependency(
                                    b, DependencyScope.API)),
                            ConflictPolicy.NEWEST);

            assertEquals(List.of("demo:lib-a:1.0", "demo:lib-b:1.0"),
                    result.compileClasspath().stream()
                            .map(jar -> jar.coordinate().toString()).toList(),
                    "les deux jars sont téléchargés et retenus, dans l'ordre");
        }
    }
}

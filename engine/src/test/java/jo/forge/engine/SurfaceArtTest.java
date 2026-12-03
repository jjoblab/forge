package jo.forge.engine;

import jo.forge.engine.testutil.AndroidTestTools;
import jo.forge.engine.testutil.ClassReferences;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Audit de SURFACE ART du code du moteur (correctif v0.2.16) : les classes des
 * modules qui s'exécutent sur l'appareil ({@code engine}, {@code api},
 * {@code json}, {@code client} — le composant engine-core) ne peuvent
 * référencer, côté plate-forme, que des classes qu'Android porte réellement
 * (android.jar de compilation) ou les tranches lambda embarquées
 * ({@code /lambda-stubs.jar}).
 *
 * <p><b>Constat à l'origine</b> (rapport appareil v0.2.15, premier build
 * Compose) : {@code app:resolveDependencies} est mort de
 * {@code Failed resolution of: Ljava/lang/ProcessHandle;} — le nommage du
 * répertoire provisoire d'explosion d'AAR utilisait l'API de bureau
 * {@code java.lang.ProcessHandle} (Java 9), présente dans le JDK de test,
 * absente d'ART. Même famille que le crash StAX de v0.2.13
 * ({@code javax.xml.stream}, correctif v0.2.14) : <b>les tests JVM ne voient
 * jamais ces manques, la JVM de bureau porte tout</b>. La référence compile
 * tout son moteur CONTRE android.jar (application Android) — la garde y est
 * structurelle ; notre moteur est compilé contre le JDK de bureau, sa surface
 * doit donc être AUDITÉE.</p>
 *
 * <p><b>Portée honnête</b> : l'audit lit les entrées {@code CONSTANT_Class}
 * des pools de constantes — il attrape toute CLASSE de plate-forme absente
 * d'ART, pas les MÉTHODES manquantes d'une classe présente (l'expérience
 * appareil reste le juge final de celles-là). Les classes servies par les
 * composants dexés (ECJ, d8, apksig, compilateur Kotlin, StAX) ne sont pas
 * concernées : le code du moteur ne les référence pas de compilation.</p>
 */
class SurfaceArtTest {

    /** Les quatre modules du composant engine-core, avec leur classe-marqueur. */
    private static final List<Unit> UNITS = List.of(
            new Unit("engine", EngineVersion.class),
            new Unit("api", jo.forge.api.Frame.class),
            new Unit("json", jo.forge.json.Json.class),
            new Unit("client", jo.forge.client.EngineClient.class));

    private record Unit(String name, Class<?> marker) {
    }

    @Test
    void CodeOfEngineNeReferenceThatSurfaceOfART() throws IOException {
        Path androidJar = AndroidTestTools.androidJar();
        assumeTrue(androidJar != null, "android.jar réel indisponible — test ignoré");
        Set<String> surface = surfaceAndroid(androidJar);
        // Sonde de fraîcheur : java.lang.Record (API 33+) marque une plate-forme
        // moderne ; un android.jar plus ancien fausserait l'audit par faux positifs.
        assumeTrue(surface.contains("java/lang/Record"),
                "android.jar trop ancien pour l'audit (java.lang.Record absent) — test ignoré");
        surface.addAll(slicesLambda());

        Map<String, Set<String>> offenders = new TreeMap<>();
        for (Unit unit : UNITS) {
            Path location = location(unit);
            if (Files.isDirectory(location)) {
                auditDirectory(unit, location, surface, offenders);
            } else {
                auditJar(unit, location, surface, offenders);
            }
        }
        assertTrue(offenders.isEmpty(), () -> message(offenders));
    }

    /**
     * La surface de la plate-forme : les classes définies par android.jar
     * (l'API publique, {@code java.*} et {@code javax.*} compris — c'est la
     * surface que le chargeur d'ART garantit).
     */
    private static Set<String> surfaceAndroid(Path androidJar) throws IOException {
        Set<String> names = new TreeSet<>();
        try (ZipFile zip = new ZipFile(androidJar.toFile())) {
            for (ZipEntry entered : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> e.getName().endsWith(".class"))
                    .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                    .toList()) {
                names.add(internal(entered.getName()));
            }
        }
        return names;
    }

    /**
     * Les classes des tranches lambda embarquées ({@code /lambda-stubs.jar},
     * ressource du jar du moteur) : {@code StringConcatFactory} et
     * {@code LambdaMetafactory} sont absentes d'android.jar — le compilateur
     * Java 9+ les exige pourtant, le moteur les embarque donc et le chargeur
     * d'ART les sert.
     */
    private static Set<String> slicesLambda() throws IOException {
        Set<String> names = new TreeSet<>();
        try (InputStream resource =
                     SurfaceArtTest.class.getResourceAsStream("/lambda-stubs.jar")) {
            assertNotNull(resource, "/lambda-stubs.jar doit être au classpath "
                    + "(tâche tranchesLambdaJar du moteur) — l'audit ne peut pas "
                    + "vérifier la surface sans ses classes autorisées");
            try (ZipInputStream zip = new ZipInputStream(resource)) {
                for (ZipEntry entered; (entered = zip.getNextEntry()) != null; ) {
                    if (!entered.isDirectory() && entered.getName().endsWith(".class")) {
                        names.add(internal(entered.getName()));
                    }
                }
            }
        }
        return names;
    }

    /** Audit d'une racine de classes compilées (exécution Gradle usuelle). */
    private static void auditDirectory(Unit unit, Path root,
                                          Set<String> surface,
                                          Map<String, Set<String>> offenders)
            throws IOException {
        try (var walk = Files.walk(root)) {
            for (Path clazz : walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .sorted().toList()) {
                auditFile(unit, root.relativize(clazz).toString(),
                        Files.newInputStream(clazz), surface, offenders);
            }
        }
    }

    /** Audit d'un jar de classes (exécution depuis un artefact empaqueté). */
    private static void auditJar(Unit unit, Path jar, Set<String> surface,
                                   Map<String, Set<String>> offenders)
            throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entered : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> e.getName().endsWith(".class"))
                    .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                    .toList()) {
                auditFile(unit, entered.getName(), zip.getInputStream(entered),
                        surface, offenders);
            }
        }
    }

    /** Audit d'un fichier de classe : chaque référence de plate-forme absente
     * de la surface devient un contrevenant nommé. */
    private static void auditFile(Unit unit, String path,
                                       InputStream stream, Set<String> surface,
                                       Map<String, Set<String>> offenders)
            throws IOException {
        Set<String> references;
        try (stream) {
            references = ClassReferences.read(stream);
        }
        for (String reference : references) {
            if (isApiPlatform(reference) && !surface.contains(reference)) {
                offenders.computeIfAbsent(reference, r -> new TreeSet<>())
                        .add(unit.name() + " (" + path + ")");
            }
        }
    }

    /** Les préfixes de la plate-forme Java : absents d'android.jar, ils sont
     * des API de bureau (ou des internes de JDK) qu'ART ne sert jamais. */
    private static boolean isApiPlatform(String nameInternal) {
        return nameInternal.startsWith("java/") || nameInternal.startsWith("javax/")
                || nameInternal.startsWith("jdk/") || nameInternal.startsWith("sun/")
                || nameInternal.startsWith("com/sun/");
    }

    /** L'emplacement des classes compilées d'un module (répertoire ou jar). */
    private static Path location(Unit unit) throws IOException {
        try {
            return Path.of(unit.marker().getProtectionDomain().getCodeSource()
                    .getLocation().toURI());
        } catch (Exception introuvable) {
            throw new IOException("emplacement des classes de " + unit.name()
                    + " introuvable (marqueur " + unit.marker().getName() + ")",
                    introuvable);
        }
    }

    /** Nom interne d'une entrée de zip ({@code a/b/C.class} → {@code a/b/C}). */
    private static String internal(String entered) {
        return entered.substring(0, entered.length() - ".class".length());
    }

    /** Message d'échec : chaque contrevenant, sa provenance, et le remède. */
    private static String message(Map<String, Set<String>> offenders) {
        StringBuilder text = new StringBuilder("Le code du moteur référence ")
                .append(offenders.size())
                .append(" classe(s) de la plate-forme absentes d'ART (android.jar)")
                .append(" et des tranches lambda — un build appareil mourrait de")
                .append(" « Failed resolution of: L…; » au premier chargement")
                .append(" (v0.2.15 : java.lang.ProcessHandle tuait resolveDependencies")
                .append(" au premier AAR explosé, rapport appareil). Remplacez chaque")
                .append(" contrevenant par une API portée par ART, ou servez-la dans un")
                .append(" composant dexé — jamais de liste blanche muette :\n");
        offenders.forEach((reference, provenances) -> text
                .append("  ").append(reference.replace('/', '.'))
                .append(" ← ").append(String.join(", ", provenances)).append('\n'));
        return text.toString();
    }
}

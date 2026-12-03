package jo.forge.engine;

import jo.forge.engine.testutil.ClassReferences;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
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

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Garde structurelle XML/ART du composant engine-core (correctif v0.2.17).
 *
 * <p><b>Constat à l'origine</b> (rapport appareil v0.2.16, application-compose) :
 * {@code app:processResources} est mort de « manifeste illisible :
 * http://apache.org/xml/features/disallow-doctype-decl » — la fusion de
 * manifestes posait un garde-fou Xerces EN DUR, et le parseur DOM d'ART (KXml)
 * lève {@code ParserConfigurationException(URI)} sur les fonctionnalités qu'il
 * ne connaît pas. RÉCIDIVE exacte du crash POM de v0.2.9 (correctif v0.2.10) :
 * le piège est invisible des tests JVM (Xerces reconnaît tout) ET de l'audit
 * de classes ({@link SurfaceArtTest}) — {@code DocumentBuilderFactory} existe
 * bien sur ART, c'est son COMPORTEMENT qui tue. D'où cette garde sur les
 * POOLS DE CONSTANTES (références de classes et chaînes) des quatre modules
 * du composant engine-core :</p>
 * <ul>
 *   <li>seul {@code DomSûr} peut référencer les FABRIQUES DOM/SAX
 *       ({@code DocumentBuilderFactory}, {@code SAXParserFactory}) ou porter
 *       les URI de FONCTIONNALITÉS Xerces/SAX — tout nouveau site d'analyse
 *       XML passe par lui (garde-fous au mieux, DOCTYPE refusé par scan) ;</li>
 *   <li>PERSONNE ne peut référencer {@code javax.xml.transform} : le
 *       Transformer n'est pas fiable sur ART, le moteur de référence écrit son
 *       manifeste fusionné à la main pour cette raison (REF-163) — la fusion
 *       de manifestes a son écrivain maison.</li>
 * </ul>
 *
 * <p><b>Portée honnête</b> : la garde voit le code du moteur, pas celui des
 * composants dexés (ECJ, d8, apksig, compilateur Kotlin — servis au classpath,
 * jamais compilés contre lui).</p>
 */
class SurfaceXmlArtTest {

    /** Les quatre modules du composant engine-core, avec leur classe-marqueur. */
    private static final List<Unit> UNITS = List.of(
            new Unit("engine", EngineVersion.class),
            new Unit("api", jo.forge.api.Frame.class),
            new Unit("json", jo.forge.json.Json.class),
            new Unit("client", jo.forge.client.EngineClient.class));

    private record Unit(String name, Class<?> marker) {
    }

    /** La seule classe autorisée à toucher les fabriques XML et leurs fonctionnalités. */
    private static final String DOM_SAFE = "jo/forge/engine/util/SafeDom.class";

    /** Les fabriques DOM/SAX : leur setFeature est le piège ART. */
    private static final Set<String> FACTORIES = Set.of(
            "javax/xml/parsers/DocumentBuilderFactory",
            "javax/xml/parsers/SAXParserFactory");

    @Test
    void singleDomSafeKeyAtFactoriesAndFeaturesXML() throws IOException {
        Map<String, Set<String>> offenders = new TreeMap<>();
        for (Unit unit : UNITS) {
            Path location = location(unit);
            if (Files.isDirectory(location)) {
                auditDirectory(unit, location, offenders);
            } else {
                auditJar(unit, location, offenders);
            }
        }
        assertTrue(offenders.isEmpty(), () -> message(offenders));
    }

    /** Audit d'une racine de classes compilées (exécution Gradle usuelle). */
    private static void auditDirectory(Unit unit, Path root,
                                          Map<String, Set<String>> offenders)
            throws IOException {
        try (var walk = Files.walk(root)) {
            for (Path clazz : walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .sorted().toList()) {
                auditFile(unit, root.relativize(clazz).toString(),
                        Files.readAllBytes(clazz), offenders);
            }
        }
    }

    /** Audit d'un jar de classes (exécution depuis un artefact empaqueté). */
    private static void auditJar(Unit unit, Path jar,
                                   Map<String, Set<String>> offenders)
            throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry entered : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> e.getName().endsWith(".class"))
                    .sorted(java.util.Comparator.comparing(ZipEntry::getName))
                    .toList()) {
                try (InputStream stream = zip.getInputStream(entered)) {
                    auditFile(unit, entered.getName(),
                            stream.readAllBytes(), offenders);
                }
            }
        }
    }

    /**
     * Audit d'un fichier de classe : fabriques hors de DomSûr, URI de
     * fonctionnalités hors de DomSûr, et Transformer NULLE PART.
     */
    private static void auditFile(Unit unit, String path,
                                       byte[] bytes,
                                       Map<String, Set<String>> offenders) {
        try {
            Set<String> references = ClassReferences.read(
                    new ByteArrayInputStream(bytes));
            Set<String> strings = ClassReferences.readStrings(
                    new ByteArrayInputStream(bytes));
            boolean domSafe = DOM_SAFE.equals(path);
            for (String reference : references) {
                if (FACTORIES.contains(reference) && !domSafe) {
                    offenders.computeIfAbsent(
                                    "fabrique " + reference.replace('/', '.'),
                                    r -> new TreeSet<>())
                            .add(unit.name() + " (" + path + ")");
                }
                if (reference.startsWith("javax/xml/transform/")) {
                    offenders.computeIfAbsent(
                                    "Transformer interdit " + reference.replace('/', '.'),
                                    r -> new TreeSet<>())
                            .add(unit.name() + " (" + path + ")");
                }
            }
            for (String string : strings) {
                if (!domSafe && (string.contains("apache.org/xml/features")
                        || string.contains("xml.org/sax/features"))) {
                    offenders.computeIfAbsent(
                                    "fonctionnalité XML « " + string + " »",
                                    r -> new TreeSet<>())
                            .add(unit.name() + " (" + path + ")");
                }
            }
        } catch (IOException unreadable) {
            offenders.computeIfAbsent("classe illisible " + path,
                    r -> new TreeSet<>()).add(unit.name() + " (" + path + ")");
        }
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

    /** Message d'échec : chaque contrevenant, sa provenance, et le remède. */
    private static String message(Map<String, Set<String>> offenders) {
        StringBuilder text = new StringBuilder("Le code du moteur touche ")
                .append(offenders.size()).append(" surface(s) XML interdite")
                .append(offenders.size() > 1 ? "s" : "")
                .append(" — un build appareil mourrait du même piège que le")
                .append(" rapport v0.2.16 (« manifeste illisible :")
                .append(" …disallow-doctype-decl » à processResources,")
                .append(" récidive du crash POM v0.2.9) : le parseur DOM d'ART")
                .append(" ne reconnaît PAS les fonctionnalités Xerces et le")
                .append(" Transformer n'y est pas fiable. Les fabriques et les")
                .append(" fonctionnalités ne se touchent QUE par jo.forge.engine")
                .append(".util.DomSûr (garde-fous au mieux, DOCTYPE refusé par")
                .append(" scan du prologue) et la sérialisation sans Transformer")
                .append(" (écrivain maison, motif REF-163).\n");
        offenders.forEach((forbidden, provenances) -> text
                .append("  ").append(forbidden)
                .append(" ← ").append(String.join(", ", provenances)).append('\n'));
        return text.toString();
    }
}

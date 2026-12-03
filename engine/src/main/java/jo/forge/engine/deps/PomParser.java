package jo.forge.engine.deps;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import jo.forge.engine.util.SafeDom;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Parseur POM strict et durci.
 *
 * <p>Défenses XXE <strong>portables</strong> (constat v0.2.9 sur ART : la
 * fonctionnalité Xerces {@code disallow-doctype-decl} n'y est pas reconnue et
 * tuait la PREMIÈRE résolution Maven d'un build appareil — kotlin-simple) :
 * depuis la v0.2.17 elles vivent dans {@link DomSûr}, PARTAGÉES avec la fusion
 * de manifestes (qui a réappris le même mur en v0.2.16 — rapport appareil
 * Compose) : DOCTYPE interdit par scan du PROLOGUE en octets bruts
 * (indépendant du runtime, même position que Maven), entités externes mortes
 * par un résolveur d'entités vide, expansion désactivée, fonctionnalités de
 * durcissement Xerces/JAXP posées AU MIEUX — une fonctionnalité absente du
 * runtime ne tue jamais la résolution (le moteur de référence enveloppe les
 * siennes de {@code runCatching} pour la même raison, REF-163). Les espaces de
 * noms sont ignorés (les POM du monde réel mélangent avec et sans préfixe).
 * Toute anomalie structurelle est rejetée avec un message citant la
 * coordonnée.</p>
 */
public final class PomParser {

    private PomParser() {
    }

    /**
     * Analyse un fichier POM.
     *
     * @param fichier     chemin du POM.
     * @param coordonnée  coordonnée attendue (pour les messages d'erreur).
     * @return le POM brut.
     * @throws ResolverException si le fichier est illisible ou structurellement invalide.
     */
    public static RawPom parse(Path file, Coordinate coordinate) {
        try {
            return parse(Files.readAllBytes(file), coordinate);
        } catch (ResolverException e) {
            throw e;
        } catch (IOException e) {
            throw new ResolverException("POM illisible pour " + coordinate + " ("
                    + file + ") : " + e.getMessage(), e);
        }
    }

    /**
     * Analyse un POM depuis un flux (lu en entier : le prologue est scanné
     * avant toute construction de parseur).
     *
     * @param entrée     flux XML.
     * @param coordonnée coordonnée attendue (messages).
     * @return le POM brut.
     * @throws ResolverException en cas d'erreur.
     */
    public static RawPom parse(InputStream entered, Coordinate coordinate) {
        try {
            return parse(entered.readAllBytes(), coordinate);
        } catch (IOException e) {
            throw new ResolverException("POM illisible pour " + coordinate + " : "
                    + e.getMessage(), e);
        }
    }

    /**
     * Analyse un POM depuis ses octets — la porte d'entrée commune : le
     * prologue est scanné AVANT tout parseur (rejet DOCTYPE absolu), puis le
     * DOM durci s'exécute.
     *
     * @param octets      octets du POM.
     * @param coordonnée  coordonnée attendue (messages).
     * @return le POM brut.
     * @throws ResolverException si le contenu est structurellement invalide ou
     *                           porte un DOCTYPE.
     */
    public static RawPom parse(byte[] bytes, Coordinate coordinate) {
        refuseDoctype(bytes, coordinate);
        try {
            Document document = SafeDom.newParseur(false)
                    .parse(new ByteArrayInputStream(bytes));
            Element project = document.getDocumentElement();
            if (!"project".equals(nameLocal(project))) {
                throw new ResolverException("POM " + coordinate
                        + " : racine <project> attendue, trouvé <"
                        + nameLocal(project) + ">");
            }
            Element parent = child(project, "parent");
            Coordinate parentCoord = parent == null ? null : new Coordinate(
                    text(parent, "groupId"), text(parent, "artifactId"),
                    text(parent, "version"));
            String group = textOrNone(project, "groupId");
            String artifact = textOrNone(project, "artifactId");
            String version = textOrNone(project, "version");
            if (group == null && parentCoord != null) {
                group = parentCoord.group();
            }
            if (version == null && parentCoord != null) {
                version = parentCoord.version();
            }
            String packaging = textOrNone(project, "packaging");
            Map<String, String> properties = new LinkedHashMap<>();
            Element blockProperties = child(project, "properties");
            if (blockProperties != null) {
                for (Element property : children(blockProperties)) {
                    properties.put(nameLocal(property), property.getTextContent().trim());
                }
            }
            List<RawPom.ManagedDep> managed = new ArrayList<>();
            Element management = child(project, "dependencyManagement");
            if (management != null) {
                Element deps = child(management, "dependencies");
                if (deps != null) {
                    for (Element dep : childrenNamed(deps, "dependency")) {
                        String g = text(dep, "groupId");
                        String a = text(dep, "artifactId");
                        String v = textOrNone(dep, "version");
                        String carried = textOrNone(dep, "scope");
                        if ("import".equals(carried)) {
                            // Import de nomenclature (BOM) : traité par le résolveur,
                            // conservé comme entrée avec la marque « import ».
                            managed.add(new RawPom.ManagedDep(new Gav(g, a),
                                    "import:" + v));
                        } else {
                            managed.add(new RawPom.ManagedDep(new Gav(g, a), v));
                        }
                    }
                }
            }
            List<RawPom.PomDep> dependencies = new ArrayList<>();
            Element blockDeps = child(project, "dependencies");
            if (blockDeps != null) {
                for (Element dep : childrenNamed(blockDeps, "dependency")) {
                    dependencies.add(readDependency(dep));
                }
            }
            Coordinate relocation = null;
            Element distribution = child(project, "distributionManagement");
            if (distribution != null) {
                Element relocationElement = child(distribution, "relocation");
                if (relocationElement != null) {
                    String g = text(relocationElement, "groupId");
                    String a = text(relocationElement, "artifactId");
                    String v = textOrNone(relocationElement, "version");
                    relocation = new Coordinate(g, a,
                            v == null ? coordinate.version() : v);
                }
            }
            return new RawPom(group, artifact, version, parentCoord,
                    packaging == null ? "jar" : packaging, properties, managed,
                    dependencies, relocation);
        } catch (ResolverException e) {
            throw e;
        } catch (Exception e) {
            throw new ResolverException("POM invalide pour " + coordinate + " : "
                    + e.getMessage(), e);
        }
    }

    /**
     * Lit une dépendance déclarée.
     */
    private static RawPom.PomDep readDependency(Element dep) {
        Set<Gav> exclusions = new LinkedHashSet<>();
        Element blockExclusions = child(dep, "exclusions");
        if (blockExclusions != null) {
            for (Element exclusion : childrenNamed(blockExclusions, "exclusion")) {
                exclusions.add(new Gav(text(exclusion, "groupId"),
                        text(exclusion, "artifactId")));
            }
        }
        String optional = textOrNone(dep, "optional");
        return new RawPom.PomDep(
                text(dep, "groupId"),
                text(dep, "artifactId"),
                textOrNone(dep, "version"),
                textOrNone(dep, "scope"),
                "true".equalsIgnoreCase(optional),
                exclusions);
    }

    /**
     * Rejette tout POM dont le PROLOGUE porte une déclaration DOCTYPE — la garde
     * XXE absolue et PORTABLE du parseur : la fonctionnalité Xerces qui la portait
     * sur la JVM n'existe pas sur ART, et le traitement sûr JAXP standard
     * n'y interdit pas les DOCTYPE. Le scan ne lit que le prologue (avant
     * l'élément racine) : le mot-clé {@code <!DOCTYPE} y est en MAJUSCULES
     * (grammaire XML), et une section CDATA du CONTENU ne peut pas créer de
     * faux positif — elle suit nécessairement la racine. Le refus est total :
     * un DOCTYPE suffit à porter des entités externes (XXE) comme internes
     * (bombe à entités) ; aucun POM légitime n'en porte (même position que
     * Maven, qui rejette pareillement).
     *
     * <p>Depuis la v0.2.17, le scan vit dans {@link DomSûr} — PARTAGÉ avec la
     * fusion de manifestes (le rapport appareil v0.2.16 a montré le coût d'un
     * correctif local non généralisé).</p>
     *
     * @param octets      octets du POM.
     * @param coordonnée  coordonnée attendue (message).
     * @throws ResolverException si le prologue porte une déclaration DOCTYPE.
     */
    static void refuseDoctype(byte[] bytes, Coordinate coordinate) {
        try {
            SafeDom.refuseDoctype(bytes);
        } catch (IOException failure) {
            throw new ResolverException("POM invalide pour " + coordinate
                    + " : " + failure.getMessage(), failure);
        }
    }

    /** Premier enfant direct portant ce nom (espaces de noms ignorés). */
    private static Element child(Element parent, String name) {
        for (Element child : children(parent)) {
            if (nameLocal(child).equals(name)) {
                return child;
            }
        }
        return null;
    }

    /** Enfants directs éléments. */
    private static List<Element> children(Element parent) {
        List<Element> result = new ArrayList<>();
        NodeList nœuds = parent.getChildNodes();
        for (int i = 0; i < nœuds.getLength(); i++) {
            if (nœuds.item(i) instanceof Element element) {
                result.add(element);
            }
        }
        return result;
    }

    /** Enfants directs éléments portant ce nom. */
    private static List<Element> childrenNamed(Element parent, String name) {
        List<Element> result = new ArrayList<>();
        for (Element child : children(parent)) {
            if (nameLocal(child).equals(name)) {
                result.add(child);
            }
        }
        return result;
    }

    /** Texte obligatoire d'un enfant (rejet avec contexte si absent). */
    private static String text(Element parent, String name) {
        String value = textOrNone(parent, name);
        if (value == null || value.isBlank()) {
            throw new ResolverException("POM : <" + name + "> manquant sous <"
                    + nameLocal(parent) + ">");
        }
        return value.trim();
    }

    /** Texte facultatif d'un enfant (null si absent ou vide). */
    private static String textOrNone(Element parent, String name) {
        Element child = child(parent, name);
        if (child == null) {
            return null;
        }
        String text = child.getTextContent().trim();
        return text.isEmpty() ? null : text;
    }

    /** Nom local d'un élément (sans préfixe d'espace de noms). */
    private static String nameLocal(Element element) {
        String name = element.getNodeName();
        int twoPoints = name.indexOf(':');
        return twoPoints >= 0 ? name.substring(twoPoints + 1) : name;
    }
}

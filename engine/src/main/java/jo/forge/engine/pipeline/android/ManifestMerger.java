package jo.forge.engine.pipeline.android;

import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

import jo.forge.engine.util.SafeDom;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fusion des manifestes Android des AAR d'un module dans le manifeste de
 * l'application (v0.2.15, prérequis Compose) : sans elle, les
 * {@code <provider>}/{@code <service>} déclarés par les bibliothèques
 * (androidx.startup, lifecycle-process, profileinstaller…) manquent à l'APK et
 * l'application plante à l'exécution.
 *
 * <p>Algorithme (une réimplémentation volontairement MINIMALE du fusionneur
 * d'AGP, écrite à partir de sa sémantique documentée — pas de son code) :</p>
 * <ul>
 *   <li>le manifeste de l'application est le document de PLUS HAUTE priorité ;
 *       les manifestes de bibliothèques suivent, par priorité décroissante ;</li>
 *   <li>{@code <uses-permission>} et {@code <uses-feature>} : fusion par
 *       {@code android:name} — une bibliothèque AJOUTE, jamais ne retire ;</li>
 *   <li>{@code <uses-sdk>} des bibliothèques : IGNORÉ — le module est maître de
 *       ses niveaux (déjà passés à aapt2 par {@code --min/--target-sdk-version}) ;</li>
 *   <li>les enfants de {@code <application>} fusionnent par (élément,
 *       {@code android:name}) : le gagnant de plus haute priorité est gardé, un
 *       nouvel arrivant est ajouté ; {@code <meta-data>} par
 *       {@code android:name} ; {@code <intent-filter>} d'un composant connu de
 *       la bibliothèque s'ajoutent au composant existant (les filtres
 *       s'additionnent, ils ne se remplacent pas), et ses
 *       {@code <meta-data>} manquants de même (v0.2.18) ;</li>
 *   <li>un nom de composant RELATIF de bibliothèque ({@code .Foo}) est étendu
 *       au paquet de cette bibliothèque avant fusion (il doit continuer de
 *       résoudre une fois sous le paquet de l'application).</li>
 * </ul>
 *
 * <p><b>Marqueurs de manifeste</b> (v0.2.18) : les valeurs
 * {@code ${applicationId}} (et tout marqueur déclaré par le projet) sont
 * substituées dans TOUT le document fusionné, application comprise — le
 * manifeste de {@code androidx.core} réclame par exemple
 * {@code ${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION} et
 * {@code androidx.startup} construit ses autorités de provider dessus ; un
 * marqueur INCONNU est une erreur nette (même verdict qu'AGP : un APK aux
 * autorités littérales « ${…} » est silencieusement cassé).</p>
 *
 * <p><b>Marqueurs {@code tools:}</b> (v0.2.18, rapport appareil v0.2.17 : aapt2
 * refusait le manifeste fusionné — « unbound prefix », ligne du premier
 * composant de bibliothèque) : ces attributs sont des DIRECTIVES AU
 * FUSIONNEUR, jamais du contenu pour aapt2 — AGP ne les laisse d'ailleurs pas
 * dans sa sortie. La v0.2.17 les importait tels quels : le manifeste de
 * l'application ne déclare pas {@code xmlns:tools}, et le préfixe non lié tuait
 * {@code aapt2 link} (« unbound prefix », expat est strict). Désormais :
 * {@code tools:node="remove"} RETIRE l'élément de la fusion (sémantique AGP —
 * un tel {@code <uses-permission>} ne doit pas être ajouté) ; tout autre
 * attribut d'espace de noms étranger ({@code tools:} ou autre) est ÉLIMINÉ à
 * l'import, et un élément d'espace de noms étranger ({@code <dist:module>})
 * est écarté ; l'application subit le même nettoyage (ses propres
 * {@code tools:} ne doivent pas fuiter vers aapt2 non plus). L'écrivain
 * maison garde une DEFENSE finale : aucun préfixe non lié ne sort — mieux
 * vaut un diagnostic précis que l'« unbound prefix » d'aapt2.</p>
 *
 * <p>Hors périmètre (consigné dans limites-et-suite.md) : les marqueurs
 * {@code tools:} autres que {@code remove} (replace, overrideLibrary…) —
 * l'élément est fusionné normalement, le marqueur éliminé ; l'élévation
 * d'erreur sur conflit d'attribut — le manifeste applicatif GAGNE
 * silencieusement et la fusion est annoncée au journal.</p>
 *
 * <p><b>ART</b> (rapport appareil v0.2.16, correctif v0.2.17) : JAXP/DOM existe
 * sur la JVM comme sur ART, mais PAS ses fonctionnalités de durcissement
 * Xerces — la première mouture posait {@code disallow-doctype-decl} en dur et
 * tuait {@code processResources} sur l'appareil (« manifeste illisible :
 * …disallow-doctype-decl », récidive exacte du crash POM de v0.2.9).
 * L'analyse passe désormais par {@link SafeDom} (DOCTYPE refusé par scan du
 * prologue, garde-fous au mieux, résolveur d'entités vide) et la
 * sérialisation par un ÉCRIVEUR MAISON : {@code javax.xml.transform} n'est
 * pas fiable sur ART — le moteur de référence écrit lui aussi son manifeste
 * fusionné à la main pour cette raison (REF-163) ; les éléments de manifeste
 * ne portent que des attributs, jamais de contenu texte mélangé.</p>
 */
public final class ManifestMerger {

    /** L'espace de noms android (attributs fusionnés par nom). */
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    /** L'espace de noms des déclarations xmlns (attributs xmlns:*). */
    private static final String XMLNS_NS = "http://www.w3.org/2000/xmlns/";

    /** L'espace de noms des directives de fusion tools:. */
    private static final String TOOLS_NS = "http://schemas.android.com/tools";

    /** La directive tools:node (seule sémantique honorée : remove). */
    private static final String DIRECTIVE_NŒUD = "node";

    /**
     * Un marqueur ${clef} dans une valeur d'attribut. L'accolade fermante est
     * ÉCHAPPÉE : les tests JVM passeraient sans (OpenJDK tient l'accolade
     * orpheline pour un littéral), mais ART compile ses regex par ICU natif,
     * qui la REFUSE (U_REGEX_RULE_SYNTAX — l'accolade hors classe n'y est
     * jamais un littéral, cf. SurfaceRegexIcuTest ; régression v0.2.18 sur
     * appareil : ExceptionInInitializerError au premier chargement de cette
     * classe, la fusion mourait avant tout message).
     */
    private static final Pattern MARKER = Pattern.compile("\\$\\{([^}]+)\\}");

    /** Enfants de <application> fusionnés par (élément, android:name). */
    private static final Set<String> COMPONENTS = Set.of(
            "activity", "activity-alias", "service", "receiver", "provider",
            "meta-data", "uses-library");

    /** Le fournisseur d'échange à chaud injecté en debug (chantier 9, D-40). */
    private static final String SWAP_PROVIDER_NAME =
            "jo.forge.swap.ForgeSwapProvider";

    /** Le suffixe d'autorité du fournisseur d'échange (après le paquet). */
    private static final String SWAP_AUTHORITY_SUFFIX = ".forgeswap";

    private ManifestMerger() {
    }

    /**
     * Fusionne les manifestes de bibliothèques dans celui de l'application,
     * substitue les marqueurs et écrit un manifeste qu'aapt2 peut lier.
     *
     * @param manifesteApplication le manifeste de l'application (priorité maximale).
     * @param manifestesBibliothèques manifestes des AAR, priorité décroissante
     *                                (l'ordre du classpath résolu).
     * @param marqueurs             valeurs de substitution des {@code ${clef}}
     *                              (au moins {@code applicationId}) — vide pour
     *                              n'en substituer aucun.
     * @param sorties               fichier de sortie (manifeste fusionné).
     * @return le nombre de nœuds ajoutés par les bibliothèques (journal).
     * @throws IOException si un manifeste est illisible, un marqueur est
     *                     inconnu ou la fusion échoue.
     */
    public static int merge(Path manifestApplication,
                                List<Path> manifestsLibraries,
                                Map<String, String> markers,
                                Path outputs) throws IOException {
        return merge(manifestApplication, manifestsLibraries, markers, null,
                outputs);
    }

    /**
     * La forme complète (v0.4.8) : en plus de la fusion, le manifeste de
     * sortie porte TOUJOURS un attribut {@code package} — aapt2 l'exige à la
     * liaison ({@code <manifest> must have a 'package' attribute}), alors
     * que les projets modernes (AGP 8) ne le déclarent plus : ils posent un
     * {@code namespace} dans le script de build, et l'attribut déprécié du
     * manifeste source est retiré des gabarits. La sémantique AGP : le
     * fusionneur INJECTE l'identifiant effectif (applicationId, sinon
     * namespace) dans le manifeste fusionné avant aapt2 — jamais ici de
     * surcharge d'un attribut posé par le projet (un manifeste qui déclare
     * son package le garde, ancienne notation lue telle quelle).
     *
     * @param packageEffectif l'identifiant à injecter quand le manifeste de
     *                        l'application ne déclare aucun attribut
     *                        {@code package} (null : rien n'est injecté).
     */
    public static int merge(Path manifestApplication,
                                List<Path> manifestsLibraries,
                                Map<String, String> markers,
                                String packageEffectif,
                                Path outputs) throws IOException {
        if (manifestsLibraries.isEmpty() && markers.isEmpty()
                && packageEffectif == null) {
            Files.createDirectories(outputs.toAbsolutePath().getParent());
            Files.copy(manifestApplication, outputs,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return 0;
        }
        Document merge = analyze(Files.readAllBytes(manifestApplication));
        Element rootMerge = merge.getDocumentElement();
        // v0.4.8 : l'injection AVANT tout — un manifeste moderne (namespace
        // dans le script, pas de package) doit sortir LIABLE par aapt2 même
        // sans bibliothèque à fusionner.
        if (packageEffectif != null && !packageEffectif.isBlank()
                && !rootMerge.hasAttribute("package")) {
            rootMerge.setAttribute("package", packageEffectif);
        }
        // Le document de l'application est nettoyé et substitué lui aussi :
        // ses propres tools: ne doivent pas fuiter et ses ${marqueurs} sont
        // aussi réels que ceux des bibliothèques.
        cleanElement(rootMerge, markers);
        Element application = firstChild(rootMerge, "application");
        int additions = 0;
        for (Path manifest : manifestsLibraries) {
            Document library = analyze(Files.readAllBytes(manifest));
            Element rootLibrary = library.getDocumentElement();
            // L'attribut package du manifeste est SANS espace de noms (contrairement
            // aux attributs android:*) — getAttribute nu, pas la recherche qualifiée.
            String pkgLibrary = rootLibrary.getAttribute("package");
            // permissions et features du manifeste racine
            for (String tag : List.of("uses-permission", "uses-feature")) {
                for (Element entered : children(rootLibrary, tag)) {
                    if (directiveRetrait(entered)) {
                        continue; // tools:node="remove" : retiré de la fusion.
                    }
                    additions += addIfAbsent(rootMerge, entered, merge,
                            markers);
                }
            }
            // composants de <application>
            Element applicationLibrary =
                    firstChild(rootLibrary, "application");
            if (applicationLibrary == null) {
                continue;
            }
            if (application == null) {
                application = merge.createElement("application");
                rootMerge.appendChild(application);
            }
            for (Element component : children(applicationLibrary)) {
                String tag = component.getTagName();
                if (!COMPONENTS.contains(tag)) {
                    continue; // Autres nœuds : non fusionnés en v1 (consigné).
                }
                if (directiveRetrait(component)) {
                    continue;
                }
                Element entered = importInExtending(component, merge,
                        pkgLibrary, markers);
                additions += mergeComponent(application, entered);
            }
        }
        Files.createDirectories(outputs.toAbsolutePath().getParent());
        write(merge, outputs);
        return additions;
    }

    /**
     * Chantier 9, étape 2 (décision D-40) : les DÉCORATIONS DEBUG du
     * manifeste fusionné — le geste d'AGP pour une variante de débogage :
     * <ul>
     *   <li>{@code android:debuggable="true"} sur {@code <application>},
     *       posé SEULEMENT si le manifeste ne dit rien (une valeur explicite
     *       de l'application gagne — jamais de surcharge) ;</li>
     *   <li>le FOURNISSEUR d'échange à chaud
     *       ({@code jo.forge.swap.ForgeSwapProvider}) quand la bibliothèque
     *       d'échange est embarquée dans le moteur — la seule façon de
     *       DÉMARRER du code dans un processus qui ne connaît pas Forge.</li>
     * </ul>
     *
     * @param manifestMerged le manifeste fusionné (décoré SUR PLACE).
     * @param packageEffectif l'identifiant effectif (l'autorité du
     *                        fournisseur en dérive : {@code <paquet>.forgeswap}).
     * @param echangeDisponible la bibliothèque d'échange est-elle embarquée ?
     * @throws IOException si le manifeste ne se relit pas.
     */
    public static void decorateDebug(Path manifestMerged, String packageEffectif,
                                     boolean echangeDisponible) throws IOException {
        Document document = analyze(Files.readAllBytes(manifestMerged));
        Element root = document.getDocumentElement();
        Element application = firstChild(root, "application");
        if (application == null) {
            application = document.createElement("application");
            root.appendChild(application);
        }
        // Le repli préfixé de attribute() rend une CHAÎNE VIDE pour un
        // attribut absent (pas null) : absent = null OU blanc.
        String debogable = attribute(application, "debuggable");
        if (debogable == null || debogable.isBlank()) {
            application.setAttributeNS(ANDROID_NS, "android:debuggable",
                    "true");
        }
        if (echangeDisponible) {
            boolean known = false;
            for (Element provider : children(application, "provider")) {
                if (SWAP_PROVIDER_NAME.equals(attribute(provider, "name"))) {
                    known = true; // Déjà déclaré : jamais deux fois le même.
                }
            }
            if (!known) {
                Element provider = document.createElement("provider");
                provider.setAttributeNS(ANDROID_NS, "android:name",
                        SWAP_PROVIDER_NAME);
                provider.setAttributeNS(ANDROID_NS, "android:authorities",
                        (packageEffectif == null || packageEffectif.isBlank()
                                ? "app" : packageEffectif)
                                + SWAP_AUTHORITY_SUFFIX);
                provider.setAttributeNS(ANDROID_NS, "android:exported",
                        "false");
                application.appendChild(provider);
            }
        }
        write(document, manifestMerged);
    }

    /**
     * Fusionne un composant de bibliothèque dans l'application : nouveau →
     * ajouté ; existant (même balise, même android:name) → ses
     * intent-filters ET ses meta-data manquants s'ajoutent au gagnant
     * applicatif (v0.2.18 : un {@code <provider>} d'androidx.startup connu
     * reçoit le {@code <meta-data>} du profileinstaller — sans lui,
     * l'initialisateur ne s'exécute pas).
     *
     * @return 1 si un nœud a été ajouté, 0 sinon.
     */
    private static int mergeComponent(Element application, Element entered)
            throws IOException {
        String tag = entered.getTagName();
        String name = attribute(entered, "name");
        for (Element existing : children(application, tag)) {
            if (name != null && name.equals(attribute(existing, "name"))) {
                for (Element filter : children(entered, "intent-filter")) {
                    existing.appendChild(
                            entered.getOwnerDocument().importNode(filter, true));
                }
                for (Element data : children(entered, "meta-data")) {
                    addIfAbsent(existing, data,
                            entered.getOwnerDocument(), Map.of());
                }
                return 0;
            }
        }
        application.appendChild(entered);
        return 1;
    }

    /** Ajoute une entrée (permission, feature…) par nom si absente. */
    private static int addIfAbsent(Element root, Element entered,
                                       Document document, Map<String, String> markers)
            throws IOException {
        String tag = entered.getTagName();
        String name = attribute(entered, "name");
        for (Element existing : children(root, tag)) {
            if (name != null && name.equals(attribute(existing, "name"))) {
                return 0;
            }
        }
        Element imported = (Element) document.importNode(entered, true);
        cleanElement(imported, markers);
        root.appendChild(imported);
        return 1;
    }

    /**
     * Importe un élément de bibliothèque en étendant son nom RELATIF de
     * composant au paquet de la bibliothèque (un {@code .Foo} de
     * {@code androidx.x} devient {@code androidx.x.Foo}), puis en le
     * nettoyant de ses attributs d'espace de noms étranger.
     */
    private static Element importInExtending(Element component, Document document,
                                              String pkgLibrary,
                                              Map<String, String> markers)
            throws IOException {
        Element entered = (Element) document.importNode(component, true);
        cleanElement(entered, markers);
        String name = attribute(entered, "name");
        if (pkgLibrary != null && name != null && name.startsWith(".")) {
            entered.setAttributeNS(ANDROID_NS, "android:name",
                    pkgLibrary + name);
        }
        return entered;
    }

    /**
     * La directive {@code tools:node} d'un élément de bibliothèque vaut-elle
     * « remove » (AGP : l'élément est RETIRÉ de la fusion, jamais ajouté) ?
     * Lue AVANT le nettoyage, qui élimine l'attribut.
     */
    private static boolean directiveRetrait(Element element) {
        Attr directive = element.getAttributeNodeNS(TOOLS_NS, DIRECTIVE_NŒUD);
        return directive != null && "remove".equals(directive.getValue());
    }

    /**
     * Nettoie RÉCURSIVEMENT un élément importé (ou le document applicatif
     * entier) pour que seul du contenu POUR aapt2 en ressorte :
     * <ul>
     *   <li>les attributs d'espace de noms étranger ( {@code tools:node},
     *       {@code tools:ignore}, {@code dist:…}) sont ÉLIMINÉS — ce sont des
     *       directives au fusionneur, jamais du contenu (rapport appareil
     *       v0.2.17 : « unbound prefix ») ; les déclarations xmlns:* restent ;</li>
     *   <li>un élément ENTIÈREMENT dans un espace de noms étranger
     *       ({@code <dist:module>}) est écarté ;</li>
     *   <li>les valeurs d'attributs voient leurs {@code ${marqueurs}}
     *       substitués — un marqueur inconnu est une DECLINED (même verdict
     *       qu'AGP : des autorités littérales « ${…} » cassent l'APK en
     *       silence).</li>
     * </ul>
     */
    private static void cleanElement(Element element,
                                        Map<String, String> markers)
            throws IOException {
        // Attributs : éliminer les espaces de noms étrangers, substituer les
        // valeurs. Copie des clefs d'abord : la carte change pendant la marche.
        NamedNodeMap attributes = element.getAttributes();
        List<Attr> toWalk = new ArrayList<>();
        for (int i = 0; i < attributes.getLength(); i++) {
            toWalk.add((Attr) attributes.item(i));
        }
        for (Attr attribute : toWalk) {
            String espace = attribute.getNamespaceURI();
            if (espace != null && !ANDROID_NS.equals(espace)
                    && !XMLNS_NS.equals(espace)) {
                attributes.removeNamedItem(attribute.getName());
                continue;
            }
            attribute.setValue(substitute(attribute.getValue(), markers,
                    element));
        }
        // Enfants : écarter les éléments d'espace de noms étranger, nettoyer
        // les autres en profondeur.
        List<Element> children = children(element);
        for (Element child : children) {
            String espace = child.getNamespaceURI();
            if (espace != null && !ANDROID_NS.equals(espace)) {
                element.removeChild(child);
                continue;
            }
            cleanElement(child, markers);
        }
    }

    /** Substitue les ${clef} d'une valeur ; un marqueur inconnu est une erreur. */
    private static String substitute(String value, Map<String, String> markers,
                                     Element where) throws IOException {
        if (markers.isEmpty() || value.indexOf("${") < 0) {
            return value;
        }
        StringBuilder text = new StringBuilder(value.length());
        Matcher finder = MARKER.matcher(value);
        int endPrevious = 0;
        while (finder.find()) {
            String key = finder.group(1);
            String replacement = markers.get(key);
            if (replacement == null) {
                throw new IOException("marqueur de manifeste non résolu ${" + key
                        + "} (élément <" + where.getTagName() + ">) — déclarez-le "
                        + "dans la facette android du module "
                        + "(manifestPlaceholders)");
            }
            text.append(value, endPrevious, finder.start());
            text.append(replacement);
            endPrevious = finder.end();
        }
        text.append(value.substring(endPrevious));
        return text.toString();
    }

    private static Element firstChild(Element parent, String tag) {
        for (Element child : children(parent, tag)) {
            return child;
        }
        return null;
    }

    private static List<Element> children(Element parent) {
        List<Element> result = new ArrayList<>();
        for (Node nœud = parent.getFirstChild(); nœud != null;
             nœud = nœud.getNextSibling()) {
            if (nœud instanceof Element element) {
                result.add(element);
            }
        }
        return result;
    }

    private static List<Element> children(Element parent, String tag) {
        List<Element> result = new ArrayList<>();
        for (Element child : children(parent)) {
            if (child.getTagName().equals(tag)) {
                result.add(child);
            }
        }
        return result;
    }

    /** L'attribut android:name d'un élément (ou null). */
    private static String attribute(Element element, String nameLocal) {
        Attr attribute = element.getAttributeNodeNS(ANDROID_NS, nameLocal);
        if (attribute != null) {
            return attribute.getValue();
        }
        // Certains manifestes d'AAR n'ont pas d'espace de noms résolu : repli
        // sur le nom préfixé tel qu'écrit.
        return element.getAttribute("android:" + nameLocal);
    }

    /**
     * Analyse un manifeste par le DOM durci de {@link SafeDom} : le DOCTYPE est
     * refusé par SCAN DU PROLOGUE avant tout parseur (absolu et portable — la
     * fonctionnalité Xerces qui portait cette garde n'existe pas sur ART, le
     * rapport appareil v0.2.16 en a fait les frais), puis le DOM conscient des
     * espaces de noms s'exécute avec ses garde-fous posés UN PAR UN au mieux.
     */
    private static Document analyze(byte[] bytes) throws IOException {
        try {
            SafeDom.refuseDoctype(bytes);
            return SafeDom.newParseur(true)
                    .parse(new ByteArrayInputStream(bytes));
        } catch (Exception failure) {
            throw new IOException("manifeste illisible : " + failure.getMessage(),
                    failure);
        }
    }

    /**
     * Écrit le manifeste fusionné par un ÉCRIVEUR MAISON — jamais
     * {@code javax.xml.transform} : le Transformer n'est pas fiable sur ART et
     * le moteur de référence sérialise pareillement à la main (REF-163). Les
     * éléments de manifeste ne portent que des attributs : éléments + attributs
     * échappés, indentation stable, éléments vides auto-fermants — exactement
     * ce qu'aapt2 attend.
     *
     * <p><b>Canonisation des espaces de noms</b> : la racine déclare
     * {@code xmlns:android} (ajoutée si le manifeste applicatif employait un
     * autre préfixe), les attributs android sont écrits sous le préfixe
     * {@code android:} quel que soit leur préfixe source, et AUCUN préfixe non
     * lié ne sort — le rapport appareil v0.2.17 a montré ce qu'aapt2 en dit
     * (« unbound prefix ») ; ici le diagnostic nomme le préfixe fautif.</p>
     */
    private static void write(Document document, Path outputs) throws IOException {
        Element root = document.getDocumentElement();
        // Canonisation des déclarations : tout attribut android est écrit sous
        // le préfixe « android: » (quel que soit son préfixe source) et tout
        // l'étranger est éliminé au nettoyage — la SEULE déclaration utile à
        // la racine est xmlns:android. Les autres (un « xmlns:ann » d'un
        // manifeste applicatif exotique) sont retirées : jamais de préfixe
        // lié pour rien, jamais de préfixe utilisé non lié.
        if (root.getAttributeNode("xmlns:android") == null) {
            root.setAttributeNS(XMLNS_NS, "xmlns:android", ANDROID_NS);
        }
        for (Attr declaration : declarations(root)) {
            if (!"xmlns:android".equals(declaration.getName())) {
                root.getAttributes().removeNamedItem(declaration.getName());
            }
        }
        Set<String> prefixesLinked = prefixesLinked(root);
        StringBuilder text = new StringBuilder();
        text.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
        writeElement(root, text, 0, prefixesLinked);
        try {
            Files.write(outputs, text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new IOException("manifeste fusionné non sérialisable : "
                    + failure.getMessage(), failure);
        }
    }

    /** Les déclarations xmlns:* d'un élément (copiées : la carte change). */
    private static List<Attr> declarations(Element element) {
        List<Attr> declarations = new ArrayList<>();
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Attr attribute = (Attr) attributes.item(i);
            if (attribute.getName().startsWith("xmlns")) {
                declarations.add(attribute);
            }
        }
        return declarations;
    }

    /** Les préfixes que la racine déclare (xmlns:xxx="…"). */
    private static Set<String> prefixesLinked(Element root) {
        Set<String> prefixes = new LinkedHashSet<>();
        NamedNodeMap attributes = root.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Attr attribute = (Attr) attributes.item(i);
            if (attribute.getName().startsWith("xmlns:")
                    && !attribute.getName().equals("xmlns")) {
                prefixes.add(attribute.getName().substring("xmlns:".length()));
            }
        }
        return prefixes;
    }

    /**
     * Écrit un élément : attributs en ordre de document, enfants indentés.
     * Le nom d'un attribut android est CANONISÉ en {@code android:local} ;
     * tout préfixe non lié est refusé nettement.
     */
    private static void writeElement(Element element, StringBuilder text,
                                       int depth, Set<String> prefixesLinked)
            throws IOException {
        String indentation = "    ".repeat(depth);
        String tag = nameExited(element.getTagName(), element, prefixesLinked);
        text.append(indentation).append('<').append(tag);
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Attr attribute = (Attr) attributes.item(i);
            String name;
            if (ANDROID_NS.equals(attribute.getNamespaceURI())) {
                // Canonisation : le préfixe android, quel que soit celui de la
                // source.
                name = "android:" + attribute.getLocalName();
            } else if (attribute.getName().startsWith("xmlns")) {
                // Déclaration d'espace de noms : elle LIE, elle ne l'est pas —
                // écrite telle quelle.
                name = attribute.getName();
            } else {
                name = nameExited(attribute.getName(), element, prefixesLinked);
            }
            text.append(' ').append(name).append("=\"")
                    .append(escape(attribute.getValue())).append('"');
        }
        List<Element> children = children(element);
        if (children.isEmpty()) {
            text.append("/>\n");
        } else {
            text.append(">\n");
            for (Element child : children) {
                writeElement(child, text, depth + 1, prefixesLinked);
            }
            text.append(indentation).append("</")
                    .append(tag).append(">\n");
        }
    }

    /** Le nom qualifié de sortie, refusé s'il porte un préfixe non lié. */
    private static String nameExited(String nameQualified, Element where,
                                    Set<String> prefixesLinked) throws IOException {
        int twoPoints = nameQualified.indexOf(':');
        if (twoPoints <= 0) {
            return nameQualified; // Sans préfixe : aucun espace de noms à lier.
        }
        String prefix = nameQualified.substring(0, twoPoints);
        if (!prefixesLinked.contains(prefix)) {
            throw new IOException("préfixe XML non lié \"" + prefix + ":\" (élément "
                    + "<" + where.getTagName() + ">) — aapt2 refuserait le manifeste "
                    + "(« unbound prefix ») ; les attributs de fusion tools: doivent "
                    + "être éliminés avant l'écriture");
        }
        return nameQualified;
    }

    /** Échappe une valeur d'attribut (&amp;, &lt;, &gt;, &quot;). */
    private static String escape(String value) {
        StringBuilder text = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            switch (value.charAt(i)) {
                case '&' -> text.append("&amp;");
                case '<' -> text.append("&lt;");
                case '>' -> text.append("&gt;");
                case '"' -> text.append("&quot;");
                default -> text.append(value.charAt(i));
            }
        }
        return text.toString();
    }
}

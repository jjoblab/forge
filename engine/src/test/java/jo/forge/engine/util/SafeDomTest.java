package jo.forge.engine.util;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du DOM durci de {@link DomSûr} (v0.2.17). Deux incidents appareil, un
 * seul piège : le parseur DOM d'ART (KXml) ne reconnaît AUCUNE fonctionnalité
 * de durcissement Xerces ({@code setFeature} y lève
 * {@code ParserConfigurationException(URI)}) — un garde-fou codé en dur y a tué
 * la résolution Maven en v0.2.9 (kotlin-simple), puis la fusion de manifestes
 * en v0.2.16 (application-compose, « manifeste illisible :
 * …disallow-doctype-decl »). Ici : le durcissement SURVIT à une fabrique qui
 * refuse tout (double du parseur ART, déplacé de PomParserTest avec le
 * durcissement partagé), le refus des DOCTYPE est ABSOLU (prologue scanné en
 * octets bruts, BOM comprise), et le DOM conscient des espaces de noms lit
 * bien les attributs {@code android:*} par URI.
 */
class SafeDomTest {

    private static final String ANDROID_NS =
            "http://schemas.android.com/apk/res/android";

    @Test
    void hardeningSurvivesAtParseurWithoutFeatures() {
        // Constat v0.2.9 (POM) puis v0.2.16 (manifestes) : le parseur DOM
        // d'ART ne reconnaît AUCUNE des fonctionnalités de durcissement
        // (setFeature lève ParserConfigurationException(URI)) et la
        // configuration en dur tuait la tâche sur l'appareil. durcir doit
        // survivre à une fabrique qui refuse tout — et poser quand même les
        // réglages de l'API standard, dans CHAQUE mode d'espaces de noms
        // (POM : sans ; manifestes : avec).
        FactoryArt pom = new FactoryArt();
        assertDoesNotThrow(() -> SafeDom.durcir(pom, false));
        assertTrue(pom.placed.contains("namespaceAware=false"),
                "POM : les réglages standard restent posés : " + pom.placed);
        assertTrue(pom.placed.contains("expandEntityReferences=false"),
                "POM : l'expansion des entités reste morte : " + pom.placed);

        FactoryArt manifest = new FactoryArt();
        assertDoesNotThrow(() -> SafeDom.durcir(manifest, true));
        assertTrue(manifest.placed.contains("namespaceAware=true"),
                "manifeste : DOM conscient des espaces de noms : "
                        + manifest.placed);
        assertTrue(manifest.placed.contains("expandEntityReferences=false"),
                "manifeste : l'expansion des entités reste morte : "
                        + manifest.placed);
    }

    @Test
    void doctypeOfPrologueRefusedAbsolutely() {
        // Le refus ne dépend d'AUCUNE fonctionnalité du runtime : scan du
        // prologue en octets bruts. Même message sur JVM et sur ART.
        assertRefused("<!DOCTYPE manifest SYSTEM \"http://attaquant/xxe.dtd\">"
                .getBytes(StandardCharsets.UTF_8));
        assertRefused(("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!-- un commentaire honnête -->\n"
                + "<!DOCTYPE manifest>").getBytes(StandardCharsets.UTF_8));
        // Un BOM UTF-8 ne masque pas le DOCTYPE au scan (les octets du BOM,
        // décodés autrement, précéderaient la déclaration).
        assertRefused(bytesWithBom("<!DOCTYPE manifest>".getBytes(
                StandardCharsets.UTF_8)));
    }

    @Test
    void doctypeCitedInCdataOfContenuStepRejected() {
        // Une CDATA du CONTENU peut citer « <!DOCTYPE » sans danger : le scan
        // ne lit que le prologue (avant la racine) — pas de faux positif.
        assertDoesNotThrow(() -> SafeDom.refuseDoctype((
                "<manifest><application><![CDATA[ <!DOCTYPE piège> ]]>"
                        + "</application></manifest>")
                .getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void parseAwareOfSpacesOfNamesReadsAttributesAndroid()
            throws Exception {
        DocumentBuilder constructeur = SafeDom.newParseur(true);
        Document document = constructeur.parse(new ByteArrayInputStream((
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<manifest xmlns:android=\"" + ANDROID_NS + "\""
                + " package=\"demo.app\">\n"
                + "  <application android:label=\"Démo\">\n"
                + "    <activity android:name=\".MainActivity\"/>\n"
                + "  </application>\n"
                + "</manifest>").getBytes(StandardCharsets.UTF_8)));

        Element root = document.getDocumentElement();
        assertEquals("manifest", root.getTagName());
        assertEquals("demo.app", root.getAttribute("package"),
                "l'attribut SANS espace de noms se lit en nu");
        Element application = (Element) root
                .getElementsByTagName("application").item(0);
        assertNotNull(application.getAttributeNodeNS(ANDROID_NS, "label"),
                "l'attribut android:label se lit PAR URI d'espace de noms — "
                        + "c'est ce que la fusion exige");
    }

    private static void assertRefused(byte[] bytes) {
        IOException rejection = assertThrows(IOException.class, () ->
                SafeDom.refuseDoctype(bytes));
        assertTrue(rejection.getMessage().contains("DOCTYPE interdit"),
                "le DOCTYPE du prologue est refusé : " + rejection.getMessage());
    }

    /** Préfixe les octets d'un BOM UTF-8. */
    private static byte[] bytesWithBom(byte[] body) {
        byte[] withBom = new byte[3 + body.length];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        return withBom;
    }

    /**
     * Double de fabrique simulant le parseur DOM d'ART : NE CONNAÎT aucune
     * fonctionnalité ({@code setFeature} lève {@code ParserConfigurationException(URI)}
     * — le crash appareil v0.2.9, récidivé v0.2.16) ni aucun attribut JAXP 1.5.
     */
    private static final class FactoryArt extends DocumentBuilderFactory {

        final List<String> placed = new ArrayList<>();

        @Override
        public DocumentBuilder newDocumentBuilder() {
            throw new UnsupportedOperationException("pas utilisé par durcir");
        }

        @Override
        public void setFeature(String name, boolean value)
                throws ParserConfigurationException {
            throw new ParserConfigurationException(name);
        }

        @Override
        public boolean getFeature(String name)
                throws ParserConfigurationException {
            throw new ParserConfigurationException(name);
        }

        @Override
        public void setAttribute(String name, Object value) {
            throw new IllegalArgumentException(name);
        }

        @Override
        public Object getAttribute(String name) {
            throw new IllegalArgumentException(name);
        }

        @Override
        public void setNamespaceAware(boolean awareness) {
            placed.add("namespaceAware=" + awareness);
        }

        @Override
        public void setExpandEntityReferences(boolean expansion) {
            placed.add("expandEntityReferences=" + expansion);
        }

        @Override
        public void setXIncludeAware(boolean state) {
            placed.add("xIncludeAware=" + state);
        }
    }
}

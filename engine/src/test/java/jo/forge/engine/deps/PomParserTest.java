package jo.forge.engine.deps;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du parseur POM durci : champs, parents, gestion, exclusions, relogement —
 * et défenses (DOCTYPE rejeté — ABSOLUMENT et sur tout runtime, XML invalide
 * rejeté). Depuis la v0.2.17, le durcissement et son double ART (fabrique sans
 * fonctionnalités) vivent dans {@link jo.forge.engine.util.DomSûr} — testés
 * par {@code DomSûrTest}, PARTAGÉS avec la fusion de manifestes.
 */
class PomParserTest {

    @TempDir
    Path temporary;

    private static final Coordinate COORD = new Coordinate("com.exemple", "outil", "1.0");

    @Test
    void readsPomComplete() {
        RawPom pom = PomParser.parse(new ByteArrayInputStream("""
                <?xml version="1.0"?>
                <project>
                  <groupId>com.exemple</groupId>
                  <artifactId>outil</artifactId>
                  <version>1.0</version>
                  <packaging>jar</packaging>
                  <properties>
                    <version.cible>2.1</version.cible>
                  </properties>
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>com.exemple</groupId>
                        <artifactId>lib-standard</artifactId>
                        <version>5.0</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>com.exemple</groupId>
                      <artifactId>lib-standard</artifactId>
                      <scope>runtime</scope>
                    </dependency>
                    <dependency>
                      <groupId>org.autre</groupId>
                      <artifactId>chose</artifactId>
                      <version>1.5</version>
                      <optional>true</optional>
                      <exclusions>
                        <exclusion>
                          <groupId>org.banni</groupId>
                          <artifactId>vieux</artifactId>
                        </exclusion>
                      </exclusions>
                    </dependency>
                  </dependencies>
                </project>
                """.getBytes(StandardCharsets.UTF_8)), COORD);

        assertEquals("com.exemple", pom.group());
        assertEquals("jar", pom.packaging());
        assertEquals(1, pom.managed().size());
        assertEquals("5.0", pom.managed().get(0).version());
        assertEquals(2, pom.dependencies().size());
        RawPom.PomDep withoutVersion = pom.dependencies().get(0);
        assertEquals("runtime", withoutVersion.scope());
        assertEquals(null, withoutVersion.version());
        RawPom.PomDep optional = pom.dependencies().get(1);
        assertTrue(optional.optional());
        assertEquals(1, optional.exclusions().size());
        assertEquals(new Gav("org.banni", "vieux"),
                optional.exclusions().iterator().next());
    }

    @Test
    void readsParentPropertiesAndRelocation() {
        RawPom pom = PomParser.parse(new ByteArrayInputStream("""
                <project>
                  <parent>
                    <groupId>com.exemple</groupId>
                    <artifactId>parent</artifactId>
                    <version>3.0</version>
                  </parent>
                  <artifactId>enfant</artifactId>
                  <properties><a>b</a></properties>
                  <distributionManagement>
                    <relocation>
                      <groupId>com.nouveau</groupId>
                      <artifactId>outil-neuf</artifactId>
                    </relocation>
                  </distributionManagement>
                </project>
                """.getBytes(StandardCharsets.UTF_8)), COORD);

        assertEquals(new Coordinate("com.exemple", "parent", "3.0"), pom.parent());
        assertEquals("com.exemple", pom.group(), "le groupe vient du parent");
        assertEquals("3.0", pom.version(), "la version vient du parent");
        assertEquals("b", pom.properties().get("a"));
        assertNotNull(pom.relocation());
        assertEquals("com.nouveau", pom.relocation().group());
        assertEquals("1.0", pom.relocation().version(),
                "la version de relogement garde celle de la cible");
    }

    @Test
    void doctypeRejected() {
        ResolverException rejection = assertThrows(ResolverException.class, () ->
                PomParser.parse(new ByteArrayInputStream("""
                        <!DOCTYPE project SYSTEM "http://attaquant/xxe.dtd">
                        <project><groupId>g</groupId><artifactId>a</artifactId>
                        <version>1</version></project>
                        """.getBytes(StandardCharsets.UTF_8)), COORD));
        assertTrue(rejection.getMessage().contains("POM invalide"),
                "le DOCTYPE doit être refusé : " + rejection.getMessage());
    }

    @Test
    void doctypeRejectedAfterDeclarationXmlAndComment() {
        // Le scan du prologue traverse déclaration XML et commentaire : un
        // DOCTYPE y est toujours refusé, avec le même message sur TOUT runtime
        // (sur ART, la fonctionnalité Xerces qui portait cette garde n'existe
        // pas — c'est le scan qui garantit le refus).
        ResolverException rejection = assertThrows(ResolverException.class, () ->
                PomParser.parse(("""
                        <?xml version="1.0" encoding="UTF-8"?>
                        <!-- un commentaire honnête -->
                        <!DOCTYPE project>
                        <project/>
                        """).getBytes(StandardCharsets.UTF_8), COORD));
        assertTrue(rejection.getMessage().contains("DOCTYPE interdit"),
                "le DOCTYPE du prologue est refusé : " + rejection.getMessage());
    }

    @Test
    void doctypeCitedInCdataOfContenuStepRejected() {
        // Une CDATA du CONTENU peut citer « <!DOCTYPE » sans danger : le scan ne
        // lit que le prologue (avant la racine) — pas de faux positif.
        RawPom pom = PomParser.parse(("""
                <project>
                  <groupId>g</groupId><artifactId>a</artifactId><version>1</version>
                  <properties><doc><![CDATA[ <!DOCTYPE piège> ]]></doc></properties>
                </project>
                """).getBytes(StandardCharsets.UTF_8), COORD);
        assertTrue(pom.properties().get("doc").contains("DOCTYPE"),
                "la CDATA du contenu passe le scan du prologue");
    }

    @Test
    void bomUtf8NeMaskStepDoctype() {
        // Un BOM UTF-8 ne doit pas masquer un DOCTYPE au scan du prologue
        // (les octets du BOM, décodés autrement, précéderaient la déclaration).
        byte[] attaque = bytesWithBom(("<!DOCTYPE project>"
                + "<project><groupId>g</groupId><artifactId>a</artifactId>"
                + "<version>1</version></project>").getBytes(StandardCharsets.UTF_8));
        ResolverException rejection = assertThrows(ResolverException.class, () ->
                PomParser.parse(attaque, COORD));
        assertTrue(rejection.getMessage().contains("DOCTYPE interdit"),
                "BOM + DOCTYPE : refusé quand même : " + rejection.getMessage());
    }

    @Test
    void bomUtf8ThenPomValidAccepted() {
        assertEquals("g", PomParser.parse(bytesWithBom((
                "<project><groupId>g</groupId><artifactId>a</artifactId>"
                + "<version>1</version></project>")
                .getBytes(StandardCharsets.UTF_8)), COORD).group());
    }

    @Test
    void rootInattendueRejected() {
        assertThrows(ResolverException.class, () ->
                PomParser.parse(new ByteArrayInputStream(
                        "<pasUnProjet/>".getBytes(StandardCharsets.UTF_8)), COORD));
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
}

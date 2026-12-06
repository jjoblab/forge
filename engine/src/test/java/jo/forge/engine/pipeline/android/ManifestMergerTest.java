package jo.forge.engine.pipeline.android;

import jo.forge.engine.util.SafeDom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de la fusion des manifestes d'AAR dans celui de l'application
 * (v0.2.15, prérequis Compose) : l'application gagne, les bibliothèques
 * AJOUTENT (permissions, composants), le nom relatif d'une bibliothèque est
 * étendu à son paquet, et {@code uses-sdk} d'une bibliothèque ne contamine
 * jamais les niveaux de l'application.
 *
 * <p>v0.2.17 (rapport appareil v0.2.16 : « manifeste illisible :
 * …disallow-doctype-decl » à {@code processResources}) : le DOCTYPE est
 * refusé NETTEMENT sur tout runtime (scan du prologue — la fonctionnalité
 * Xerces qui portait cette garde n'existe pas sur ART), et la sérialisation
 * se fait SANS {@code javax.xml.transform} (écrivain maison, éléments à
 * attributs : le Transformer n'est pas fiable sur ART, motif du moteur de
 * référence REF-163) — la sortie doit relire proprement.</p>
 *
 * <p>v0.2.18 (rapport appareil v0.2.17 : aapt2 refusait le manifeste fusionné,
 * « unbound prefix » ligne du premier composant de bibliothèque) : les
 * directives {@code tools:} sont des directives AU FUSIONNEUR, jamais du
 * contenu pour aapt2 — {@code tools:node="remove"} RETIRE l'élément, tout
 * autre attribut d'espace de noms étranger est éliminé, et les marqueurs
 * {@code ${applicationId}} sont substitués (le manifeste d'androidx.core
 * réclame une permission placeholder, celui d'androidx.startup construit
 * ses autorités dessus).</p>
 */
class ManifestMergerTest {

    @TempDir
    Path temporary;

    private static final String MANIFEST_APP = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="demo.app">
                <uses-permission android:name="android.permission.INTERNET"/>
                <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="34"/>
                <application android:label="Demo">
                    <activity android:name=".MainActivity" android:exported="true"/>
                    <provider android:name="demo.app.FournisseurApp"
                            android:authorities="demo.app.app"/>
                </application>
            </manifest>
            """;

    private static final String MANIFEST_LIB = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    package="demo.lib">
                <uses-permission android:name="android.permission.VIBRATE"/>
                <uses-permission android:name="android.permission.INTERNET"/>
                <uses-sdk android:minSdkVersion="21" android:targetSdkVersion="35"/>
                <application>
                    <provider android:name=".FournisseurLib"
                            android:authorities="demo.lib.init"
                            android:exported="false"/>
                    <service android:name="demo.lib.ServiceComplet"/>
                    <meta-data android:name="demo.lib.cle" android:value="1"/>
                </application>
            </manifest>
            """;

    @Test
    void librariesAjoutentWithoutContaminer() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path lib = temporary.resolve("lib.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, MANIFEST_APP);
        Files.writeString(lib, MANIFEST_LIB);

        int additions = ManifestMerger.merge(app, List.of(lib), Map.of(),
                exited);

        assertTrue(additions >= 4, "permissions + provider + service + meta-data ajoutés : "
                + additions);
        String merge = Files.readString(exited);
        assertTrue(merge.contains("android.permission.VIBRATE"),
                "une permission de bibliothèque est AJOUTÉE");
        assertEquals(1, merge.split("android.permission.INTERNET", -1).length - 1,
                "une permission déjà là n'est pas dupliquée");
        assertTrue(merge.contains("demo.lib.FournisseurLib"),
                "le provider de la bibliothèque rejoint l'application (sinon elle "
                        + "plante à l'exécution)");
        assertTrue(merge.contains("demo.app.FournisseurApp"),
                "le provider de l'application reste");
        assertTrue(merge.contains("demo.lib.ServiceComplet"),
                "un service de bibliothèque est ajouté");
        assertTrue(merge.contains("demo.lib.cle"),
                "un meta-data de bibliothèque est ajouté");
        // Le nom RELATIF .FournisseurLib a été étendu au paquet de la bibliothèque.
        assertTrue(!merge.contains("\".FournisseurLib\""),
                "le nom relatif est étendu avant fusion");
        // uses-sdk de la bibliothèque : JAMAIS importé.
        assertEquals(1, merge.split("uses-sdk", -1).length - 1,
                "le uses-sdk de la bibliothèque ne contamine pas celui de l'app");
        assertTrue(merge.contains("targetSdkVersion=\"34\""),
                "les niveaux de l'application sont intacts");
    }

    @Test
    void withoutLibraryManifestIsCopied() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, MANIFEST_APP);

        assertEquals(0, ManifestMerger.merge(app, List.of(), Map.of(),
                exited));
        assertEquals(Files.readString(app), Files.readString(exited),
                "aucune bibliothèque : le manifeste passe tel quel");
    }

    @Test
    void doctypeOfLibraryRefusedNettement() throws Exception {
        // Rapport appareil v0.2.16 : la garde anti-XXE devait tuer la tâche sur
        // ART (fonctionnalité Xerces inconnue de KXml) ; elle refuse désormais
        // le DOCTYPE par SCAN DU PROLOGUE — même refus net sur JVM et sur ART.
        Path app = temporary.resolve("app.xml");
        Path lib = temporary.resolve("lib.xml");
        Files.writeString(app, MANIFEST_APP);
        Files.writeString(lib, """
                <?xml version="1.0" encoding="utf-8"?>
                <!DOCTYPE manifest SYSTEM "http://attaquant/xxe.dtd">
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="demo.lib"/>
                """);

        IOException rejection = assertThrows(IOException.class, () ->
                ManifestMerger.merge(app, List.of(lib), Map.of(),
                        temporary.resolve("fusion.xml")));
        assertTrue(rejection.getMessage().contains("DOCTYPE interdit"),
                "le DOCTYPE d'un manifeste de bibliothèque est refusé : "
                        + rejection.getMessage());
        assertTrue(rejection.getMessage().contains("manifeste illisible"),
                "le diagnostic reste celui de la tâche : " + rejection.getMessage());
    }

    @Test
    void doctypeOfApplicationRefusedNettement() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path lib = temporary.resolve("lib.xml");
        Files.writeString(app, """
                <!DOCTYPE manifest>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="demo.app"/>
                """);
        Files.writeString(lib, MANIFEST_LIB);

        IOException rejection = assertThrows(IOException.class, () ->
                ManifestMerger.merge(app, List.of(lib), Map.of(),
                        temporary.resolve("fusion.xml")));
        assertTrue(rejection.getMessage().contains("DOCTYPE interdit"),
                "le DOCTYPE du manifeste applicatif est refusé : "
                        + rejection.getMessage());
    }

    @Test
    void serializationWithoutTransformEscapesAndRelit() throws Exception {
        // Écrivain maison (REF-163) : jamais de javax.xml.transform — le
        // Transformer n'est pas fiable sur ART. Les éléments de manifeste ne
        // portent que des attributs : échappement &amp; &lt; &gt; &quot;,
        // éléments vides auto-fermants, et la sortie RELIT proprement (un
        // second passage doit retrouver les mêmes attributs par URI).
        Path app = temporary.resolve("app.xml");
        Path lib = temporary.resolve("lib.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="demo.app">
                    <application android:label="Démo &amp; &quot;Forge&quot;">
                        <activity android:name=".MainActivity"/>
                    </application>
                </manifest>
                """);
        Files.writeString(lib, MANIFEST_LIB);

        ManifestMerger.merge(app, List.of(lib), Map.of(), exited);

        String merge = Files.readString(exited);
        assertTrue(merge.startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?>"),
                "déclaration XML en tête : " + firstLine(merge));
        assertTrue(merge.contains("android:label=\"Démo &amp; &quot;Forge&quot;\""),
                "la valeur d'attribut est ré-échappée : " + merge);
        assertTrue(merge.contains("<activity android:name=\".MainActivity\"/>"),
                "l'élément sans enfant est auto-fermant (le nom RELATIF de "
                        + "l'application passe tel quel — seuls ceux des "
                        + "bibliothèques sont étendus) : " + merge);
        assertFalse(merge.contains("</activity>"),
                "pas de balise fermante pour un élément vide : " + merge);
        assertTrue(merge.contains("xmlns:android="),
                "la déclaration d'espace de noms survit à l'écriture : " + merge);

        // La sortie RELIT : mêmes attributs par URI d'espace de noms.
        byte[] bytes = Files.readAllBytes(exited);
        SafeDom.refuseDoctype(bytes);
        DocumentBuilder constructeur = SafeDom.newParseur(true);
        Document reread = constructeur.parse(new ByteArrayInputStream(bytes));
        Element root = reread.getDocumentElement();
        assertEquals("demo.app", root.getAttribute("package"));
        Element application = (Element) root
                .getElementsByTagName("application").item(0);
        assertNotNull(application.getAttributeNodeNS(
                "http://schemas.android.com/apk/res/android", "label"),
                "l'attribut android:label relit PAR URI après la fusion");
        assertEquals("Démo & \"Forge\"",
                application.getAttributeNodeNS(
                        "http://schemas.android.com/apk/res/android", "label")
                        .getValue(),
                "la valeur échappée fait le aller-retour intacte");
        assertNotNull(root.getElementsByTagName("provider"),
                "le composant de bibliothèque a bien été fusionné avant écriture");
    }

    private static String firstLine(String text) {
        int end = text.indexOf('\n');
        return end < 0 ? text : text.substring(0, end);
    }

    /**
     * La chaîne de fer du rapport appareil v0.2.17 : startup (provider à
     * {@code tools:node="merge"} + autorités placeholder), profileinstaller
     * (MÊME provider avec meta-data + receiver) et core (permission
     * placeholder) — la fusion doit rendre un manifeste QU'AAPT2 PEUT LIER
     * (aucun préfixe non lié, aucun {@code ${…}}) et complet (meta-data du
     * provider fusionné, receiver présent).
     */
    @Test
    void manifestsAndroidXRealPassLinkAapt2() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path startup = temporary.resolve("startup.xml");
        Path profileinstaller = temporary.resolve("profileinstaller.xml");
        Path core = temporary.resolve("core.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="demo.app">
                    <application android:label="Demo">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN"/>
                                <category android:name="android.intent.category.LAUNCHER"/>
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
                """);
        // Le manifeste réel d'androidx.startup 1.1.1 (Apache-2.0, AOSP).
        Files.writeString(startup, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools"
                    package="androidx.startup" >
                    <application>
                        <provider
                            android:name="androidx.startup.InitializationProvider"
                            android:authorities="${applicationId}.androidx-startup"
                            android:exported="false"
                            tools:node="merge" />
                    </application>
                </manifest>
                """);
        // Le manifeste réel d'androidx.profileinstaller 1.3.1 (Apache-2.0, AOSP) :
        // le MÊME provider, porteur d'un meta-data, plus un receiver.
        Files.writeString(profileinstaller, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools"
                    package="androidx.profileinstaller" >
                    <application>
                        <provider
                            android:name="androidx.startup.InitializationProvider"
                            android:authorities="${applicationId}.androidx-startup"
                            android:exported="false"
                            tools:node="merge" >
                            <meta-data
                                android:name="androidx.profileinstaller.ProfileInstallerInitializer"
                                android:value="androidx.startup" />
                        </provider>
                        <receiver
                            android:name="androidx.profileinstaller.ProfileInstallReceiver"
                            android:exported="true"
                            android:permission="android.permission.DUMP" >
                            <intent-filter>
                                <action android:name="androidx.profileinstaller.action.INSTALL_PROFILE" />
                            </intent-filter>
                        </receiver>
                    </application>
                </manifest>
                """);
        // La permission placeholder réelle d'androidx.core (1.13).
        Files.writeString(core, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="androidx.core">
                    <uses-permission android:name="${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"/>
                </manifest>
                """);

        int additions = ManifestMerger.merge(app,
                List.of(startup, profileinstaller, core),
                Map.of("applicationId", "demo.app"), exited);

        assertEquals(3, additions, "provider + receiver + permission ajoutés");
        String merge = Files.readString(exited);
        // 1. AUCUN préfixe non lié : c'est le « unbound prefix » qui tuait aapt2.
        assertFalse(merge.contains("tools:"),
                "les directives tools: ne fuient pas vers aapt2 : " + merge);
        assertFalse(merge.contains("xmlns:tools"),
                "la déclaration xmlns:tools des bibliothèques non plus : " + merge);
        // 2. AUCUN marqueur : substitués partout (autorisés ET permission).
        assertFalse(merge.contains("${"),
                "aucun marqueur ${…} ne survit : " + merge);
        assertTrue(merge.contains("demo.app.androidx-startup"),
                "les autorités du provider portent l'identifiant effectif");
        assertTrue(merge.contains("demo.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"),
                "la permission placeholder est substituée");
        // 3. Le meta-data du profileinstaller rejoint le provider CONNU de
        // startup (sans lui, l'initialisateur ne s'exécute pas).
        assertTrue(merge.contains("androidx.profileinstaller.ProfileInstallerInitializer"),
                "le meta-data du second provider est fusionné dans le premier : "
                        + merge);
        // 4. Le receiver et le provider existent, une seule fois chacun.
        assertEquals(1, merge.split("androidx.startup.InitializationProvider", -1).length - 1,
                "le provider n'est pas dupliqué");
        assertTrue(merge.contains("androidx.profileinstaller.ProfileInstallReceiver"));
        // 5. La sortie RELIT en DOM conscient des espaces de noms (ce qu'aapt2
        // exige d'un document bien formé).
        byte[] bytes = Files.readAllBytes(exited);
        SafeDom.refuseDoctype(bytes);
        Document reread = SafeDom.newParseur(true)
                .parse(new ByteArrayInputStream(bytes));
        assertNotNull(reread.getElementsByTagName("provider"));
    }

    /** tools:node="remove" : l'élément est RETIRÉ de la fusion (sémantique AGP). */
    @Test
    void directiveRemoveRemovesEntered() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path lib = temporary.resolve("lib.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, MANIFEST_APP);
        Files.writeString(lib, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        xmlns:tools="http://schemas.android.com/tools"
                        package="demo.lib">
                    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"/>
                    <uses-permission android:name="android.permission.DUMP"
                            tools:node="remove"/>
                </manifest>
                """);

        int additions = ManifestMerger.merge(app, List.of(lib), Map.of(),
                exited);

        assertEquals(1, additions, "seule la permission sans directive est ajoutée");
        String merge = Files.readString(exited);
        assertTrue(merge.contains("android.permission.ACCESS_FINE_LOCATION"));
        assertFalse(merge.contains("android.permission.DUMP"),
                "tools:node=\"remove\" retire la permission de la fusion (un tel "
                        + "marqueur sert précisément à RETIRER ce qu'une autre "
                        + "bibliothèque demande) : " + merge);
        assertFalse(merge.contains("tools:"), "aucune directive ne fuit");
    }

    /** Un marqueur inconnu est refusé nettement : l'APK aux littéraux « ${…} » est cassé. */
    @Test
    void markerUnknownRefusedNettement() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path lib = temporary.resolve("lib.xml");
        Files.writeString(app, MANIFEST_APP);
        Files.writeString(lib, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                        package="demo.lib">
                    <application>
                        <meta-data android:name="demo.lib.hôte"
                                android:value="${hôteInconnu}"/>
                    </application>
                </manifest>
                """);

        IOException rejection = assertThrows(IOException.class, () ->
                ManifestMerger.merge(app, List.of(lib),
                        Map.of("applicationId", "demo.app"),
                        temporary.resolve("fusion.xml")));
        assertTrue(rejection.getMessage().contains("hôteInconnu"),
                "le diagnostic nomme le marqueur manquant : " + rejection.getMessage());
    }

    /**
     * Un manifeste applicatif qui emploie un AUTRE préfixe que {@code android}
     * pour l'espace de noms android : l'écrivain CANONISE (préfixe android +
     * déclaration sur la racine) au lieu d'écrire des préfixes orphelins.
     */
    @Test
    void prefixNoCanonicalRewritten() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:ann="http://schemas.android.com/apk/res/android"
                        package="demo.app">
                    <application ann:label="Démo">
                        <activity ann:name=".MainActivity"/>
                    </application>
                </manifest>
                """);

        ManifestMerger.merge(app, List.of(),
                Map.of("applicationId", "demo.app"), exited);

        String merge = Files.readString(exited);
        assertTrue(merge.contains("xmlns:android="),
                "la déclaration canonique est posée : " + merge);
        assertTrue(merge.contains("android:name=\".MainActivity\""),
                "l'attribut est réécrit sous le préfixe canonique : " + merge);
        assertFalse(merge.contains("ann:"),
                "aucun préfixe non déclaré ne survit : " + merge);
        // La sortie relit PAR URI (l'espace de noms est le même, seul le
        // préfixe a changé).
        Document reread = SafeDom.newParseur(true).parse(
                new ByteArrayInputStream(Files.readAllBytes(exited)));
        Element application = (Element) reread.getDocumentElement()
                .getElementsByTagName("application").item(0);
        assertEquals("Démo", application.getAttributeNodeNS(
                "http://schemas.android.com/apk/res/android", "label").getValue());
    }

    /**
     * v0.4.8 (rapport atelier : aapt2 refusait le manifeste fusionné,
     * {@code <manifest> must have a 'package' attribute}) : les projets
     * modernes déclarent un {@code namespace} dans le script de build et
     * OMETTENT l'attribut déprécié du manifeste — le fusionneur INJECTE
     * l'identifiant effectif (applicationId, sinon namespace), la sémantique
     * AGP, et le manifeste sort LIABLE.
     */
    @Test
    void packageInjectedWhenManifestDeclaresNone() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <uses-permission android:name="android.permission.INTERNET"/>
                    <application android:label="Demo">
                        <activity android:name=".MainActivity" android:exported="true"/>
                    </application>
                </manifest>
                """);

        ManifestMerger.merge(app, List.of(),
                Map.of("applicationId", "com.exemple.monapp"),
                "com.exemple.monapp", exited);

        String merge = Files.readString(exited);
        assertTrue(merge.contains("package=\"com.exemple.monapp\""),
                "l'identifiant effectif est injecté sur la racine : " + merge);
        // La sortie relit : c'est un manifeste qu'aapt2 peut lier.
        Document reread = SafeDom.newParseur(true).parse(
                new ByteArrayInputStream(Files.readAllBytes(exited)));
        assertEquals("com.exemple.monapp",
                reread.getDocumentElement().getAttribute("package"));
    }

    /** Un manifeste qui DÉCLARE son package le garde — jamais de surcharge. */
    @Test
    void packageDeclaredByProjectNeverOverridden() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, MANIFEST_APP);

        ManifestMerger.merge(app, List.of(),
                Map.of("applicationId", "demo.app"), "autre.chose", exited);

        String merge = Files.readString(exited);
        assertTrue(merge.contains("package=\"demo.app\""),
                "le package du projet reste : " + merge);
        assertFalse(merge.contains("autre.chose"),
                "l'injection ne surcharge JAMAIS : " + merge);
    }

    /** Sans identifiant à injecter (null), le comportement historique tient. */
    @Test
    void withoutPackageToInjectNothingChanges() throws Exception {
        Path app = temporary.resolve("app.xml");
        Path exited = temporary.resolve("fusion.xml");
        Files.writeString(app, MANIFEST_APP);

        ManifestMerger.merge(app, List.of(), Map.of(), null, exited);

        assertEquals(Files.readString(app), Files.readString(exited),
                "aucune bibliothèque, aucun marqueur, rien à injecter : copie telle quelle");
    }
}

package jo.forge.setup.packaging;

import jo.forge.ecjart.ListeShims;
import jo.forge.ecjart.PatcheurJar;
import jo.forge.ecjart.RapportPatch;
import jo.forge.setup.manifest.ComponentManifest;
import jo.forge.setup.manifest.EngineManifest;
import jo.forge.setup.manifest.ContentFingerprint;
import jo.forge.setup.manifest.ManifestCodec;
import jo.forge.setup.util.Files2;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Assemblage des composants du moteur et du manifeste signé (chaîne de publication,
 * étape 12) : dexage par d8 en sous-processus borné, zips déterministes, manifeste
 * JSON via le codec de l'installateur, signature optionnelle.
 *
 * <p>Composants produits (découpage D-06) : {@code engine-core} (api, json, client,
 * moteur — dexés ensemble), {@code java-compiler} (ECJ dexé), {@code dexeur} (d8/R8
 * dexé), {@code signeur} (apksig dexé), {@code aapt2-&lt;abi&gt;} (binaire),
 * {@code platform-&lt;api&gt;} (android.jar). Les composants d'outils absents de la
 * machine sont omis avec un avertissement : la CI, qui a le SDK complet, produit
 * l'ensemble entier.</p>
 *
 * <p>Layout interne des archives — il épouse la convention d'installation des étapes
 * 3-4 (chaque entrée est posée à son chemin de destination, l'extracteur ne fait
 * aucun remappage) : le dex du cœur s'appelle {@code engine.jar} à la racine du
 * répertoire moteur, les dex compagnons vivent en {@code lib/&lt;id&gt;.jar}, le binaire
 * aapt2 en {@code components/aapt2-&lt;abi&gt;/aapt2} et la plate-forme en
 * {@code components/platform-&lt;api&gt;/android.jar} (chemins attendus par la session
 * de la coquille et par le localisateur d'outils du moteur).</p>
 *
 * <p><b>Ressources conservées à côté du dex</b> (correctif v0.2.4) : d8 ne convertit
 * que les classes — les autres entrées des jars sources (messages localisés, tables du
 * parseur) étaient perdues au dexage, et ECJ mourait sur l'appareil au premier message
 * compilé ({@code Can't find bundle for base name …batch.messages} : un
 * {@link java.util.ResourceBundle} ne trouve que ce que le classloader sert). Or sur
 * ART le classpath de la VM moteur est fait de zips, et le {@code findResource} de
 * {@code DexPathList} sert les entrées zip d'un jar du classpath (API 28+) :
 * les jars dexés embarquent donc aussi, à côté de {@code classes.dex}, toute entrée
 * non-classe des jars sources — sauf manifeste et signatures, sans valeur une fois
 * fusionnés. {@code about.html} d'ECJ est conservé : c'est la notice EPL-2.0 exigée
 * à la redistribution (distribution.md §7).</p>
 *
 * <p><b>Composants portant l'API java.compiler</b> (correctif v0.2.6) : ART
 * n'embarque pas le module {@code java.compiler} alors qu'ECJ référence 63 de
 * ses classes — dont {@code javax.lang.model.SourceVersion} sur le chemin par
 * lots ({@code FileSystem} l'appelle à chaque compilation : crash réel sur
 * appareil, {@code Failed resolution of: Ljavax/lang/model/SourceVersion;}). Le
 * composant {@code java-compiler} embarque donc, à côté d'ECJ, l'API du module
 * extraite de la JVM d'assemblage (image {@code jrt}) — MOINS
 * {@code javax.lang.model.SourceVersion}, dont l'initialiseur statique appelle
 * {@code Runtime.version()} (absent d'ART et non redéfinissable : {@code java.*}
 * est interdit dans un dex), remplacé par la réécriture de
 * {@code --compat-art} compilée par ECJ avec {@code android.jar} en chemin
 * d'amorçage. Un garde-fou vérifie ensuite que TOUTE classe de l'API référencée
 * par ECJ est servie par le jar produit (voir
 * {@link #vérifierRéférencesApi}).</p>
 *
 * <p><b>StAX et surface javax du compilateur Kotlin</b> (correctif v0.2.14,
 * rapport appareil v0.2.13 : {@code NoClassDefFoundError
 * javax/xml/stream/XMLStreamException} dans {@code PluginDescriptorLoader} —
 * le cœur IntelliJ embarqué lit ses descripteurs de plugins avec l'API StAX,
 * présente dans le JDK desktop mais absente d'Android, qui ne fournit que
 * SAX/DOM/XmlPullParser) : l'ensemble {@code --kotlin} est complété par un jar
 * assemblé ici (voir {@link #assemblerSurfaceJavaxKotlin}) portant (1) l'API
 * StAX standalone JSR-173 et son implémentation aalto — fournies par la
 * configuration Gradle {@code kotlinCompiler}, le FactoryFinder du jar
 * autonome trouvant l'usine aalto par {@code META-INF/services} contrairement
 * à celui du JDK ; (2) la surface javax du JDK que le compilateur exige AU
 * CHARGEMENT de classes ({@code javax.swing.Icon},
 * {@code javax.management.NotificationListener/NotificationFilter/Notification},
 * extraits des modules {@code java.desktop}/{@code java.management} de l'image
 * {@code jrt} — les interfaces mères DummyIcon, ScalableIcon, ReplaceableIcon,
 * CompositeIcon étendent {@code Icon}, et {@code LowMemoryWatcherManager$3}
 * implémente {@code NotificationListener} : constats d'audit du jar 2.0.21) ;
 * (3) les shims headless de {@code --compat-art-kotlin} compilés par ECJ contre
 * {@code android.jar} ({@code javax.swing.SwingUtilities}, touché dès
 * l'enregistrement des points d'extension ; {@code jdk.jfr.*} no-op, préventif).
 * Un garde-fou vérifie que TOUTE classe {@code javax/xml/stream/} référencée
 * par l'ensemble est servie (voir {@link #vérifierRéférencesStax}) — le crash
 * v0.2.13 doit devenir impossible à PUBLIER, pas seulement corrigé une fois.</p>
 *
 * <p>Usage :</p>
 * <pre>
 *   java jo.forge.setup.packaging.ComponentsPackager
 *       --output &lt;répertoire&gt; --version &lt;x.y.z&gt;
 *       --d8 &lt;r8.jar&gt; --android-jar &lt;android.jar&gt; [--min-api 28]
 *       [--engine jar1 jar2 …] [--compiler ecj.jar]
 *       [--compat-art &lt;répertoire de sources&gt;]
 *       [--compat-art-kotlin &lt;répertoire de sources&gt;]
 *       [--dexer r8.jar] [--signer apksig.jar] [--aapt2 binaire --abi arm64-v8a]
 *       [--aapt2-version &lt;base&gt;] [--kotlin jar1 jar2 …]
 *       [--compose-plugin &lt;jar du plugin compilateur Compose&gt;]
 *       [--tools-url &lt;URL de base des composants d'outils&gt;]
 *       [--private-key &lt;pkcs8-b64&gt;] [--without-android-tools]
 * </pre>
 *
 * <p><b>Invariant d'archive finale</b> (correctif v0.2.20, rapport appareil v0.2.19 :
 * le plugin compilateur Compose manquait à l'appareil alors que le diagnostic y
 * renvoyait — la réparation re-servait le cache au même contenu périmé) :
 * l'entrée de manifeste d'un composant (taille, somme, empreinte de contenu) est
 * calculée sur l'archive FINALE, après que TOUTES ses entrées y sont posées —
 * le plugin Compose est embarqué dans la même passe d'empaquetage que le jar
 * dexé principal, et AUCUNE écriture postérieure n'existe (l'ajouteur tardif
 * d'entrée est retiré ; la cohérence est de plus VÉRIFIÉE à l'installation par
 * {@code EngineInstaller}, qui refuse une archive dont l'empreinte ne correspond
 * pas au manifeste signé).</p>
 *
 * <p><b>Versions dérivées du contenu</b> (v0.2.9, économie de données mobiles) :
 * les composants d'outils ({@code aapt2-&lt;abi&gt;}, {@code platform-&lt;api&gt;}) ne portent
 * PLUS la version du moteur — qui changeait à chaque publication quand bien même
 * leur contenu était identique, forçant l'appareil à tout re-télécharger. Leur
 * version est dérivée de la somme de leur archive : {@code <base>.&lt;somme8&gt;} (ex.
 * {@code 34.0.0.3f2a1b9c} pour platform-34, {@code 1.1.0.9c8d7e6f} pour aapt2) —
 * elle ne change QUE quand le contenu change. La base sémantique de platform est
 * {@code &lt;api&gt;.0.0} ; celle d'aapt2 vient de {@code --aapt2-version} (version
 * amont du prébuilt, défaut {@code 1.0.0}). Chaque composant porte enfin son
 * empreinte de contenu ({@link EmpreinteContenu}) : c'est elle qui permet à
 * l'installateur de réutiliser les fichiers déjà présents sur l'appareil.</p>
 *
 * <p>{@code --tools-url} (base sans slash final, ex.
 * {@code …/releases/download/outils}) héberge les composants d'outils sur une
 * version GitHub DÉDIÉE et pérenne : un manifeste v0.2.10 peut référencer l'archive
 * publiée en v0.2.9 sans la re-téléverser. Sans l'option, l'URL reste celle de la
 * version du moteur (les composants sont alors téléversés avec chaque version —
 * comportement historique, utile au développement local).
 * {@code --kotlin} assemble le composant {@code kotlin-compiler} (compilateur Kotlin
 * embarqué, feuille de route langages — v0.2.9).</p>
 *
 * <p>{@code --ksp} assemble le composant {@code ksp} (frontal autonome KSP2,
 * v0.4.5) : le jar {@code symbol-processing-aa-embeddable} y est PATCHÉ pour
 * ART AVANT le dexage (voir {@link #patcherFrontalKsp}) — sa plateforme
 * IntelliJ relocalisée ({@code ksp.com.intellij.*}) référence
 * {@code java.awt.EventQueue} (le crash {@code di:kspKotlin} du rapport
 * appareil du 2026-12-09), {@code javax.swing}, {@code java.beans},
 * {@code java.lang.management} et {@code javax.management}, tous absents
 * d'ART : le patcheur les remplace par les shims auto-suffisants
 * {@code jo.forge.ksppart.compat} (liste versionnée, décision D-42 — même
 * savoir-faire que les patchs ECJ et compilateur Kotlin).</p>
 *
 * <p>{@code --without-android-tools} omet les composants redistribuables de la
 * plate-forme ({@code platform-&lt;api&gt;} et {@code aapt2-&lt;abi&gt;}) tout en conservant
 * {@code android.jar} pour le DEXAGE (modélisation de bibliothèque de d8, jamais
 * redistribué). {@code platform-&lt;api&gt;} est publié depuis v0.2.7 (sans lui, ECJ ne
 * résout pas {@code java.lang.Object} sur ART) et {@code aapt2-&lt;abi&gt;} depuis
 * v0.2.8 (prébuilt Android du projet ReVanced/aapt2 — le binaire des build-tools
 * Google est x86_64/Linux, inutilisable sur appareil) ; l'option reste la porte
 * de sortie explicite de la chaîne (garde juridique, réseau indisponible).</p>
 */
public final class ComponentsPackager {

    /** Horodatage fixe des entrées de zip (déterminisme des composants). */
    private static final long TIMESTAMP_FIXED = 315532800000L;

    /** Délai maximal d'un passage d8 (le gros jar, r8, prend environ une minute). */
    private static final long TIMEOUT_D8_MS = TimeUnit.MINUTES.toMillis(10);

    /** Paquets de l'API java.compiler, absents d'ART (module non embarqué). */
    private static final List<String> PREFIXES_API = List.of(
            "javax/lang/model/", "javax/annotation/processing/", "javax/tools/");

    /** Classe de l'API réécrite pour ART (l'original lit {@code Runtime.version()}). */
    static final String SOURCE_VERSION_REWRITTEN = "javax/lang/model/SourceVersion";

    /**
     * Paquet StAX servi par le composant kotlin-compiler (absent d'ART — le cœur
     * IntelliJ embarqué lit ses descripteurs de plugins avec, crash appareil
     * v0.2.13).
     */
    private static final String PREFIX_STAX = "javax/xml/stream/";

    /**
     * Surface javax du JDK exigée AU CHARGEMENT par le compilateur Kotlin
     * embarqué : chemin de classe vers module {@code jrt} (Icon : interfaces
     * mères de DummyIcon/ScalableIcon/ReplaceableIcon/CompositeIcon — le
     * vérifieur d'ART refuse un supertype absent ; Notification* :
     * {@code LowMemoryWatcherManager$3} implémente NotificationListener).
     * NotificationEmitter est délibérément ÉCARTÉ : référencé dans un seul
     * corps de méthode jamais exécuté headless (audit du jar 2.0.21), et
     * l'embarquer tirerait la chaîne NotificationBroadcaster →
     * MBeanNotificationInfo.
     */
    private static final Map<String, String> SURFACE_JAVAX_KOTLIN = Map.of(
            "javax/swing/Icon.class", "java.desktop",
            "javax/management/NotificationListener.class", "java.management",
            "javax/management/NotificationFilter.class", "java.management",
            "javax/management/Notification.class", "java.management");

    /** Notice OpenJDK embarquée dans le jar API (distribution.md §7). */
    private static final String NOTICE_OPENJDK = ""
            + "L'API javax.lang.model / javax.annotation.processing / javax.tools de ce\n"
            + "fichier provient du module java.compiler de l'OpenJDK (GPLv2 avec\n"
            + "exception de classpath), extraite à l'assemblage par Forge.\n"
            + "javax.lang.model.SourceVersion est une réécriture ART-sûre de Forge\n"
            + "(Apache-2.0) : l'original appelle Runtime.version(), absent d'ART.\n"
            + "javax.lang.model.util.Elements$DocCommentKind (née au JDK 23) est\n"
            + "une addition écrite à la main par Forge (Apache-2.0) : la JVM\n"
            + "d'assemblage épinglée (JDK 17) ne la porte pas, l'ECJ 3.40 la\n"
            + "référence (correctif v0.4.9).\n";

    /**
     * Notice trove4j embarquée dans le jar du composant kotlin-compiler
     * (distribution.md §7) : le jar Maven ne porte AUCUNE licence, et LGPL-2.1
     * exige notice et offre de source à la redistribution. Le compilateur Kotlin
     * meurt sans ces classes (gnu/trove/TObjectHashingStrategy, constat v0.2.9).
     */
    private static final String NOTICE_TROVE4J = ""
            + "Ce fichier contient des classes de trove4j (org.jetbrains.intellij.deps:trove4j:1.0.20200330,\n"
            + "fourche JetBrains de GNU Trove), sous licence GNU LESSER GENERAL PUBLIC LICENSE 2.1.\n"
            + "Le jar Maven d'origine n'embarque aucune notice : celle-ci est ajoutée par Forge.\n"
            + "Source complète correspondante : https://github.com/JetBrains/intellij-deps-trove4j\n"
            + "(étiquette 1.0.20200330) et artefact de sources sur Maven Central.\n"
            + "Les classes sont dexées (convertis en bytecode ART) — le jar d'origine et sa\n"
            + "source restent disponibles aux adresses ci-dessus.\n";

    /**
     * Notice du plugin compilateur Compose embarqué (distribution.md §7) :
     * kotlin-compose-compiler-plugin-embeddable fait partie de la distribution
     * Kotlin (Apache-2.0), version VERROUILLÉE sur celle du compilateur embarqué
     * (2.0.21) — le plugin ne s'échange pas indépendamment d'elle.
     */
    private static final String NOTICE_COMPOSED_COMPILER = ""
            + "Ce fichier contient le plugin compilateur Jetpack Compose\n"
            + "(org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable,\n"
            + "Apache-2.0), dexé (converti en bytecode ART) par Forge : il transforme\n"
            + "les fonctions @Composable à la compilation. Sa version est celle du\n"
            + "compilateur Kotlin embarqué dans ce composant — elles sont livrées\n"
            + "ensemble par la distribution Kotlin. Le jar d'origine et ses sources\n"
            + "restent disponibles sur Maven Central.\n";

    /**
     * Notice du plugin compilateur kotlinx.serialization embarqué (chantier 10,
     * distribution.md §7) : même règle que le plugin Compose — Apache-2.0,
     * version VERROUILLÉE sur celle du compilateur embarqué, vérifiée à
     * l'assemblage (le manifeste des deux jars doit coïncider).
     */
    private static final String NOTICE_SERIALIZATION_COMPILER = ""
            + "Ce fichier contient le plugin compilateur kotlinx.serialization\n"
            + "(org.jetbrains.kotlin:kotlin-serialization-compiler-plugin-embeddable,\n"
            + "Apache-2.0), dexé (converti en bytecode ART) par Forge : il génère les\n"
            + "sérialiseurs des classes @Serializable à la compilation. Sa version est\n"
            + "celle du compilateur Kotlin embarqué dans ce composant — elle est\n"
            + "vérifiée à l'assemblage. Le jar d'origine et ses sources restent\n"
            + "disponibles sur Maven Central.\n";

    /**
     * Notice du plugin compilateur parcelize embarqué (chantier 10,
     * distribution.md §7) : même règle que le plugin Compose — Apache-2.0,
     * version VERROUILLÉE sur celle du compilateur embarqué, vérifiée à
     * l'assemblage.
     */
    private static final String NOTICE_PARCELIZE_COMPILER = ""
            + "Ce fichier contient le plugin compilateur parcelize\n"
            + "(org.jetbrains.kotlin:kotlin-parcelize-compiler, Apache-2.0), dexé\n"
            + "(converti en bytecode ART) par Forge : il génère writeToParcel et\n"
            + "CREATOR des classes @Parcelize à la compilation. Sa version est celle\n"
            + "du compilateur Kotlin embarqué dans ce composant — elle est vérifiée\n"
            + "à l'assemblage. Le jar d'origine et ses sources restent disponibles\n"
            + "sur Maven Central.\n";

    /**
     * Notice du runtime parcelize embarqué (chantier 10, distribution.md §7) :
     * le jar reste BRUT (une entrée de classpath de COMPILATION, jamais un
     * dex) — ajouté au classpath en compileOnly quand le plugin est déclaré.
     */
    private static final String NOTICE_PARCELIZE_RUNTIME = ""
            + "Ce fichier contient le runtime parcelize\n"
            + "(org.jetbrains.kotlin:kotlin-parcelize-runtime, Apache-2.0), tel quel :\n"
            + "il rejoint le classpath de COMPILATION des modules qui déclarent le\n"
            + "plugin parcelize (en compileOnly, comme le fait le plugin Gradle —\n"
            + "l'annotation @Parcelize y vit). Le jar d'origine et ses sources\n"
            + "restent disponibles sur Maven Central.\n";

    /**
     * Notice KSP embarquée dans le jar du composant ksp (la redistribution
     * l'exige, distribution.md §7 — Apache-2.0).
     */
    private static final String NOTICE_KSP = ""
            + "Ce fichier contient le frontal autonome Kotlin Symbol Processing\n"
            + "KSP2 (com.google.devtools.ksp:symbol-processing-aa-embeddable,\n"
            + "Apache-2.0, Copyright 2020 Google LLC), l'API fine\n"
            + "(symbol-processing-api) et la configuration\n"
            + "(symbol-processing-common-deps), dexés (convertis en bytecode\n"
            + "ART) par Forge : il exécute les processeurs KSP\n"
            + "(ksp 'g:a:v') d'avant la compilation. L'API d'analyse du frontal est\n"
            + "relocalisée sous le préfixe ksp/ — aucune collision avec le\n"
            + "compilateur Kotlin embarqué. Les jars d'origine et leurs sources\n"
            + "restent disponibles sur Maven Central.\n";

    /**
     * Les MARQUEURS DE RESSOURCE du frontal KSP (rapport appareil du
     * 2026-12-09, 19:01, kotlin-hilt) : le frontal relocalise le compilateur
     * Kotlin sous {@code ksp/} et, à l'ouverture de son environnement,
     * {@code KotlinCoreEnvironment} localise la racine du plugin par
     * {@code PathUtil.getResourcePathForClass(CompilerSystemProperties.class)}
     * — un {@code getResource("/ksp/.../CompilerSystemProperties.class")}.
     * Sur la JVM, l'entrée {@code .class} du jar sert de ressource ; sur ART,
     * le composant est DEXÉ et les entrées {@code .class} ont disparu : la
     * ressource est introuvable, le frontal meurt avant la génération
     * ({@code Resource not found: /ksp/org/jetbrains/kotlin/cli/common/
     * CompilerSystemProperties.class}). Les deux entrées ci-dessous, posées à
     * côté du dex, rendent la ressource localisable SANS charger une classe :
     * {@code getResource} trouve l'entrée, {@code PathManager} en tire la
     * racine (le jar lui-même), et le frontal y lit
     * {@code META-INF/extensions/compiler.xml} (conservé par le packager).
     * Le second marqueur couvre {@code PathUtil.pathUtilJar}, appelé par le
     * chemin {@code kotlinPathsForCompiler} du même compilateur relocalisé.
     */
    private static final Map<String, byte[]> MARQUEURS_RESSOURCES_KSP = Map.of(
            "ksp/org/jetbrains/kotlin/cli/common/CompilerSystemProperties.class",
            new byte[0],
            "ksp/org/jetbrains/kotlin/utils/PathUtil.class", new byte[0]);

    /**
     * Notice StAX embarquée dans le jar du composant kotlin-compiler
     * (distribution.md §7) : l'API (JSR-173 standalone) est doublement
     * licenciée et l'implémentation aalto/stax2 est Apache-2.0.
     */
    private static final String NOTICE_STAX = ""
            + "Ce fichier contient l'API StAX et son implémentation, servies au compilateur\n"
            + "Kotlin embarqué sur ART (le cœur IntelliJ lit ses descripteurs de plugins avec\n"
            + "StAX, absent d'Android) :\n"
            + "- javax.xml.stream:stax-api:1.0-2 (API seule, JSR-173) — double licence\n"
            + "  GPLv2 / CDDL-1.0 déclarée par son POM Maven ; redistribution retenue ici\n"
            + "  sous CDDL-1.0. Source correspondante : projet GlassFish stax (API JSR-173) ;\n"
            + "- com.fasterxml:aalto-xml:1.3.0 (Apache-2.0), source\n"
            + "  https://github.com/FasterXML/woodstox (module aalto) ;\n"
            + "- org.codehaus.woodstox:stax2-api:4.2.1 (BSD 2-clauses, notice du jar).\n"
            + "L'API STANDALONE est requise (pas celle du JDK) : son FactoryFinder autonome\n"
            + "trouve l'usine aalto par META-INF/services, contrairement à celui du JDK qui\n"
            + "appelle des classes com.sun/jdk.xml inexistantes sur ART. Les classes sont\n"
            + "dexées (converties en bytecode ART) ; les jars d'origine et leurs sources\n"
            + "restent disponibles sur Maven Central.\n";

    /**
     * Notice OpenJDK de la surface javax embarquée dans le jar du composant
     * kotlin-compiler (distribution.md §7) : mêmes termes que l'API
     * java.compiler du composant java-compiler (v0.2.6).
     */
    private static final String NOTICE_OPENJDK_JAVAX_KOTLIN = ""
            + "Les classes javax.swing.Icon, javax.management.NotificationListener,\n"
            + "javax.management.NotificationFilter et javax.management.Notification de ce\n"
            + "fichier proviennent des modules java.desktop et java.management de l'OpenJDK\n"
            + "(GPLv2 avec exception de classpath), extraites à l'assemblage par Forge :\n"
            + "le compilateur Kotlin embarqué les exige au CHARGEMENT de classes (DummyIcon,\n"
            + "ScalableIcon, ReplaceableIcon, CompositeIcon étendent javax.swing.Icon ;\n"
            + "LowMemoryWatcherManager$3 implémente NotificationListener — audit du jar\n"
            + "2.0.21). javax.swing.SwingUtilities et les classes jdk.jfr.* sont des shims\n"
            + "headless de Forge (Apache-2.0) — sources dans le dépôt du projet,\n"
            + "setup/src/compatArtKotlin/java/.\n";

    private ComponentsPackager() {
    }

    /**
     * Point d'entrée de l'assembleur.
     *
     * @param args arguments nommés (voir la javadoc de classe).
     * @throws Exception en cas d'échec (message lisible, code 1).
     */
    public static void main(String[] args) throws Exception {
        Map<String, List<String>> options = readArguments(args);
        Path output = Path.of(mandatory(options, "output"));
        String version = mandatory(options, "version");
        Path of8 = Path.of(mandatory(options, "d8"));
        Path androidJar = options.containsKey("android-jar")
                ? Path.of(mandatory(options, "android-jar")) : null;
        boolean withoutToolsAndroid = options.containsKey("without-android-tools");
        String keyPrivate = options.containsKey("private-key")
                ? Files.readString(Path.of(mandatory(options, "private-key"))) : null;
        // Base sémantique des versions dérivées (aapt2 : version amont du prébuilt).
        String baseAapt2 = options.getOrDefault("aapt2-version", List.of("1.0.0")).get(0);
        // Séquence anti-recul (constat M-2) : numéro monotone signé avec le
        // manifeste — la CI passe son numéro d'exécution ; sans lui, manifeste sans
        // séquence (les coquilles antérieures l'ignorent, l'anti-recul est inerte).
        long sequence = options.containsKey("sequence")
                ? Long.parseLong(mandatory(options, "sequence")) : 0L;
        // Hébergement pérenne des composants d'outils (release GitHub « outils ») :
        // null = URL de la version du moteur (comportement historique).
        String urlTools = options.containsKey("tools-url")
                ? mandatory(options, "tools-url") : null;
        Files.createDirectories(output);

        List<ComponentManifest> components = new ArrayList<>();
        Path dirCompatArt = options.containsKey("compat-art")
                ? Path.of(mandatory(options, "compat-art")) : null;
        if (options.containsKey("engine")) {
            components.add(componentDexed(output, version, "engine-core",
                    "cœur du moteur (contrat, json, client, pipelines)",
                    List.of(), of8, androidJar, jars(options, "engine")));
        }
        if (options.containsKey("compiler")) {
            List<Path> jarsCompiler = new ArrayList<>(jars(options, "compiler"));
            if (dirCompatArt != null) {
                if (androidJar == null || !Files.isRegularFile(androidJar)) {
                    throw new IOException("--compat-art exige --android-jar "
                            + "(chemin d'amorçage de la compilation des sources de "
                            + "compatibilité)");
                }
                jarsCompiler.add(assembleApiCompiler(jarsCompiler,
                        androidJar, dirCompatArt));
            }
            components.add(componentDexed(output, version, "java-compiler",
                    "compilateur Java embarqué (ECJ) et API java.compiler pour ART",
                    List.of("engine-core"),
                    of8, androidJar, jarsCompiler));
        }
        if (options.containsKey("dexer")) {
            components.add(componentDexed(output, version, "dexer",
                    "convertisseur de bytecode (d8/R8)", List.of("engine-core"),
                    of8, androidJar, jars(options, "dexer")));
        }
        if (options.containsKey("signer")) {
            components.add(componentDexed(output, version, "signer",
                    "signature d'APK (apksig)", List.of("engine-core"),
                    of8, androidJar, jars(options, "signer")));
        }
        if (options.containsKey("kotlin")) {
            List<Path> jarsKotlin = new ArrayList<>(jars(options, "kotlin"));
            Path dirCompatKotlin = options.containsKey("compat-art-kotlin")
                    ? Path.of(mandatory(options, "compat-art-kotlin")) : null;
            if (dirCompatKotlin != null) {
                // Mêmes exigences que --compat-art pour java-compiler : ECJ compile
                // les shims, android.jar est leur chemin d'amorçage.
                if (androidJar == null || !Files.isRegularFile(androidJar)) {
                    throw new IOException("--compat-art-kotlin exige --android-jar "
                            + "(chemin d'amorçage de la compilation des shims)");
                }
                if (!options.containsKey("compiler")) {
                    throw new IOException("--compat-art-kotlin exige --compiler "
                            + "(ECJ compile les shims headless)");
                }
                jarsKotlin.add(assembleSurfaceJavaxKotlin(
                        jars(options, "compiler"), androidJar,
                        dirCompatKotlin));
            }
            // Correctif de l'issue forge #2 : le jar du compilateur Kotlin est
            // PATCHÉ pour ART (java.lang.management absent, indéfinissable
            // dans un dex) AVANT le dexage — remap vers les shims
            // jo.forge.kotlart.compat (décision D-42, garde ciblée).
            patcherCompilateurKotlin(jarsKotlin);
            verifyReferencesStax(jarsKotlin);
            // Plugin compilateur Compose (v0.2.15) : un SECOND jar dexé du même
            // composant, lib/compose-compiler.jar. Pourquoi séparé du gros jar : le
            // compilateur lit le descripteur de services DANS le fichier passé à
            // -Xplugin — un jar fusionné mélangerait ses descripteurs à ceux du
            // compilateur ; et ses classes doivent AUSSI être servies par le
            // classpath du moteur (délégation parente du chargeur de plugins sur
            // ART, où les octets .class d'un jar ne se définissent pas) — la
            // session pose tout lib/*.jar au CLASSPATH.
            //
            // Correctif v0.2.20 (rapport appareil v0.2.19) : le jar est dexé et
            // prêt AVANT l'assemblage du composant, embarqué dans la MÊME passe
            // d'empaquetage — l'entrée de manifeste (taille, somme, empreinte de
            // contenu) décrit l'archive FINALE, plugin compris. L'ordre historique
            // (manifeste calculé, PUIS plugin ajouté à l'archive) publiait un
            // manifeste décrivant un contenu sans plugin : l'appareil servait le
            // cache au contenu périmé (même empreinte — le bouton Réparer avec) et
            // le plugin n'atteignait JAMAIS l'appareil ; une installation fraîche,
            // elle, échouait sur la somme de l'archive publiée.
            Map<String, Path> filesAdditional = new LinkedHashMap<>();
            String versionCompiler = versionImplementation(jarsKotlin,
                    "kotlin-compiler-embeddable");
            if (options.containsKey("compose-plugin")) {
                if (androidJar == null || !Files.isRegularFile(androidJar)) {
                    throw new IOException("--compose-plugin exige --android-jar "
                            + "(dexage du plugin)");
                }
                Path jarPlugin = Path.of(mandatory(options, "compose-plugin"));
                verifyPluginComposed(jarPlugin);
                verifyAlignmentCompiler(jarPlugin, versionCompiler,
                        "plugin Compose");
                Path work = Files.createTempDirectory("forge-dex-compose");
                List<Path> dexed = dexer(of8, androidJar, List.of(jarPlugin), work,
                        "compose-compiler");
                Path jarDexed = Files.createTempFile("forge-compose-dexe", ".jar");
                writeJarDexed(dexed, List.of(jarPlugin), Map.of(
                        "META-INF/notice-compose-compiler.txt",
                        NOTICE_COMPOSED_COMPILER), jarDexed);
                filesAdditional.put("lib/compose-compiler.jar", jarDexed);
                System.out.println("[composant kotlin-compiler] plugin Compose dexé "
                        + "-> lib/compose-compiler.jar (" + Files.size(jarDexed)
                        + " octets, " + dexed.size() + " dex)");
            }
            // Chantier 10 : les plugins compilateur serialization et parcelize,
            // même mécanisme que Compose (jar dexé dans lib/, descripteurs de
            // services conservés) — et le RUNTIME parcelize, BRUT (une entrée
            // de classpath de compilation, jamais un dex). Les versions sont
            // VERROUILLÉES sur celle du compilateur embarqué : un manifeste qui
            // diverge échoue l'assemblage (critère du chantier 10 — jamais un
            // plugin chargé silencieusement désaligné).
            if (options.containsKey("serialization-plugin")) {
                if (androidJar == null || !Files.isRegularFile(androidJar)) {
                    throw new IOException("--serialization-plugin exige --android-jar "
                            + "(dexage du plugin)");
                }
                Path jarPlugin = Path.of(
                        mandatory(options, "serialization-plugin"));
                verifyCompilerPlugin(jarPlugin,
                        "org/jetbrains/kotlinx/serialization/compiler/extensions/"
                                + "SerializationComponentRegistrar.class",
                        "plugin serialization");
                verifyAlignmentCompiler(jarPlugin, versionCompiler,
                        "plugin serialization");
                Path work = Files.createTempDirectory("forge-dex-serialization");
                List<Path> dexed = dexer(of8, androidJar, List.of(jarPlugin), work,
                        "kotlinx-serialization-compiler-plugin");
                Path jarDexed = Files.createTempFile("forge-serialization-dexe",
                        ".jar");
                writeJarDexed(dexed, List.of(jarPlugin), Map.of(
                        "META-INF/notice-serialization-compiler.txt",
                        NOTICE_SERIALIZATION_COMPILER), jarDexed);
                filesAdditional.put("lib/kotlinx-serialization-compiler-plugin.jar",
                        jarDexed);
                System.out.println("[composant kotlin-compiler] plugin serialization"
                        + " dexé -> lib/kotlinx-serialization-compiler-plugin.jar ("
                        + Files.size(jarDexed) + " octets, " + dexed.size()
                        + " dex)");
            }
            if (options.containsKey("parcelize-plugin")) {
                if (androidJar == null || !Files.isRegularFile(androidJar)) {
                    throw new IOException("--parcelize-plugin exige --android-jar "
                            + "(dexage du plugin)");
                }
                Path jarPlugin = Path.of(mandatory(options, "parcelize-plugin"));
                verifyCompilerPlugin(jarPlugin,
                        "org/jetbrains/kotlin/parcelize/ParcelizeComponentRegistrar"
                                + ".class",
                        "plugin parcelize");
                verifyAlignmentCompiler(jarPlugin, versionCompiler,
                        "plugin parcelize");
                Path work = Files.createTempDirectory("forge-dex-parcelize");
                List<Path> dexed = dexer(of8, androidJar, List.of(jarPlugin), work,
                        "parcelize-compiler");
                Path jarDexed = Files.createTempFile("forge-parcelize-dexe", ".jar");
                writeJarDexed(dexed, List.of(jarPlugin), Map.of(
                        "META-INF/notice-parcelize-compiler.txt",
                        NOTICE_PARCELIZE_COMPILER), jarDexed);
                filesAdditional.put("lib/parcelize-compiler.jar", jarDexed);
                System.out.println("[composant kotlin-compiler] plugin parcelize"
                        + " dexé -> lib/parcelize-compiler.jar ("
                        + Files.size(jarDexed) + " octets, " + dexed.size()
                        + " dex)");
                if (options.containsKey("parcelize-runtime")) {
                    // Le runtime reste BRUT : une entrée de classpath de
                    // COMPILATION (les compilateurs lisent ses entrées .class),
                    // jamais un dex.
                    Path jarRuntime = Path.of(
                            mandatory(options, "parcelize-runtime"));
                    verifyParcelizeRuntime(jarRuntime);
                    filesAdditional.put("lib/kotlin-parcelize-runtime.jar",
                            jarRuntime);
                    System.out.println("[composant kotlin-compiler] runtime parcelize"
                            + " embarqué brut -> lib/kotlin-parcelize-runtime.jar ("
                            + Files.size(jarRuntime) + " octets)");
                }
            }
            components.add(componentDexed(output, version, "kotlin-compiler",
                    "compilateur Kotlin embarqué (kotlin-compiler-embeddable, StAX "
                            + "et surface javax pour ART) — expérimental, validation "
                            + "ART en cours",
                    List.of("engine-core"),
                    of8, androidJar, jarsKotlin,
                    Map.of("META-INF/notice-trove4j.txt", NOTICE_TROVE4J,
                            "META-INF/notice-stax.txt", NOTICE_STAX),
                    filesAdditional));
        }
        if (options.containsKey("ksp")) {
            // Le frontal autonome KSP2 (v0.4.5, D-29) : l'API d'analyse y est
            // RELOCALISÉE sous ksp/ (aucune collision avec le composant
            // kotlin-compiler, qui reste requis pour sa stdlib dexée). Le
            // moteur le localise par convention (lib/ksp.jar — la sonde par
            // classe du classpath ne voit pas un jar dexé, ses entrées .class
            // ont disparu au dexage).
            // Mission « parler Gradle » (2026-12-09, rapport appareil
            // kotlin-hilt) : le frontal est PATCHÉ pour ART AVANT le
            // dexage — la plateforme IntelliJ relocalisée (ksp.com.intellij.*)
            // référence java.awt.EventQueue (le crash di:kspKotlin),
            // javax.swing, java.beans, java.lang.management, javax.management.
            List<Path> jarsKsp = jars(options, "ksp");
            patcherFrontalKsp(jarsKsp);
            components.add(componentDexed(output, version, "ksp",
                    "frontal autonome KSP2 (symbol-processing-aa-embeddable"
                            + " 2.2.10-2.0.2, la version du compilateur embarqué"
                            + " — montée v0.4.9, API d'analyse relocalisée, patchée"
                            + " ART java.awt/swing/beans/management) — la"
                            + " génération de code Kotlin/Java d'avant compilation",
                    List.of("engine-core", "kotlin-compiler"),
                    of8, androidJar, jarsKsp,
                    Map.of("META-INF/notice-ksp.txt", NOTICE_KSP)));
        }
        if (options.containsKey("aapt2") && !withoutToolsAndroid) {
            String abi = options.getOrDefault("abi", List.of("arm64-v8a")).get(0);
            components.add(componentFile(output, baseAapt2, "aapt2-" + abi,
                    "outil de ressources Android (aapt2)", List.of("engine-core"),
                    List.of(abi), Path.of(mandatory(options, "aapt2")), urlTools));
        }
        if (withoutToolsAndroid) {
            System.out.println("[avertissement] composants d'outils Android omis "
                    + "(option --sans-outils-android : garde juridique "
                    + "docs/distribution.md §7)");
        } else if (androidJar != null && Files.isRegularFile(androidJar)) {
            int api = options.containsKey("min-api")
                    ? Integer.parseInt(mandatory(options, "min-api"))
                    : versionApi(androidJar);
            components.add(componentFile(output, api + ".0.0", "platform-" + api,
                    "plate-forme Android de compilation (android.jar)",
                    List.of("engine-core"), List.of("all"), androidJar, urlTools));
        } else {
            System.err.println("[avertissement] android.jar absent : composant "
                    + "platform-N omis (la CI le produit avec le SDK complet)");
        }

        if (components.isEmpty()) {
            throw new IOException("aucun composant à assembler — précisez au moins "
                    + "--engine");
        }

        EngineManifest manifest = new EngineManifest(1, version, 1,
                LocalDate.now().toString(), components, sequence);
        if (sequence <= 0 && keyPrivate != null) {
            System.out.println("[avertissement] manifeste signé SANS séquence "
                    + "anti-recul — passez --sequence (numéro monotone) pour que les "
                    + "coquilles puissent refuser un manifeste ancien rejoué");
        }
        Path fileManifest = output.resolve("manifest.json");
        Files.writeString(fileManifest, ManifestCodec.write(manifest));
        System.out.println("Manifeste écrit : " + fileManifest + " ("
                + components.size() + " composants, séquence " + sequence + ")");

        if (keyPrivate != null) {
            byte[] signature = signer(fileManifest, keyPrivate);
            Path fileSignature = output.resolve("manifest.sig");
            Files.writeString(fileSignature,
                    Base64.getEncoder().encodeToString(signature));
            System.out.println("Manifeste SIGNÉ : " + fileSignature);
        } else {
            System.out.println("Manifeste non signé (aucune clé privée fournie) — "
                    + "signez-le avec ManifestTool avant publication");
        }
    }

    /**
     * Assemble un composant dexé : d8 sur les jars, classes.dex (et ses suites
     * multi-dex, classes2.dex, classes3.dex… — un gros compilateur dépasse la
     * limite de 64K méthodes d'un dex) dans un zip. La version du composant est
     * celle du moteur (c'est le moteur lui-même).
     */
    private static ComponentManifest componentDexed(Path output, String version,
            String id, String description, List<String> dependencies, Path of8,
            Path androidJar, List<Path> jars) throws IOException, InterruptedException {
        return componentDexed(output, version, id, description, dependencies, of8,
                androidJar, jars, Map.of(), Map.of());
    }

    /**
     * Assemble un composant dexé, avec des entrées de notice supplémentaires posées
     * dans le jar interne (ex. notice LGPL de trove4j pour kotlin-compiler — le jar
     * Maven n'en embarque aucune, et la redistribution l'exige, distribution.md §7).
     *
     * @param notices entrées supplémentaires du jar (chemin d'entrée vers contenu).
     */
    private static ComponentManifest componentDexed(Path output, String version,
            String id, String description, List<String> dependencies, Path of8,
            Path androidJar, List<Path> jars, Map<String, String> notices)
            throws IOException, InterruptedException {
        return componentDexed(output, version, id, description, dependencies, of8,
                androidJar, jars, notices, Map.of());
    }

    /**
     * Assemble un composant dexé AVEC fichiers additionnels de l'archive (correctif
     * v0.2.20 : le plugin compilateur Compose du composant kotlin-compiler,
     * {@code lib/compose-compiler.jar}). Les fichiers additionnels sont embarqués
     * dans la MÊME passe d'empaquetage que le jar dexé principal — l'archive
     * produite est FINALE et l'entrée de manifeste (taille, somme, empreinte de
     * contenu) la décrit telle quelle. Aucune écriture postérieure n'existe :
     * l'ajouteur tardif d'entrée, responsable du rapport appareil v0.2.19 (manifeste
     * décrivant un contenu SANS plugin, cache de l'appareil servant ce contenu
     * périmé indéfiniment), est retiré.
     *
     * @param notices             entrées supplémentaires du jar principal.
     * @param fichiersAdditionnels chemins d'entrée d'archive vers fichiers posés
     *                             tels quels (ex. jar dexé du plugin Compose).
     */
    private static ComponentManifest componentDexed(Path output, String version,
            String id, String description, List<String> dependencies, Path of8,
            Path androidJar, List<Path> jars, Map<String, String> notices,
            Map<String, Path> filesAdditional)
            throws IOException, InterruptedException {
        if (androidJar == null || !Files.isRegularFile(androidJar)) {
            throw new IOException("composant " + id + " : --android-jar requis "
                    + "pour le dexage");
        }
        Path work = Files.createTempDirectory("forge-dex-" + id);
        List<Path> dexed = dexer(of8, androidJar, jars, work, id);
        Path archive = output.resolve(id + "-" + version + ".zip");
        packJarDexed(dexed, archive, pathDexed(id), jars, notices,
                filesAdditional, marqueursRessources(id));
        System.out.println("[composant " + id + "] " + archive.getFileName() + " ("
                + Files.size(archive) + " octets, " + dexed.size() + " dex) — "
                + description);
        return manifestOf(archive, version, List.of("all"), dependencies, null);
    }

    /**
     * Les entrées de ressource à poser à côté du dex d'un composant : les
     * marqueurs du frontal KSP pour lui, rien pour les autres.
     *
     * @param id identifiant du composant.
     * @return les entrées supplémentaires (chemin vers contenu), jamais nulles.
     */
    private static Map<String, byte[]> marqueursRessources(String id) {
        return "ksp".equals(id) ? MARQUEURS_RESSOURCES_KSP : Map.of();
    }

    /**
     * Dexe des jars par d8 en sous-processus borné (tas 2 Go — mesuré pour le plus
     * gros ensemble distribué, kotlin-compiler ; 3 Go tuait le processus par le
     * tueur OOM sur les machines de 4 Go, code 137 muet), multi-dex à l'appui.
     *
     * @param travail répertoire de sortie des dex (créé s'il manque).
     * @param id      identifiant pour les messages.
     * @return les fichiers {@code classes*.dex} produits (au moins un).
     */
    private static List<Path> dexer(Path of8, Path androidJar, List<Path> jars,
                                    Path work, String id)
            throws IOException, InterruptedException {
        if (!Files.isDirectory(work)) {
            Files.createDirectories(work);
        }
        // Tas de d8 borné à 2 Go : mesuré suffisant pour le plus gros ensemble
        // distribué (kotlin-compiler, 8 jars / ~62 Mo → 6 dex, 135 s) ; 3 Go tuait
        // le processus par le tueur OOM sur les machines de 4 Go quand Gradle en
        // tenait déjà 2 (sortie vide, code 137 — le code d'un SIGKILL).
        List<String> command = new ArrayList<>(List.of(
                java(), "-Xmx2g", "-cp", of8.toString(),
                "com.android.tools.r8.D8", "--release", "--min-api", "28",
                "--lib", androidJar.toString(),
                "--output", work.toString()));
        jars.forEach(jar -> command.add(jar.toString()));
        System.out.println("[composant " + id + "] dexage de " + jars.size()
                + " jar(s)…");
        ProcessBuilder constructeur = new ProcessBuilder(command)
                .redirectErrorStream(true);
        Process process = constructeur.start();
        byte[] chatter = process.getInputStream().readAllBytes();
        boolean finished = process.waitFor(TIMEOUT_D8_MS, TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("composant " + id + " : d8 a dépassé "
                    + TimeUnit.MILLISECONDS.toMinutes(TIMEOUT_D8_MS) + " minutes");
        }
        if (process.exitValue() != 0) {
            throw new IOException("composant " + id + " : d8 a échoué (code "
                    + process.exitValue() + (process.exitValue() == 137
                    ? " — processus TUÉ, probablement le tueur OOM : baissez le tas"
                    + " ou libérez de la mémoire" : "")
                    + ") — "
                    + new String(chatter, java.nio.charset.StandardCharsets.UTF_8));
        }
        Path dex = work.resolve("classes.dex");
        if (!Files.isRegularFile(dex)) {
            throw new IOException("composant " + id + " : d8 n'a pas produit de dex");
        }
        // Suites multi-dex (classes2.dex, classes3.dex…) : d8 les produit quand le
        // code dépasse 64K méthodes — le compilateur Kotlin en fait des dizaines.
        // Toutes rejoignent le jar : le classloader d'ART les charge toutes (API 21+).
        List<Path> dexed = new ArrayList<>(List.of(dex));
        for (int index = 2; ; index++) {
            Path next = work.resolve("classes" + index + ".dex");
            if (!Files.isRegularFile(next)) {
                break;
            }
            dexed.add(next);
        }
        return dexed;
    }

    /**
     * Assemble un composant fichier unique (binaire aapt2, android.jar…). La
     * version du composant est DÉRIVÉE du contenu : {@code <base>.<somme8>} — elle
     * ne change que quand l'archive change, pour que les publications successives
     * d'un même contenu restent la même version (économie de données mobiles).
     *
     * @param sortie      répertoire de publication.
     * @param baseVersion base sémantique (ex. {@code 34.0.0}, {@code 1.1.0}).
     * @param id          identifiant du composant.
     * @param description texte de journal.
     * @param dépendances composants requis.
     * @param abis        ABI du composant.
     * @param fichier     fichier à emballer.
     * @param urlOutils   base d'URL de la release pérenne des outils, ou {@code null}
     *                   pour l'URL de la version du moteur.
     * @return l'entrée de manifeste du composant assemblé.
     * @throws IOException si l'assemblage échoue.
     */
    private static ComponentManifest componentFile(Path output, String baseVersion,
            String id, String description, List<String> dependencies,
            List<String> abis, Path file, String urlTools) throws IOException {
        // L'archive est d'abord écrite sous un nom provisoire : sa version (dérivée
        // de sa propre somme) n'est connue qu'après écriture.
        Path temporary = output.resolve(id + "-contenu.zip");
        zipFile(temporary, file, pathTool(id));
        String sum = Files2.sha256(temporary);
        String version = baseVersion + "." + sum.substring(0, 8);
        Path archive = output.resolve(id + "-" + version + ".zip");
        Files.move(temporary, archive, StandardCopyOption.REPLACE_EXISTING);
        System.out.println("[composant " + id + "] " + archive.getFileName() + " ("
                + Files.size(archive) + " octets, version dérivée du contenu) — "
                + description);
        return manifestOf(archive, version, abis, dependencies, urlTools);
    }

    /**
     * Assemble le jar de l'API java.compiler pour ART (correctif v0.2.6) :
     * classes du module extraites de l'image {@code jrt} de la JVM d'assemblage,
     * MOINS {@code javax.lang.model.SourceVersion} (fatal sur ART : son
     * initialiseur lit {@code Runtime.version()}) remplacé par la réécriture de
     * {@code dirSources} compilée par ECJ avec {@code android.jar} en chemin
     * d'amorçage.
     *
     * <p>Garde-fou : toute classe des paquets de l'API référencée par le jar du
     * compilateur doit être servie par le jar produit — sinon échec nommé de
     * l'assemblage (un ECJ futur qui référencerait une classe de plus casse la
     * chaîne de publication proprement, pas le build sur l'appareil).</p>
     *
     * @param jarsCompiler l'ensemble compilateur : le jar ECJ (compilateur ET
     *                      source des références à couvrir) et sa stdlib
     *                      accomplice — les cales d'ecj-art sont Kotlin.
     * @param androidJar     plate-forme Android (chemin d'amorçage de la compilation).
     * @param dirSources     sources de compatibilité ({@code --compat-art}).
     * @return le jar assemblé (fichier temporaire, à dexer avec ECJ).
     * @throws IOException          en cas d'échec de lecture, compilation ou vérification.
     * @throws InterruptedException si la compilation ECJ est interrompue.
     */
    static Path assembleApiCompiler(List<Path> jarsCompiler, Path androidJar,
                                     Path dirSources)
            throws IOException, InterruptedException {
        Path classesCompat = Files.createTempDirectory("forge-compat-art");
        Path jarExited = Files.createTempFile("forge-api-java-compiler", ".jar");
        compilerPerEcj(jarsCompiler, androidJar, dirSources, classesCompat);
        if (!Files.isRegularFile(classesCompat.resolve(
                SOURCE_VERSION_REWRITTEN + ".class"))) {
            throw new IOException("la compilation n'a pas produit "
                    + SOURCE_VERSION_REWRITTEN + " — sources de --compat-art inattendues");
        }
        SortedMap<String, byte[]> classes = classesApiSinceJrt();
        // La compat REMPLACE les classes du JDK : seul SourceVersion a ce droit.
        addClassesCompiled(classes, classesCompat);
        // Le garde-fou lit le jar ECJ SEUL : c'est lui qui référence l'API
        // java.compiler — la stdlib accomplice ne le référence pas.
        verifyReferencesApi(jarsCompiler.get(0), classes.keySet());
        writeJarApi(jarExited, classes);
        System.out.println("[composant java-compiler] API java.compiler pour ART : "
                + classes.size() + " classes (" + SOURCE_VERSION_REWRITTEN
                + " réécrit pour ART)");
        return jarExited;
    }

    /**
     * Correctif de l'issue forge #2 (« Failed resolution of:
     * Ljava/lang/management/ManagementFactory; », rapports appareil du
     * 2026-12-07) : patche le jar {@code kotlin-compiler-embeddable} pour ART.
     *
     * <p>{@code java.lang.management} est une API JVM de bureau et
     * {@code java.*} ne peut pas être défini dans un dex : le patcheur du
     * module {@code :ecj-art} (décision D-42, même savoir-faire que le patch
     * ECJ) REMPLACE les références par les shims {@code jo.forge.kotlart.compat}
     * (valeurs neutres), embarqués dans le jar patché — liste de shims
     * versionnée par version du compilateur, garde ciblée (seuls les types
     * visés doivent disparaître), version injectée au manifeste (correctif
     * « kotlinc 0.0 »).</p>
     *
     * <p>La liste est extraite du classpath (ressource du module :ecj-art) :
     * toute montée de version du compilateur sans liste correspondante échoue
     * ici — un re-scan et une révision de la liste sont exigés.</p>
     *
     * @param jarsKotlin la liste des jars de l'ensemble --kotlin ; l'entrée du
     *   compilateur est REMPLACÉE par le jar patché.
     * @throws IOException si le jar du compilateur est introuvable, si aucune
     *   liste de shims ne correspond à sa version, ou si le patcheur refuse
     *   (re-scan résiduel — transformation incomplète).
     */
    private static void patcherCompilateurKotlin(List<Path> jarsKotlin) throws IOException {
        int indexCompilateur = -1;
        for (int i = 0; i < jarsKotlin.size(); i++) {
            if (jarsKotlin.get(i).getFileName().toString()
                    .startsWith("kotlin-compiler-embeddable-")) {
                indexCompilateur = i;
                break;
            }
        }
        if (indexCompilateur < 0) {
            throw new IOException("jar kotlin-compiler-embeddable introuvable dans "
                    + "--kotlin : le patch ART java.lang.management est obligatoire "
                    + "(issue forge #2)");
        }
        Path jarCompilateur = jarsKotlin.get(indexCompilateur);
        String version = jarCompilateur.getFileName().toString()
                .substring("kotlin-compiler-embeddable-".length())
                .replaceFirst("\\.jar$", "");

        String ressource = "jo/forge/kotlart/liste-shims-kotlin-" + version + ".txt";
        Path fichierListe = Files.createTempFile("liste-shims-kotlin-" + version, ".txt");
        fichierListe.toFile().deleteOnExit();
        try (var entree = ComponentsPackager.class.getClassLoader()
                .getResourceAsStream(ressource)) {
            if (entree == null) {
                throw new IOException("aucune liste de shims pour le compilateur Kotlin "
                        + version + " (ressource " + ressource + " absente du classpath) : "
                        + "un re-scan du jar et une révision de la liste sont exigés "
                        + "(décision D-42) — refus d'assembler un composant qui échouerait "
                        + "sur ART (issue forge #2)");
            }
            Files.copy(entree, fichierListe, StandardCopyOption.REPLACE_EXISTING);
        }

        Path jarPathe = Files.createTempFile(
                "kotlin-compiler-embeddable-" + version + "-art", ".jar");
        jarPathe.toFile().deleteOnExit();
        Path racineShims;
        try {
            racineShims = Path.of(PatcheurJar.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
        } catch (java.net.URISyntaxException syntaxe) {
            throw new IOException("code source du patcheur introuvable : " + syntaxe.getMessage(), syntaxe);
        }
        ListeShims liste = ListeShims.charger(fichierListe, "kotlin-" + version);
        RapportPatch rapport = new PatcheurJar(
                jarCompilateur, racineShims, jarPathe, liste,
                /* gardeCiblee */ true,
                /* paquetShims */ "jo/forge/kotlart/compat",
                /* versionAInjector */ version,
                /* enteteRegistre */ "Jar kotlin-compiler-embeddable MODIFIÉ par le "
                        + "patcheur ecj-art du dépôt jjoblab/forge (Apache-2.0). "
                        + "Artefact amont : " + jarCompilateur
                        + " (org.jetbrains.kotlin:kotlin-compiler-embeddable " + version
                        + ", Apache-2.0 — JetBrains). Correctif de l'issue forge #2 : "
                        + "remplacements du paquet java.lang.management (absent d'ART, "
                        + "indéfinissable dans un dex) par les shims jo.forge.kotlart.compat. "
                        + "Les sources amont non modifiées sont disponibles sur Maven Central "
                        + "(org.jetbrains.kotlin:kotlin-compiler-embeddable)."
        ).patcher();

        jarsKotlin.set(indexCompilateur, jarPathe);
        System.out.println("patch ART compilateur Kotlin (" + version + ", issue #2) : "
                + rapport.getClassesPatchees().size() + " classe(s) patchée(s), "
                + rapport.getShimsEmbarques().size() + " shim(s) embarqué(s) -> "
                + jarPathe.getFileName());
    }

    /**
     * Le mur KSP sur l'appareil (rapport du 2026-12-09, projet kotlin-hilt) :
     * patche le jar du frontal KSP2 pour ART.
     *
     * <p>Le frontal autonome ({@code symbol-processing-aa-embeddable})
     * embarque la plateforme IntelliJ RELOCALISÉE ({@code ksp.com.intellij.*})
     * qui référence des API JVM absentes d'ART — le crash était
     * {@code NoClassDefFoundError: java/awt/EventQueue} dans
     * {@code EDT.isCurrentThreadEdt} (KotlinSymbolProcessing.maybeRunInWriteAction).
     * Le patcheur du module {@code :ecj-art} (décision D-42, le même savoir-faire
     * que les patchs ECJ et compilateur Kotlin) remplace les références par
     * les shims {@code jo.forge.ksppart.compat} — AUTO-SUFFISANTS (aucune
     * référence javax : le composant n'a pas de surface javax), liste de shims
     * versionnée par version du frontal, garde ciblée (seuls les types visés
     * doivent disparaître), version injectée au manifeste.</p>
     *
     * <p>La liste est extraite du classpath (ressource du module :ecj-art) :
     * toute montée de version du frontal sans liste correspondante échoue
     * ici — un re-scan et une révision de la liste sont exigés.</p>
     *
     * @param jarsKsp la liste des jars de l'ensemble --ksp ; l'entrée du
     *   frontal est REMPLACÉE par le jar patché.
     * @throws IOException si le jar du frontal est introuvable, si aucune
     *   liste de shims ne correspond à sa version, ou si le patcheur refuse
     *   (re-scan résiduel — transformation incomplète).
     */
    private static void patcherFrontalKsp(List<Path> jarsKsp) throws IOException {
        final String prefixe = "symbol-processing-aa-embeddable-";
        int indexFrontal = -1;
        for (int i = 0; i < jarsKsp.size(); i++) {
            if (jarsKsp.get(i).getFileName().toString().startsWith(prefixe)) {
                indexFrontal = i;
                break;
            }
        }
        if (indexFrontal < 0) {
            throw new IOException("jar " + prefixe + "* introuvable dans "
                    + "--ksp : le patch ART java.awt/swing/beans/management est "
                    + "obligatoire (rapport appareil du 2026-12-09 — di:kspKotlin "
                    + "mourait de NoClassDefFoundError java/awt/EventQueue)");
        }
        Path jarFrontal = jarsKsp.get(indexFrontal);
        String version = jarFrontal.getFileName().toString()
                .substring(prefixe.length())
                .replaceFirst("\\.jar$", "");

        String ressource = "jo/forge/ksppart/liste-shims-ksp-" + version + ".txt";
        Path fichierListe = Files.createTempFile("liste-shims-ksp-" + version, ".txt");
        fichierListe.toFile().deleteOnExit();
        try (var entree = ComponentsPackager.class.getClassLoader()
                .getResourceAsStream(ressource)) {
            if (entree == null) {
                throw new IOException("aucune liste de shims pour le frontal KSP "
                        + version + " (ressource " + ressource + " absente du "
                        + "classpath) : un re-scan du jar et une révision de la "
                        + "liste sont exigés (décision D-42) — refus d'assembler "
                        + "un composant qui échouerait sur ART (rapport appareil "
                        + "du 2026-12-09)");
            }
            Files.copy(entree, fichierListe, StandardCopyOption.REPLACE_EXISTING);
        }

        Path jarPathe = Files.createTempFile(
                "symbol-processing-aa-embeddable-" + version + "-art", ".jar");
        jarPathe.toFile().deleteOnExit();
        Path racineShims;
        try {
            racineShims = Path.of(PatcheurJar.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
        } catch (java.net.URISyntaxException syntaxe) {
            throw new IOException("code source du patcheur introuvable : "
                    + syntaxe.getMessage(), syntaxe);
        }
        ListeShims liste = ListeShims.charger(fichierListe, "ksp-" + version);
        RapportPatch rapport = new PatcheurJar(
                jarFrontal, racineShims, jarPathe, liste,
                /* gardeCiblee */ true,
                /* paquetShims */ "jo/forge/ksppart/compat",
                /* versionAInjector */ version,
                /* enteteRegistre */ "Jar symbol-processing-aa-embeddable MODIFIÉ "
                        + "par le patcheur ecj-art du dépôt jjoblab/forge "
                        + "(Apache-2.0). Artefact amont : " + jarFrontal
                        + " (com.google.devtools.ksp:symbol-processing-aa-embeddable "
                        + version + ", Apache-2.0 — Google ; embarque la plateforme "
                        + "IntelliJ et fastutil, Apache-2.0 — JetBrains/Sebastiano "
                        + "Vigna). Correctif du mur KSP sur ART (rapport appareil "
                        + "du 2026-12-09) : remplacements des paquets java.awt, "
                        + "javax.swing, java.beans, java.lang.management et "
                        + "javax.management (absents d'ART, indéfinissables dans "
                        + "un dex) par les shims jo.forge.ksppart.compat. Les "
                        + "sources amont non modifiées sont disponibles sur Maven "
                        + "Central (com.google.devtools.ksp)."
        ).patcher();

        jarsKsp.set(indexFrontal, jarPathe);
        System.out.println("patch ART frontal KSP (" + version + ") : "
                + rapport.getClassesPatchees().size() + " classe(s) patchée(s), "
                + rapport.getShimsEmbarques().size() + " shim(s) embarqué(s) -> "
                + jarPathe.getFileName());
    }

    /**
     * Assemble le jar de la surface javax et des shims headless du composant
     * kotlin-compiler (correctif v0.2.14) : classes javax du JDK extraites de
     * l'image {@code jrt} de la JVM d'assemblage ({@link #SURFACE_JAVAX_KOTLIN}
     * — exigées au CHARGEMENT par les interfaces mères du compilateur) PLUS les
     * shims de {@code dirSources} compilés par ECJ avec {@code android.jar} en
     * chemin d'amorçage ({@code javax.swing.SwingUtilities} headless,
     * {@code jdk.jfr.*} no-op). L'API StAX, elle, vient de l'ensemble
     * {@code --kotlin} (jars stax-api/aalto/stax2 de la configuration Gradle
     * kotlinCompiler) : ce jar n'a pas à la porter.
     *
     * <p>Garde d'intégrité : les classes extraites du jrt et les shims doivent
     * être DISJOINTS (aucune classe de ce jar n'a le droit d'en masquer une
     * autre — contrairement au jar API java.compiler, qui remplace
     * précisément SourceVersion).</p>
     *
     * @param jarsEcj    l'ensemble compilateur (jar ECJ + stdlib accomplice —
     *                   les cales d'ecj-art sont Kotlin).
     * @param androidJar plate-forme Android (chemin d'amorçage).
     * @param dirSources sources de compatibilité ({@code --compat-art-kotlin}).
     * @return le jar assemblé (fichier temporaire, à dexer avec le compilateur).
     * @throws IOException          en cas d'échec de lecture, compilation ou conflit.
     * @throws InterruptedException si la compilation ECJ est interrompue.
     */
    static Path assembleSurfaceJavaxKotlin(List<Path> jarsEcj, Path androidJar,
                                             Path dirSources)
            throws IOException, InterruptedException {
        Path classesShims = Files.createTempDirectory("forge-compat-art-kotlin");
        Path jarExited = Files.createTempFile("forge-surface-javax-kotlin", ".jar");
        compilerPerEcj(jarsEcj, androidJar, dirSources, classesShims);
        SortedMap<String, byte[]> classes = classesJavaxSinceJrt();
        addClassesShims(classes, classesShims);
        writeJarSurface(jarExited, classes);
        System.out.println("[composant kotlin-compiler] surface javax pour ART : "
                + classes.size() + " classes (" + SURFACE_JAVAX_KOTLIN.size()
                + " extraites du jrt + shims headless)");
        return jarExited;
    }

    /**
     * Extrait de l'image {@code jrt} de la JVM d'assemblage la surface javax
     * exigée au chargement par le compilateur Kotlin embarqué
     * ({@link #SURFACE_JAVAX_KOTLIN}).
     *
     * @return classes vers octets, triées par chemin.
     * @throws IOException si l'image {@code jrt} ou l'une des classes est
     *                     indisponible (échec nommé — la CI épingle le JDK).
     */
    static SortedMap<String, byte[]> classesJavaxSinceJrt() throws IOException {
        java.nio.file.FileSystem jrt;
        try {
            jrt = java.nio.file.FileSystems.getFileSystem(URI.create("jrt:/"));
        } catch (Exception stepOfJrt) {
            throw new IOException("la JVM d'assemblage n'expose pas d'image jrt "
                    + "(JDK 9+ requis pour extraire la surface javax)", stepOfJrt);
        }
        SortedMap<String, byte[]> classes = new TreeMap<>();
        for (Map.Entry<String, String> entered : SURFACE_JAVAX_KOTLIN.entrySet()) {
            Path file = jrt.getPath("/modules/" + entered.getValue()
                    + "/" + entered.getKey());
            if (!Files.isRegularFile(file)) {
                throw new IOException("surface javax : " + entered.getKey()
                        + " absent du module " + entered.getValue()
                        + " de la JVM d'assemblage — assemblez les composants "
                        + "sur un JDK complet");
            }
            classes.put(entered.getKey(), Files.readAllBytes(file));
        }
        return classes;
    }

    /**
     * Ajoute au jar de surface les shims compilés (chemin relatif au répertoire
     * de sortie d'ECJ). Ici, AUCUN masquage n'est permis : les classes du jrt et
     * les shims doivent être disjoints — un chevauchement est une erreur
     * (contrairement au jar API java.compiler, qui remplace précisément
     * SourceVersion).
     */
    private static void addClassesShims(SortedMap<String, byte[]> classes,
                                             Path classesShims) throws IOException {
        List<Path> files;
        try (java.util.stream.Stream<Path> walk = Files.walk(classesShims)) {
            files = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".class"))
                    .sorted()
                    .toList();
        }
        if (files.isEmpty()) {
            throw new IOException("aucun shim compilé dans " + classesShims
                    + " — sources de --compat-art-kotlin inattendues");
        }
        for (Path file : files) {
            String name = classesShims.relativize(file).toString();
            if (classes.containsKey(name)) {
                throw new IOException("le shim " + name + " masque une classe "
                        + "extraite du jrt — la surface javax et les shims doivent "
                        + "être disjoints");
            }
            classes.put(name, Files.readAllBytes(file));
        }
    }

    /**
     * Écrit le jar de surface : entrées triées, horodatage fixe (déterminisme),
     * notice OpenJDK des classes extraites et notice des shims à la racine
     * (elles traverseront le dexage comme les autres ressources et resteront
     * lisibles sur l'appareil).
     */
    private static void writeJarSurface(Path jarExited,
                                          SortedMap<String, byte[]> classes)
            throws IOException {
        Path temporary = jarExited.resolveSibling(jarExited.getFileName() + ".part");
        try (ZipOutputStream jar = new ZipOutputStream(
                Files.newOutputStream(temporary))) {
            for (Map.Entry<String, byte[]> clazz : classes.entrySet()) {
                ZipEntry entered = new ZipEntry(clazz.getKey());
                entered.setTime(TIMESTAMP_FIXED);
                jar.putNextEntry(entered);
                jar.write(clazz.getValue());
                jar.closeEntry();
            }
            ZipEntry noticeJdk = new ZipEntry("about-openjdk-javax-kotlin.txt");
            noticeJdk.setTime(TIMESTAMP_FIXED);
            jar.putNextEntry(noticeJdk);
            jar.write(NOTICE_OPENJDK_JAVAX_KOTLIN
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        Files.move(temporary, jarExited, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Garde-fou du plugin compilateur Compose (v0.2.15) : le jar passé à
     * {@code --compose-plugin} doit porter le registrar
     * ({@code androidx/compose/compiler/plugins/kotlin/ComposePluginRegistrar.class})
     * ET son descripteur de services — c'est ce descripteur que kotlinc lit
     * dans le fichier passé à {@code -Xplugin}, et ce sont ces classes que la
     * délégation parente sert depuis le classpath du moteur sur ART. Un futur
     * plugin qui déplacerait son registrar doit casser la chaîne de
     * PUBLICATION ici, pas le build sur l'appareil de l'utilisateur.
     *
     * <p>Correctif v0.4.9 (publication du 2026-12-07 prise en faute) : le
     * plugin 2.2.10 (montée du compilateur embarqué) a retiré le SPI HÉRITÉ
     * {@code …plugin.ComponentRegistrar} — la découverte {@code -Xplugin}
     * passe par le couple MODERNE
     * {@code …plugin.CompilerPluginRegistrar} +
     * {@code …plugin.CommandLineProcessor} (les deux existaient dès 2.0 ; le
     * hérité seul existait avant). La garde accepte les deux générations et
     * exige le processeur de ligne de commande, qui porte les options
     * {@code -P plugin:…} du Compose.</p>
     *
     * @param jarPlugin le jar du plugin (kotlin-compose-compiler-plugin-embeddable,
     *                  version du compilateur embarqué).
     * @throws IOException nommant ce qui manque.
     */
    static void verifyPluginComposed(Path jarPlugin) throws IOException {
        String clazz = "androidx/compose/compiler/plugins/kotlin/ComposePluginRegistrar.class";
        String registrarModern = "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar";
        String registrarLegacy = "META-INF/services/org.jetbrains.kotlin.compiler.plugin.ComponentRegistrar";
        String processor = "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor";
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(
                jarPlugin.toFile())) {
            if (zip.getEntry(clazz) == null) {
                throw new IOException("plugin Compose : " + clazz
                        + " absent du jar — version inattendue de "
                        + "kotlin-compose-compiler-plugin-embeddable (la version doit "
                        + "être celle du compilateur embarqué)");
            }
            String registrar = descriptorCited(zip, registrarModern, clazz);
            if (registrar == null) {
                // Génération 2.0 et avant : le SPI hérité portait la découverte.
                registrar = descriptorCited(zip, registrarLegacy, clazz);
            }
            if (registrar == null) {
                throw new IOException("plugin Compose : ni " + registrarModern
                        + " ni " + registrarLegacy + " ne cite le registrar dans "
                        + "le jar — kotlinc ne pourrait pas découvrir le plugin "
                        + "par -Xplugin (le plugin 2.2.10 a retiré le SPI hérité)");
            }
            if (descriptorCited(zip, processor,
                    "androidx/compose/compiler/plugins/kotlin/ComposeCommandLineProcessor.class")
                    == null) {
                throw new IOException("plugin Compose : descripteur " + processor
                        + " absent ou muet — les options -P plugin:… du Compose "
                        + "ne seraient pas lues (le couple du registrar depuis "
                        + "Kotlin 2.0)");
            }
        }
    }

    /**
     * Vérifie un plugin compilateur Kotlin LIVRÉ (chantier 10) : le registrar
     * cité dans le descripteur de services MODERNE
     * ({@code CompilerPluginRegistrar}) et le processeur de ligne de commande
     * ({@code CommandLineProcessor}) — kotlinc lit les deux par
     * {@code -Xplugin} (le couple du registrar depuis Kotlin 2.0).
     *
     * @param jarPlugin        le jar du plugin, à vérifier.
     * @param classeRegistrar  le registrar attendu (chemin interne du jar).
     * @param nomPlugin        le nom lisible du plugin (messages d'erreur).
     * @throws IOException si le jar ne porte pas le couple attendu.
     */
    static void verifyCompilerPlugin(Path jarPlugin, String classeRegistrar,
                                     String nomPlugin) throws IOException {
        String registrarModern =
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                        + ".CompilerPluginRegistrar";
        String processor =
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                        + ".CommandLineProcessor";
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(
                jarPlugin.toFile())) {
            String registrar = descriptorCited(zip, registrarModern,
                    classeRegistrar);
            if (registrar == null) {
                registrar = descriptorCited(zip,
                        "META-INF/services/org.jetbrains.kotlin.compiler.plugin"
                                + ".ComponentRegistrar", classeRegistrar);
            }
            if (registrar == null) {
                throw new IOException(nomPlugin + " : aucun descripteur de"
                        + " services ne cite " + classeRegistrar
                        + " dans le jar — kotlinc ne pourrait pas découvrir le"
                        + " plugin par -Xplugin (la version doit être celle du"
                        + " compilateur embarqué)");
            }
            if (zip.getEntry(processor) == null) {
                throw new IOException(nomPlugin + " : descripteur " + processor
                        + " absent du jar — les options -P plugin:… du plugin"
                        + " ne seraient pas lues");
            }
        }
    }

    /**
     * L'alignement des versions (critère du chantier 10) : le manifeste du
     * plugin doit porter la MÊME version d'implémentation que celle du
     * compilateur embarqué (lue de son jar, ex. {@code 2.2.10-release-430}).
     * Une version divergente est REFUSÉE ici — jamais un plugin chargé
     * silencieusement désaligné (le runner incrémental et les extensions FIR
     * du compilateur exigent la ligne exacte).
     *
     * @param jarPlugin       le jar du plugin.
     * @param versionCompiler la version d'implémentation du compilateur.
     * @param nomPlugin       le nom lisible du plugin (messages d'erreur).
     * @throws IOException si les manifestes divergent ou sont illisibles.
     */
    static void verifyAlignmentCompiler(Path jarPlugin, String versionCompiler,
                                        String nomPlugin) throws IOException {
        String versionPlugin = versionImplementation(List.of(jarPlugin), null);
        if (versionCompiler == null || versionPlugin == null) {
            throw new IOException(nomPlugin + " : manifeste illisible — la"
                    + " version d'implémentation du jar (ou celle du compilateur"
                    + " embarqué) ne peut pas être lue, l'alignement ne peut pas"
                    + " être prouvé");
        }
        if (!versionCompiler.equals(versionPlugin)) {
            throw new IOException(nomPlugin + " : version " + versionPlugin
                    + " DÉSALIGNÉE sur le compilateur embarqué ("
                    + versionCompiler + ") — l'assemblage refuse (critère du"
                    + " chantier 10 : les plugins compilateur sont livrés à la"
                    + " version EXACTE du compilateur)");
        }
    }

    /**
     * La version d'implémentation d'un jar du paquet (manifeste
     * {@code Implementation-Version}), ou celle du PREMIER jar lisible qui en
     * porte une — {@code null} si aucun n'en porte.
     *
     * @param jars          les jars candidats (le compilateur, un plugin).
     * @param nomAttendu    le préfixe du titre attendu ({@code Implementation-
     *                      Title}) pour choisir LE bon jar, ou null pour
     *                      prendre le premier lisible.
     * @return la version lue, ou null.
     */
    static String versionImplementation(List<Path> jars, String nomAttendu)
            throws IOException {
        for (Path jar : jars) {
            if (jar == null || !Files.isRegularFile(jar)) {
                continue;
            }
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(
                    jar.toFile())) {
                java.util.zip.ZipEntry manifest =
                        zip.getEntry("META-INF/MANIFEST.MF");
                if (manifest == null) {
                    continue;
                }
                java.util.jar.Manifest lu = new java.util.jar.Manifest(
                        zip.getInputStream(manifest));
                String title = lu.getMainAttributes().getValue(
                        "Implementation-Title");
                if (nomAttendu != null
                        && (title == null || !title.contains(nomAttendu))) {
                    continue;
                }
                String version = lu.getMainAttributes().getValue(
                        "Implementation-Version");
                if (version != null && !version.isBlank()) {
                    return version;
                }
            }
        }
        return null;
    }

    /**
     * Vérifie le RUNTIME parcelize (chantier 10) : l'annotation
     * {@code @Parcelize} doit y vivre (le classpath de compilation des modules
     * qui déclarent le plugin la demande).
     *
     * @param jarRuntime le jar du runtime, à vérifier.
     * @throws IOException si l'annotation est absente du jar.
     */
    static void verifyParcelizeRuntime(Path jarRuntime) throws IOException {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(
                jarRuntime.toFile())) {
            if (zip.getEntry("kotlinx/parcelize/Parcelize.class") == null) {
                throw new IOException("runtime parcelize :"
                        + " kotlinx/parcelize/Parcelize.class absent du jar —"
                        + " version inattendue de kotlin-parcelize-runtime");
            }
        }
    }

    /**
     * Lit un descripteur de services du jar et exige qu'il cite la classe
     * donnée — un descripteur présent mais vide est aussi bon qu'absent.
     *
     * @param zip    le jar du plugin, ouvert.
     * @param name   le chemin du descripteur
     *               ({@code META-INF/services/…}).
     * @param classe la classe (chemin interne) que le descripteur doit citer.
     * @return le nom du descripteur lisible et citant, {@code null} sinon.
     * @throws IOException si le jar est illisible.
     */
    private static String descriptorCited(java.util.zip.ZipFile zip, String name,
                                          String classe) throws IOException {
        java.util.zip.ZipEntry entered = zip.getEntry(name);
        if (entered == null) {
            return null;
        }
        String content = new String(zip.getInputStream(entered).readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        String cited = classe.substring(0, classe.length() - ".class".length())
                .replace('/', '.');
        return content.contains(cited) ? name : null;
    }

    /**
     * Garde-fou StAX du composant kotlin-compiler (correctif v0.2.14) : toute
     * classe {@code javax/xml/stream/} référencée par l'un des jars de
     * l'ensemble doit être servie par l'un d'eux — sinon échec nommé de
     * l'assemblage. Le crash appareil v0.2.13
     * ({@code NoClassDefFoundError XMLStreamException} dans
     * {@code PluginDescriptorLoader}) doit devenir impossible à PUBLIER, pas
     * seulement corrigé une fois : un ensemble Kotlin futur qui référencerait
     * une classe StAX de plus cassera la chaîne de publication proprement, pas
     * le build sur l'appareil de l'utilisateur.
     *
     * @param jarsKotlin ensemble des jars du composant (compilateur, dépendances
     *                   runtime, StAX comprise).
     * @throws IOException nommant les classes manquantes.
     */
    static void verifyReferencesStax(List<Path> jarsKotlin) throws IOException {
        Set<String> served = classesServed(jarsKotlin);
        Set<String> missing = new java.util.TreeSet<>();
        for (Path jar : jarsKotlin) {
            for (String reference : ClassReferencesReader.classesReferenced(jar)) {
                if (reference.startsWith(PREFIX_STAX) && !served.contains(reference)) {
                    missing.add(reference);
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new IOException("classes StAX (" + PREFIX_STAX + "*) "
                    + "référencées par l'ensemble du compilateur mais absentes du "
                    + "composant : " + missing + " — la configuration "
                    + "kotlinCompiler doit porter javax.xml.stream:stax-api "
                    + "(correctif v0.2.14)");
        }
    }

    /**
     * Noms internes (sans {@code .class}) de toutes les classes portées par un
     * ensemble de jars — la base de « ce que le composant sert ».
     */
    static Set<String> classesServed(List<Path> jars) throws IOException {
        Set<String> names = new java.util.TreeSet<>();
        for (Path jar : jars) {
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(
                    jar.toFile())) {
                zip.stream()
                        .filter(e -> !e.isDirectory())
                        .filter(e -> e.getName().endsWith(".class"))
                        .forEach(e -> names.add(e.getName().substring(0,
                                e.getName().length() - ".class".length())));
            }
        }
        return names;
    }

    /**
     * Compile les sources de compatibilité avec ECJ lui-même, en Java 8
     * (dexable partout), {@code android.jar} en chemin d'amorçage : c'est la
     * seule façon de définir un type dans un paquet possédé par la plateforme
     * ({@code javax.lang.model}) sans conflit avec le module {@code java.compiler}
     * de la JVM qui compile.
     *
     * <p>Correctif v0.4.9 (publication du 2026-12-07 prise en faute) : la stdlib
     * accomplice ({@code kotlin-stdlib}) rejoint le chemin de classe du
     * processus-fils — l'ECJ d'ecj-art (chantier 8.3) lit les manifestes des
     * jars par ses cales KOTLIN ({@code LectureFlux}, {@code VersionJava}) :
     * sans elle, le fils mourait de {@code NoClassDefFoundError
     * kotlin/jvm/internal/Intrinsics} dès le premier manifeste lu. La tâche
     * « tranches lambda » du moteur l'avait appris ; ce fork-ci l'avait manqué.</p>
     */
    private static void compilerPerEcj(List<Path> jarsEcj, Path androidJar,
                                       Path dirSources, Path exitedClasses)
            throws IOException, InterruptedException {
        List<Path> sources;
        try (java.util.stream.Stream<Path> walk = Files.walk(dirSources)) {
            sources = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .sorted()
                    .toList();
        }
        if (sources.isEmpty()) {
            throw new IOException("aucune source de compatibilité ART dans "
                    + dirSources);
        }
        String classpathEcj = String.join(File.pathSeparator,
                jarsEcj.stream().map(Path::toString).toList());
        List<String> command = new ArrayList<>(List.of(
                java(), "-cp", classpathEcj,
                "org.eclipse.jdt.internal.compiler.batch.Main",
                "-1.8", "-nowarn", "-encoding", "UTF-8",
                "-bootclasspath", androidJar.toString(),
                "-d", exitedClasses.toString()));
        sources.forEach(source -> command.add(source.toString()));
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        byte[] chatter = process.getInputStream().readAllBytes();
        boolean finished = process.waitFor(TIMEOUT_D8_MS, TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("compat ART : ECJ a dépassé "
                    + TimeUnit.MILLISECONDS.toMinutes(TIMEOUT_D8_MS) + " minutes");
        }
        if (process.exitValue() != 0) {
            throw new IOException("compat ART : compilation ECJ échouée — "
                    + new String(chatter, java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    /**
     * Extrait du module {@code java.compiler} de la JVM d'assemblage toutes les
     * classes sous {@code javax/} ({@code module-info} exclu).
     *
     * <p>La JVM d'assemblage doit être un JDK (ou JRE) 9+ portant le module —
     * vérifié pour JDK 17 (CI) et JRE 21. Le contenu suit la version de cette
     * JVM : la CI l'épingle, ce qui rend les composants reproductibles.</p>
     *
     * @return classes vers octets, triées par chemin.
     * @throws IOException si l'image {@code jrt} ou le module est indisponible.
     */
    static SortedMap<String, byte[]> classesApiSinceJrt() throws IOException {
        java.nio.file.FileSystem jrt;
        try {
            jrt = java.nio.file.FileSystems.getFileSystem(URI.create("jrt:/"));
        } catch (Exception stepOfJrt) {
            throw new IOException("la JVM d'assemblage n'expose pas d'image jrt "
                    + "(JDK 9+ requis pour extraire l'API java.compiler)", stepOfJrt);
        }
        Path module = jrt.getPath("/modules/java.compiler");
        if (!Files.isDirectory(module)) {
            throw new IOException("module java.compiler absent de la JVM "
                    + "d'assemblage — assemblez les composants sur un JDK 9+ complet");
        }
        List<Path> files = new ArrayList<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(module)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".class"))
                    .filter(p -> !p.getFileName().toString().equals("module-info.class"))
                    .filter(p -> p.startsWith(module.resolve("javax")))
                    .forEach(files::add);
        }
        SortedMap<String, byte[]> classes = new TreeMap<>();
        for (Path file : files) {
            classes.put(module.relativize(file).toString(),
                    Files.readAllBytes(file));
        }
        return classes;
    }

    /**
     * Ajoute au jar API les classes compilées de la compat ART (chemin relatif
     * au répertoire de sortie d'ECJ). Le remplacement d'une classe du module
     * n'est permis que pour {@link #SOURCE_VERSION_RÉÉCRIT} — tout autre
     * masquage est une erreur (sources de compat inattendues).
     */
    private static void addClassesCompiled(SortedMap<String, byte[]> classes,
                                                Path classesCompat) throws IOException {
        List<Path> files;
        try (java.util.stream.Stream<Path> walk = Files.walk(classesCompat)) {
            files = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".class"))
                    .sorted()
                    .toList();
        }
        for (Path file : files) {
            String name = classesCompat.relativize(file).toString();
            byte[] previous = classes.put(name, Files.readAllBytes(file));
            if (previous != null
                    && !name.equals(SOURCE_VERSION_REWRITTEN + ".class")) {
                throw new IOException("la classe de compatibilité " + name
                        + " masque une classe du module java.compiler — seul "
                        + SOURCE_VERSION_REWRITTEN + " a ce droit");
            }
        }
    }

    /**
     * Garde-fou de l'API embarquée : toute classe des paquets
     * {@code javax.lang.model}, {@code javax.annotation.processing} et
     * {@code javax.tools} référencée par le jar du compilateur doit être servie
     * par le jar API — sinon échec nommé (le composant ne doit jamais partir
     * incomplet : c'est ce qui tuait {@code core:compileJava} sur l'appareil).
     *
     * @param jarCompilateur jar ECJ dont on lit les références.
     * @param classesServies chemins de classes servis par le jar API.
     * @throws IOException nommant les classes manquantes.
     */
    static void verifyReferencesApi(Path jarCompiler, java.util.Set<String> classesServed)
            throws IOException {
        List<String> missing = ClassReferencesReader.classesReferenced(jarCompiler)
                .stream()
                .filter(reference -> PREFIXES_API.stream().anyMatch(reference::startsWith))
                .filter(reference -> !classesServed.contains(reference + ".class"))
                .sorted()
                .toList();
        if (!missing.isEmpty()) {
            throw new IOException("classes de l'API java.compiler référencées par "
                    + "le compilateur mais absentes du jar API : " + missing);
        }
    }

    /**
     * Écrit le jar API : entrées triées, horodatage fixe (déterminisme), notice
     * OpenJDK à la racine (elle traversera le dexage avec les autres ressources
     * et restera lisible sur l'appareil).
     */
    private static void writeJarApi(Path jarExited, SortedMap<String, byte[]> classes)
            throws IOException {
        Path temporary = jarExited.resolveSibling(jarExited.getFileName() + ".part");
        try (ZipOutputStream jar = new ZipOutputStream(
                Files.newOutputStream(temporary))) {
            for (Map.Entry<String, byte[]> clazz : classes.entrySet()) {
                ZipEntry entered = new ZipEntry(clazz.getKey());
                entered.setTime(TIMESTAMP_FIXED);
                jar.putNextEntry(entered);
                jar.write(clazz.getValue());
                jar.closeEntry();
            }
            ZipEntry notice = new ZipEntry("about-openjdk-java-compiler.txt");
            notice.setTime(TIMESTAMP_FIXED);
            jar.putNextEntry(notice);
            jar.write(NOTICE_OPENJDK.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        Files.move(temporary, jarExited, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Chemin d'installation d'un composant dexé : le cœur devient {@code engine.jar}
     * (première entrée du CLASSPATH de la VM moteur), les compagnons vivent en
     * {@code lib/<id>.jar} (ajoutés au CLASSPATH par la session de la coquille).
     */
    static String pathDexed(String id) {
        return "engine-core".equals(id) ? "engine.jar" : "lib/" + id + ".jar";
    }

    /**
     * Chemin d'installation d'un composant d'outil : sous {@code components/<id>/},
     * avec le nom attendu par le localisateur du moteur (aapt2 par ABI, android.jar
     * par niveau d'API).
     */
    static String pathTool(String id) {
        String name = id.startsWith("platform-") ? "android.jar" : "aapt2";
        return "components/" + id + "/" + name;
    }

    /**
     * Emballe un dex (et ses suites multi-dex) produit par d8 en jar (zip :
     * {@code classes.dex}, {@code classes2.dex}… puis, dans l'ordre alphabétique, les
     * ressources des jars sources), puis l'archive du composant avec ce jar posé à
     * son chemin de destination. ART charge le {@code classes.dex} d'un jar exactement
     * comme celui d'un APK — et ses suites multi-dex depuis l'API 21 — et son
     * classloader sert les autres entrées du zip à {@code getResource} — c'est ce qui
     * rend les messages d'ECJ trouvables sur appareil.
     *
     * @param dexes              fichiers {@code classes*.dex} produits par d8 (au moins un).
     * @param archive            archive du composant à écrire ({@code <id>-<version>.zip}).
     * @param cheminDestination  chemin d'installation du jar dans le répertoire moteur.
     * @param jarsSources        jars dexés (leurs ressources non-classe sont conservées).
     */
    static void packJarDexed(List<Path> dexed, Path archive, String pathDestination,
                                List<Path> jarsSources) throws IOException {
        packJarDexed(dexed, archive, pathDestination, jarsSources, Map.of());
    }

    /**
     * Variante avec entrées de notice supplémentaires (chemin vers contenu) posées
     * après les ressources des jars sources.
     *
     * @param notices entrées supplémentaires du jar (ex. notice de licence).
     */
    static void packJarDexed(List<Path> dexed, Path archive, String pathDestination,
                                List<Path> jarsSources, Map<String, String> notices)
            throws IOException {
        packJarDexed(dexed, archive, pathDestination, jarsSources, notices, Map.of());
    }

    /**
     * Variante avec fichiers ADDITIONNELS de l'archive (correctif v0.2.20) : le
     * jar dexé principal est posé à son chemin de destination PUIS chaque fichier
     * additionnel au sien (ordre trié, horodatage fixe — déterminisme), en UNE
     * SEULE passe d'écriture atomique. L'archive produite est FINALE : c'est
     * celle-là que l'entrée de manifeste doit décrire — le rapport appareil
     * v0.2.19 est né d'un ajout postérieur (voir
     * {@link #composantDexé(Path, String, String, String, List, Path, Path, List,
     * Map, Map)}).
     *
     * @param fichiersAdditionnels chemins d'entrée d'archive vers fichiers posés
     *                             tels quels (ex. {@code lib/compose-compiler.jar}).
     */
    static void packJarDexed(List<Path> dexed, Path archive, String pathDestination,
                                List<Path> jarsSources, Map<String, String> notices,
                                Map<String, Path> filesAdditional) throws IOException {
        packJarDexed(dexed, archive, pathDestination, jarsSources, notices,
                filesAdditional, Map.of());
    }

    /**
     * Variante avec ENTRÉES DE RESSOURCE SUPPLÉMENTAIRES du jar dexé (chemin
     * vers contenu) — les marqueurs du frontal KSP (voir
     * {@link #MARQUEURS_RESSOURCES_KSP}), posés à côté du dex.
     *
     * @param entreesSupplementaires entrées à poser dans le jar, après les
     *                                ressources des jars sources.
     */
    static void packJarDexed(List<Path> dexed, Path archive, String pathDestination,
                                List<Path> jarsSources, Map<String, String> notices,
                                Map<String, Path> filesAdditional,
                                Map<String, byte[]> entreesSupplementaires)
            throws IOException {
        Path work = Files.createTempFile("forge-jar-dexe", ".jar");
        try {
            writeJarDexed(dexed, jarsSources, notices, work,
                    entreesSupplementaires);
            if (filesAdditional.isEmpty()) {
                zipFile(archive, work, pathDestination);
            } else {
                SortedMap<String, Path> entries = new TreeMap<>(filesAdditional);
                entries.put(pathDestination, work);
                zipFiles(archive, entries);
            }
        } finally {
            Files.deleteIfExists(work);
        }
    }

    /**
     * Écrit le JAR DEXÉ LUI-MÊME (sans l'enrobe d'archive) — pour un second jar
     * d'un composant (ex. plugin compilateur Compose), embarqué ensuite par
     * {@link #emballerJarDexe(List, Path, String, List, Map, Map)} comme fichier
     * additionnel de l'archive, AVANT que son entrée de manifeste ne soit
     * calculée (correctif v0.2.20 : un ajout postérieur laissait le manifeste
     * décrire un contenu que l'archive publiée ne portait pas — rapport appareil
     * v0.2.19).
     */
    static void writeJarDexed(List<Path> dexed, List<Path> jarsSources,
                              Map<String, String> notices, Path output) throws IOException {
        writeJarDexed(dexed, jarsSources, notices, output, Map.of());
    }

    /**
     * Écrit le JAR DEXÉ LUI-MÊME avec des entrées de ressource supplémentaires
     * — les marqueurs du frontal KSP, posés après les ressources conservées.
     */
    static void writeJarDexed(List<Path> dexed, List<Path> jarsSources,
                              Map<String, String> notices, Path output,
                              Map<String, byte[]> entreesSupplementaires)
            throws IOException {
        Path temporary = output.resolveSibling(output.getFileName() + ".part");
        try (ZipOutputStream jar = new ZipOutputStream(
                Files.newOutputStream(temporary))) {
            for (Path dex : dexed) {
                ZipEntry entry = new ZipEntry(dex.getFileName().toString());
                entry.setTime(TIMESTAMP_FIXED);
                jar.putNextEntry(entry);
                Files.copy(dex, jar);
                jar.closeEntry();
            }
            for (Map.Entry<String, byte[]> resource
                    : resourcesKept(jarsSources).entrySet()) {
                ZipEntry enteredResource = new ZipEntry(resource.getKey());
                enteredResource.setTime(TIMESTAMP_FIXED);
                jar.putNextEntry(enteredResource);
                jar.write(resource.getValue());
                jar.closeEntry();
            }
            for (Map.Entry<String, byte[]> entree
                    : new TreeMap<>(entreesSupplementaires).entrySet()) {
                ZipEntry entered = new ZipEntry(entree.getKey());
                entered.setTime(TIMESTAMP_FIXED);
                jar.putNextEntry(entered);
                jar.write(entree.getValue());
                jar.closeEntry();
            }
            for (Map.Entry<String, String> notice : new TreeMap<>(notices).entrySet()) {
                ZipEntry enteredNotice = new ZipEntry(notice.getKey());
                enteredNotice.setTime(TIMESTAMP_FIXED);
                jar.putNextEntry(enteredNotice);
                jar.write(notice.getValue()
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                jar.closeEntry();
            }
        }
        Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Collecte les entrées à conserver des jars sources, chemin vers contenu : toute
     * entrée non-classe sauf répertoires, manifeste et fichiers de signature (une fois
     * fusionnés dans notre jar, ils ne signent plus rien et tromperaient la vérification).
     *
     * <p>Doublons : deux jars qui portent le même chemin avec le même contenu ne
     * l'écrivent qu'une fois ; le même chemin avec des contenus différents échoue — un
     * composant dexé fusionné ne doit pas résoudre ses conflits de ressources au hasard
     * de l'ordre des jars. DEUX exceptions documentées : les métadonnées
     * {@code META-INF/*.kotlin_module} du composant kotlin-compiler — la distribution
     * Kotlin elle-même livre les mêmes modules dans plusieurs jars (kotlin-reflect
     * rebundle la désérialisation du compilateur : 11 chemins en conflit mesurés sur
     * l'ensemble 2.0.21/1.6.10), et le gagnant est le PREMIER jar de l'ordre passé
     * (l'embarquable avant ses dépendances transitives — même gagnant qu'un classpath
     * de bureau) ; ces cartes ne servent qu'à lire les métadonnées de classes, pas à
     * l'exécution, et le risque d'une fusion silencieuse est nul ailleurs. Et les
     * NOTICES DE LICENCE ({@code META-INF/LICENSE*}, {@code META-INF/NOTICE*})
     * divergentes entre jars StAX (constat v0.2.14 : aalto porte un Apache-2.0,
     * stax2 un BSD 2-clauses) : la copie du premier jar reste au chemin canonique
     * (même gagnant qu'un classpath de bureau) et chaque copie divergente est
     * conservée sous {@code META-INF/licenses/<jar>/…} — une notice de licence ne
     * doit JAMAIS être perdue à la fusion (distribution.md §7), et la refuser
     * casserait la chaîne sans rien améliorer.</p>
     *
     * @param jarsSources jars dexés dans le même composant (l'ordre décide des
     *                    {@code .kotlin_module} en conflit).
     * @return entrées triées par chemin (déterminisme du jar produit).
     */
    private static SortedMap<String, byte[]> resourcesKept(List<Path> jarsSources)
            throws IOException {
        SortedMap<String, byte[]> kept = new TreeMap<>();
        for (Path jarSource : jarsSources) {
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(
                    jarSource.toFile())) {
                for (ZipEntry entered : zip.stream()
                        .filter(e -> !e.isDirectory())
                        .sorted(Comparator.comparing(ZipEntry::getName))
                        .toList()) {
                    String path = entered.getName();
                    if (!toKeep(path)) {
                        continue;
                    }
                    byte[] content = zip.getInputStream(entered).readAllBytes();
                    byte[] previous = kept.putIfAbsent(path, content);
                    if (previous != null && !java.util.Arrays.equals(previous, content)) {
                        if (path.startsWith("META-INF/")
                                && path.endsWith(".kotlin_module")) {
                            System.out.println("[avertissement] " + path
                                    + " en conflit — copie du premier jar conservée ("
                                    + jarSource.getFileName() + " ignoré)");
                            continue;
                        }
                        if (isNoticeLicense(path)) {
                            // Constat v0.2.14 (jars StAX du composant kotlin-compiler) :
                            // aalto porte un META-INF/LICENSE Apache-2.0, stax2 un BSD
                            // 2-clauses — contenus LÉGITIMEMENT divergents. La copie du
                            // premier jar reste au chemin canonique (même gagnant qu'un
                            // classpath de bureau) et chaque copie divergente vit sous
                            // META-INF/licenses/<jar>/… : aucune notice n'est perdue,
                            // aucune n'en écrase une autre en silence.
                            String nameJar = jarSource.getFileName().toString();
                            if (nameJar.endsWith(".jar")) {
                                nameJar = nameJar.substring(0, nameJar.length() - 4);
                            }
                            String relocated = "META-INF/licenses/" + nameJar
                                    + path.substring("META-INF".length());
                            byte[] alreadyView = kept.putIfAbsent(relocated, content);
                            if (alreadyView != null
                                    && !java.util.Arrays.equals(alreadyView, content)) {
                                throw new IOException("notice de licence relocalisée "
                                        + "en conflit : " + relocated);
                            }
                            System.out.println("[avertissement] " + path
                                    + " en conflit — copie de " + nameJar
                                    + " conservée sous " + relocated);
                            continue;
                        }
                        throw new IOException("ressource en conflit entre jars du composant : "
                                + path + " (contenus différents) — fusion ambiguë, refusée");
                    }
                }
            }
        }
        return kept;
    }

    /**
     * Indique si une entrée de jar doit être conservée à côté du dex : ni classe (d8
     * l'a déjà convertie — la garder alourdirait le composant du poids mort des
     * {@code .class}), ni répertoire (recréé à l'extraction), ni manifeste ni signature
     * du jar d'origine (sans valeur une fois fusionnés). Tout le reste — messages
     * localisés, tables du parseur, notices de licence, services — est servi par le
     * classloader d'ART et doit traverser le dexage.
     */
    private static boolean toKeep(String path) {
        if (path.endsWith(".class")) {
            return false;
        }
        if (!path.startsWith("META-INF/")) {
            return true;
        }
        String nameShort = path.substring("META-INF/".length());
        if (nameShort.equalsIgnoreCase("MANIFEST.MF")) {
            return false;
        }
        for (String extension : new String[] {".SF", ".RSA", ".DSA", ".EC"}) {
            if (nameShort.regionMatches(true, nameShort.length() - extension.length(),
                    extension, 0, extension.length())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Indique si un chemin d'entrée est une NOTICE DE LICENCE à la racine de
     * {@code META-INF} (LICENSE/NOTICE, .txt ou .md, casse indifférente) : ces
     * fichiers divergent légitimement entre jars (chacun porte la licence de
     * SON origine), leur conflit ne se refuse pas — chaque copie est conservée
     * (voir {@link #ressourcesConservées}).
     */
    private static boolean isNoticeLicense(String path) {
        if (!path.startsWith("META-INF/")) {
            return false;
        }
        String name = path.substring("META-INF/".length());
        if (name.contains("/")) {
            return false; // sous-répertoire (maven/…) : jamais en conflit entre jars
        }
        return name.equalsIgnoreCase("LICENSE") || name.equalsIgnoreCase("LICENSE.TXT")
                || name.equalsIgnoreCase("LICENSE.MD") || name.equalsIgnoreCase("NOTICE")
                || name.equalsIgnoreCase("NOTICE.TXT")
                || name.equalsIgnoreCase("NOTICE.MD");
    }

    /**
     * Signe le manifeste (SHA-256 avec ECDSA, DER — même schéma que la coquille).
     */
    private static byte[] signer(Path manifest, String keyPrivateBase64)
            throws Exception {
        byte[] bytesKey = Base64.getDecoder().decode(base64Bare(keyPrivateBase64));
        var key = java.security.KeyFactory.getInstance("EC")
                .generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(bytesKey));
        var signer = java.security.Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(Files.readAllBytes(manifest));
        return signer.sign();
    }

    /**
     * Base64 sans l'armure PEM éventuelle (le jeton CI est nu, un fichier de
     * développement peut être blindé).
     */
    private static String base64Bare(String text) {
        StringBuilder bare = new StringBuilder();
        for (String line : text.split("\\r?\\n")) {
            if (!line.contains("-----")) {
                bare.append(line.trim());
            }
        }
        return bare.toString();
    }

    /**
     * Entrée de manifeste d'une archive produite : taille, somme, empreinte de
     * contenu et URL. L'URL des composants d'outils pointe la release pérenne
     * {@code outils} quand {@code urlOutils} est donné (un contenu identique reste
     * servi par la même URL d'une publication à l'autre) ; sinon la version du
     * moteur (comportement historique).
     *
     * <p>Package-privé pour les tests de cohérence manifeste ↔ archive publiée
     * (correctif v0.2.20) : l'entrée doit décrire l'archive FINALE, après que
     * toutes ses entrées y sont posées.</p>
     */
    static ComponentManifest manifestOf(Path archive, String version,
            List<String> abis, List<String> dependencies, String urlTools)
            throws IOException {
        String url = urlTools != null
                ? urlTools + "/" + archive.getFileName()
                : "https://github.com/jjoblab/forge/releases/download"
                        + "/v" + version + "/" + archive.getFileName();
        return new ComponentManifest(
                nameWithoutVersion(archive.getFileName().toString()),
                version, Files.size(archive), Files2.sha256(archive),
                List.of(url),
                abis, 1, dependencies, ContentFingerprint.ofArchive(archive));
    }

    /** Identifiant du composant depuis un nom de fichier versionné. */
    private static String nameWithoutVersion(String nameFile) {
        return nameFile.substring(0, nameFile.lastIndexOf('-'));
    }

    /**
     * Niveau d'API d'un android.jar (nom de répertoire platforms/android-N).
     */
    private static int versionApi(Path androidJar) {
        try {
            String path = androidJar.toAbsolutePath().toString();
            int position = path.lastIndexOf("android-");
            if (position >= 0) {
                String end = path.substring(position + "android-".length());
                return Integer.parseInt(end.split("[^0-9]")[0]);
            }
        } catch (Exception ignored) {
            // Chemin sans convention : repli.
        }
        return 34;
    }

    /**
     * Zip déterministe d'un fichier unique (entrée renommée).
     */
    private static void zipFile(Path archive, Path file, String nameInternal)
            throws IOException {
        Path temporary = archive.resolveSibling(archive.getFileName() + ".part");
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(temporary))) {
            ZipEntry entered = new ZipEntry(nameInternal);
            entered.setTime(TIMESTAMP_FIXED);
            zip.putNextEntry(entered);
            Files.copy(file, zip);
            zip.closeEntry();
        }
        try {
            Files.move(temporary, archive, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, archive, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Zip déterministe MULTI-entrées (correctif v0.2.20) : chaque couple chemin
     * d'entrée → fichier est posé dans l'ordre trié des chemins, en une seule
     * écriture atomique ({@code .part} puis renommage). C'est la SEULE manière
     * de produire une archive de composant à plusieurs fichiers : l'archive
     * écrite ici est FINALE, et l'entrée de manifeste la décrit telle quelle —
     * l'écriture postérieure d'une archive déjà déclarée au manifeste (à
     * l'origine du rapport appareil v0.2.19) n'a plus de fonction pour
     * l'exécuter.
     *
     * @param archive archive du composant à écrire ({@code <id>-<version>.zip}).
     * @param entrées chemins d'entrée vers fichiers (triés avant écriture).
     */
    private static void zipFiles(Path archive, SortedMap<String, Path> entries)
            throws IOException {
        Path temporary = archive.resolveSibling(archive.getFileName() + ".part");
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(temporary))) {
            for (Map.Entry<String, Path> entered : entries.entrySet()) {
                ZipEntry file = new ZipEntry(entered.getKey());
                file.setTime(TIMESTAMP_FIXED);
                zip.putNextEntry(file);
                Files.copy(entered.getValue(), zip);
                zip.closeEntry();
            }
        }
        try {
            Files.move(temporary, archive, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, archive, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Java exécutable de la machine. */
    private static String java() {
        Path home = Path.of(System.getProperty("java.home", ""));
        Path candidate = home.resolve("bin").resolve("java");
        return Files.isRegularFile(candidate) ? candidate.toString() : "java";
    }

    /** Extrait les jars d'une option. */
    private static List<Path> jars(Map<String, List<String>> options, String key) {
        List<Path> jars = new ArrayList<>();
        for (String value : options.get(key)) {
            Path jar = Path.of(value);
            if (!Files.isRegularFile(jar)) {
                throw new IllegalArgumentException("jar introuvable : " + jar);
            }
            jars.add(jar);
        }
        return jars;
    }

    /** Lit les arguments nommés (chaque option peut porter plusieurs valeurs). */
    private static Map<String, List<String>> readArguments(String[] args) {
        Map<String, List<String>> options = new LinkedHashMap<>();
        String current = null;
        for (String argument : args) {
            if (argument.startsWith("--")) {
                current = argument.substring(2);
                options.putIfAbsent(current, new ArrayList<>());
            } else if (current != null) {
                options.get(current).add(argument);
            } else {
                throw new IllegalArgumentException("argument orphelin : " + argument);
            }
        }
        return options;
    }

    private static String mandatory(Map<String, List<String>> options, String key) {
        List<String> values = options.get(key);
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException("option --" + key + " obligatoire");
        }
        return values.get(0);
    }
}

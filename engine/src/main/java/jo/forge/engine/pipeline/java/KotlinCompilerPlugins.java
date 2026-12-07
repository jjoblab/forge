package jo.forge.engine.pipeline.java;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Le registre des plugins compilateur Kotlin LIVRÉS par le moteur (chantier
 * 10 de la feuille de route) : pour chaque plugin, l'identifiant Gradle, la
 * classe du registrar (sonde de localisation sur la JVM de développement),
 * le jar dans {@code lib/} du moteur installé, et la règle d'activation.
 *
 * <p><b>Le mécanisme est celui du plugin Compose</b> (v0.2.15) : le jar du
 * plugin est passé à kotlinc par {@code -Xplugin} ; sur ART, les classes d'un
 * jar ne peuvent pas être définies, donc le plugin vit aussi DEXÉ dans le
 * classpath du moteur ({@code lib/&lt;fichier&gt;}, produit par
 * {@code setup/…/ComponentsPackager}) et la délégation parente du chargeur de
 * plugins fait le reste. Les descripteurs {@code META-INF/services} sont
 * conservés par le packaging — c'est eux que kotlinc lit.</p>
 *
 * <p><b>La règle d'activation diffère</b> : Compose s'active par SONDE du
 * classpath ({@link KotlinCompiler#moduleComposed} — le comportement
 * historique, un module qui écrit des composables a le runtime au classpath),
 * tandis que {@code serialization} et {@code parcelize} s'activent par
 * DÉCLARATION dans {@code plugins { … }} (le comportement du plugin Gradle,
 * chantier 10) : la déclaration voyage dans le modèle
 * ({@code ForgeModule.kotlinCompilerPlugins}) depuis l'import. Les DEUX
 * identifiants de parcelize ({@code kotlin-parcelize} et
 * {@code org.jetbrains.kotlin.plugin.parcelize}) mènent au même plugin.</p>
 *
 * <p><b>L'alignement des versions</b> (critère du chantier 10) : le jar de
 * chaque plugin est l'artefact embarqué
 * ({@code kotlin-serialization-compiler-plugin-embeddable},
 * {@code kotlin-parcelize-compiler}) à la version EXACTE du compilateur
 * livré — vérifié à l'assemblage (le packager lit les manifestes) et par un
 * test de la CI (les manifestes du classpath de test doivent coïncider avec
 * la version du compilateur embarqué).</p>
 */
public enum KotlinCompilerPlugins {

    /**
     * Le plugin compilateur Compose : activation par SONDE du classpath (le
     * runtime détecté — comportement v0.2.15, inchangé par le chantier 10).
     */
    COMPOSE("org.jetbrains.kotlin.plugin.compose",
            "androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar",
            "compose-compiler.jar"),

    /**
     * Le plugin compilateur kotlinx.serialization : activation par
     * DÉCLARATION — le runtime ({@code kotlinx-serialization-json}) reste une
     * dépendance normale du projet, résolue comme les autres.
     */
    SERIALIZATION("org.jetbrains.kotlin.plugin.serialization",
            "org.jetbrains.kotlinx.serialization.compiler.extensions"
                    + ".SerializationComponentRegistrar",
            "kotlinx-serialization-compiler-plugin.jar"),

    /**
     * Le plugin compilateur parcelize : activation par DÉCLARATION ; le
     * runtime ({@code kotlin-parcelize-runtime}) est ajouté automatiquement
     * en compileOnly, comme le fait le plugin Gradle (dit en INFO).
     */
    PARCELIZE("org.jetbrains.kotlin.plugin.parcelize",
            "org.jetbrains.kotlin.parcelize.ParcelizeComponentRegistrar",
            "parcelize-compiler.jar",
            "kotlin-parcelize");

    /** L'identifiant Gradle CANONIQUE du plugin. */
    private final String idGradle;

    /** La classe du registrar (sonde de localisation du jar, JVM de test). */
    private final String clazzRegistrar;

    /** Le jar dexé dans lib/ du moteur installé. */
    private final String fileJar;

    /** Les identifiants Gradle ALIAS (le même plugin, un autre nom). */
    private final List<String> aliases;

    KotlinCompilerPlugins(String idGradle, String clazzRegistrar,
                          String fileJar, String... aliases) {
        this.idGradle = idGradle;
        this.clazzRegistrar = clazzRegistrar;
        this.fileJar = fileJar;
        this.aliases = List.of(aliases);
    }

    /** L'identifiant Gradle canonique du plugin. */
    public String idGradle() {
        return idGradle;
    }

    /**
     * Localise le jar du plugin : sur l'appareil, le jar DEXÉ du composant
     * kotlin-compiler ({@code lib/&lt;fichier&gt;} — ses descripteurs de
     * services sont conservés par le packaging, c'est le descripteur que
     * kotlinc lit ; ses classes sont servies par le chargeur du moteur, la
     * délégation parente du chargeur de plugins fait le reste) ; sur la JVM
     * de développement, le jar du classpath de test (localisé par la classe
     * de son registrar).
     *
     * @param engineHome racine du moteur installé (peut être null).
     * @return le chemin du jar, ou null si le plugin est absent.
     */
    public Path jar(Path engineHome) {
        if (engineHome != null) {
            Path jar = engineHome.resolve("lib").resolve(fileJar);
            if (Files.isRegularFile(jar)) {
                return jar;
            }
        }
        return KotlinCompiler.jarOfClazz(clazzRegistrar);
    }

    /**
     * Le plugin déclaré sous cet identifiant Gradle (alias compris) —
     * {@code null} si l'identifiant n'est pas un plugin compilateur livré.
     *
     * @param idGradle l'identifiant lu dans {@code plugins { … }}.
     * @return l'entrée du registre, ou null.
     */
    public static KotlinCompilerPlugins ofDeclared(String idGradle) {
        if (idGradle == null) {
            return null;
        }
        String trimmed = idGradle.strip();
        for (KotlinCompilerPlugins plugin : values()) {
            if (plugin.idGradle.equals(trimmed)
                    || plugin.aliases.contains(trimmed)) {
                return plugin;
            }
        }
        return null;
    }

    /**
     * La forme du nom pour les empreintes et les messages (stable, minuscule).
     */
    public String key() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * Le jar du RUNTIME parcelize ({@code kotlin-parcelize-runtime}) : ajouté
     * automatiquement en COMPILE ONLY quand le plugin est déclaré — comme le
     * fait le plugin Gradle (chantier 10) ; l'annotation {@code @Parcelize}
     * et les API de parcelage personnalisé y vivent. Localisé comme les
     * plugins : {@code lib/} du moteur installé, classpath de test sinon (le
     * jar reste BRUT — c'est une entrée de classpath de COMPILATION, lue en
     * entrées {@code .class} par les compilateurs, jamais un dex).
     *
     * @param engineHome racine du moteur installé (peut être null).
     * @return le chemin du jar, ou null si le runtime est absent.
     */
    public static Path jarParcelizeRuntime(Path engineHome) {
        if (engineHome != null) {
            Path jar = engineHome.resolve("lib")
                    .resolve("kotlin-parcelize-runtime.jar");
            if (Files.isRegularFile(jar)) {
                return jar;
            }
        }
        return KotlinCompiler.jarOfClazz("kotlinx.parcelize.Parcelize");
    }

    /** Les identifiants Gradle menant à ce plugin (canonique et alias). */
    public List<String> allGradleIds() {
        List<String> ids = new ArrayList<>();
        ids.add(idGradle);
        ids.addAll(aliases);
        return List.copyOf(ids);
    }
}

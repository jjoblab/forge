package jo.forge.engine.pipeline;

import jo.forge.engine.model.ForgeModule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Disposition canonique des répertoires d'un projet Forge (source de vérité unique —
 * les tâches, le magasin d'état et les diagnostics s'y réfèrent).
 *
 * <p><b>Alignement Gradle (constats D4-D10 du rapport d'analyse)</b> : le dossier
 * de build vit DANS le module ({@code <module>/build/}), comme Gradle — les
 * projets importés de Gradle, leurs {@code .gitignore} (motif
 * « étoile-slash-build ») et la
 * documentation s'y attendent ; les intermédiaires sont rangés sous
 * {@code intermediates/} (par type, puis par variante), les livrables sous
 * {@code outputs/} ; les classes sont séparées par langage
 * ({@code classes/java/main}, {@code classes/kotlin/main}) ; les noms sur disque
 * sont ASCII (le texte affiché reste traduit) ; les résultats de test vivent en
 * JUnit XML ({@code test-results/test/}), lus par les IDE et la CI.</p>
 *
 * <pre>
 *   &lt;racine&gt;/&lt;module&gt;/src/...                        sources et ressources déclarées
 *   &lt;racine&gt;/&lt;module&gt;/build/classes/java/main/        classes Java compilées
 *   &lt;racine&gt;/&lt;module&gt;/build/classes/kotlin/main/      classes Kotlin compilées
 *   &lt;racine&gt;/&lt;module&gt;/build/generated/...             sources et ressources générées
 *   &lt;racine&gt;/&lt;module&gt;/build/intermediates/&lt;type&gt;/debug/  intermédiaires, par variante
 *   &lt;racine&gt;/&lt;module&gt;/build/outputs/apk/debug/        livrables (APK + métadonnées)
 *   &lt;racine&gt;/&lt;module&gt;/build/libs/&lt;module&gt;.jar        artefacts de bibliothèque
 *   &lt;racine&gt;/&lt;module&gt;/build/test-results/test/       résultats de test (JUnit XML)
 *   &lt;racine&gt;/.forge/state/                            magasin d'empreintes (décision D-12)
 * </pre>
 *
 * <p>Les sorties vivent sous {@code build/} (jetables), l'état sous {@code .forge/}
 * (persistant) — jamais l'inverse, jamais mélangés aux sources.</p>
 *
 * <p>Depuis le branchement de l'import Gradle (L0, F-5), un module peut porter un
 * nom-chemin Gradle ({@code libs:core}) : son répertoire est la traduction
 * ({@code libs/core}), son fichier jar le nom aplati ({@code libs-core.jar}) — le
 * nom reste la clé du modèle et des tâches ({@code libs:core:jar}).</p>
 */
public final class ProjectLayout {

    /** La variante DEBUG construite par Forge (la variante du quotidien). */
    public static final String VARIANT_DEBUG = "debug";

    /**
     * La variante RELEASE (chantier 7) : le chemin de publication — la
     * chaîne release (minification R8, signature de production, AAB) vit
     * sous ce nom dans les intermédiaires et les sorties.
     */
    public static final String VARIANT_RELEASE = "release";

    private final Path root;

    /**
     * Crée la disposition pour un projet.
     *
     * @param projectRoot racine du projet (contient {@code forge.json}).
     */
    public ProjectLayout(Path projectRoot) {
        this.root = projectRoot;
    }

    /**
     * Racine du projet.
     *
     * @return le chemin de la racine.
     */
    public Path root() {
        return root;
    }

    /**
     * Répertoire d'un module nommé à la Gradle : un chemin ({@code libs:core})
     * vit en {@code libs/core} (F-5) ; un nom simple reste lui-même.
     *
     * @param moduleName nom du module (chemin Gradle ou nom simple).
     * @return le chemin relatif du répertoire du module.
     */
    public static String toModuleDirectory(String moduleName) {
        return moduleName.replace(':', '/');
    }

    /**
     * Nom de fichier aplati d'un module : {@code libs:core} → {@code libs-core}
     * (un « : » est légal dans un nom de fichier Linux, jamais dans un artefact
     * partageable).
     *
     * @param moduleName nom du module (chemin Gradle ou nom simple).
     * @return le nom aplati.
     */
    public static String flatModuleName(String moduleName) {
        return moduleName.replace(':', '-');
    }

    /**
     * Répertoire d'un module.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>}.
     */
    public Path moduleDir(String moduleName) {
        return root.resolve(toModuleDirectory(moduleName));
    }

    /**
     * Répertoire de build d'un module (racine de toutes ses sorties) — DANS le
     * module (constat D4 : Gradle écrit {@code <module>/build/}, les
     * {@code .gitignore} des projets importés couvrent le motif
     * « étoile-slash-build », et
     * l'utilisateur cherche l'APK là où Gradle le mettait).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build}.
     */
    public Path buildDir(String moduleName) {
        return moduleDir(moduleName).resolve("build");
    }

    /**
     * Le fichier d'empreinte d'ABI d'un module (chantier 3) : ce que les
     * CONSOMMATEURS hashent de ses classes à la place des répertoires —
     * un corps de méthode touché chez le frère n'y change RIEN, ses
     * consommateurs restent à jour. Écrit par les tâches qui produisent les
     * classes effectives du module (compilations, réécriture Hilt), SI
     * l'empreinte change seulement.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/abi/fingerprint.txt}.
     */
    public Path moduleAbiFile(String moduleName) {
        return buildDir(moduleName).resolve("abi").resolve("fingerprint.txt");
    }

    /**
     * Répertoire des INTERMÉDIAIRES d'un module (constat D5) : tout ce qui est
     * interne au pipeline — par type, puis par variante (D6) — jamais au même
     * niveau que les livrables.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/intermediates}.
     */
    public Path intermediatesDir(String moduleName) {
        return buildDir(moduleName).resolve("intermediates");
    }

    /**
     * Répertoire des LIVRABLES d'un module (constat D5) : l'APK signé et ses
     * métadonnées, le jar d'une bibliothèque — ce que l'utilisateur vient chercher.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/outputs}.
     */
    public Path outputsDir(String moduleName) {
        return buildDir(moduleName).resolve("outputs");
    }

    /**
     * Répertoire des classes JAVA principales d'un module (constat D9 : séparées
     * par langage, comme Gradle — {@code classes/java/main}).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/classes/java/main}.
     */
    public Path classesJavaDir(String moduleName) {
        return buildDir(moduleName).resolve("classes").resolve("java").resolve("main");
    }

    /**
     * Répertoire des classes KOTLIN principales d'un module (constat D9 :
     * {@code classes/kotlin/main}).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/classes/kotlin/main}.
     */
    public Path classesKotlinDir(String moduleName) {
        return buildDir(moduleName).resolve("classes").resolve("kotlin").resolve("main");
    }

    /**
     * Les répertoires de classes MAIN d'un module, Java et Kotlin (ordre stable) :
     * ce que consomment le jar, le dex et les tests — les deux langages d'un
     * module mixte vivent dans des répertoires distincts (D9) mais forment UN
     * classpath.
     *
     * @param moduleName nom du module.
     * @return les répertoires (existant ou non — le consommateur filtre).
     */
    public List<Path> classesMainDirs(String moduleName) {
        List<Path> dirs = new ArrayList<>(2);
        dirs.add(classesJavaDir(moduleName));
        dirs.add(classesKotlinDir(moduleName));
        return dirs;
    }

    /**
     * Les répertoires de classes MAIN EXISTANTS d'un module : le classpath des
     * compilations et des tests ne voit que ce qui existe — un module Java pur
     * n'a jamais de {@code classes/kotlin/main}, et ECJ dit « incorrect
     * classpath » pour une entrée absente.
     *
     * @param moduleName nom du module.
     * @return les répertoires existants (jamais nul, possiblement vide).
     */
    public List<Path> classesMainDirsExisting(String moduleName) {
        List<Path> existing = new ArrayList<>(2);
        for (Path dir : classesMainDirs(moduleName)) {
            if (java.nio.file.Files.isDirectory(dir)) {
                existing.add(dir);
            }
        }
        return existing;
    }

    /**
     * Répertoire des classes de TEST JAVA d'un module (D9 :
     * {@code classes/java/test}).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/classes/java/test}.
     */
    public Path testClassesJavaDir(String moduleName) {
        return buildDir(moduleName).resolve("classes").resolve("java").resolve("test");
    }

    /**
     * Répertoire des classes de TEST KOTLIN d'un module (D9 :
     * {@code classes/kotlin/test}).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/classes/kotlin/test}.
     */
    public Path testClassesKotlinDir(String moduleName) {
        return buildDir(moduleName).resolve("classes").resolve("kotlin").resolve("test");
    }

    /**
     * Répertoire de la COPIE réécrite par la transformation Hilt d'un module
     * (v0.4.5, décision D-29) : les sorties de compilation y sont copiées PUIS les
     * superclasses des classes {@code @AndroidEntryPoint} y sont permutées — les
     * originaux ({@link #classesJavaDir(String)}, {@link #classesKotlinDir(String)})
     * ne sont JAMAIS modifiés en place (ils restent l'oracle d'empreinte des
     * tâches de compilation). C'est ce répertoire que le dexeur et les
     * consommateurs aval collectent quand Hilt est actif pour le module.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/intermediates/hilt/classes}.
     */
    public Path classesHiltDir(String moduleName) {
        return intermediatesDir(moduleName).resolve("hilt").resolve("classes");
    }

    /**
     * Répertoire des ressources Java TRAITÉES du source set MAIN (alignement
     * Gradle — la sortie du {@code processResources} de Gradle) : la tâche
     * {@code jar} y COPIE les ressources déclarées puis y puise — l'utilisateur
     * retrouve sous {@code build/resources/main} le même contenu que Gradle
     * y écrit.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/resources/main}.
     */
    public Path resourcesMainDir(String moduleName) {
        return buildDir(moduleName).resolve("resources").resolve("main");
    }

    /**
     * Répertoire des ressources Java TRAITÉES du source set TEST (alignement
     * Gradle — {@code build/resources/test}) : la tâche de test y copie les
     * ressources de test avant l'exécution (le classpath les y lit).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/resources/test}.
     */
    public Path resourcesTestDir(String moduleName) {
        return buildDir(moduleName).resolve("resources").resolve("test");
    }

    /**
     * Répertoire des RAPPORTS DE TEST HTML (alignement Gradle —
     * {@code build/reports/tests/test}) : l'index lisible des résultats,
     * aux côtés du JUnit XML de {@link #testResultsDir(String)}.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/reports/tests/test}.
     */
    public Path reportsTestsDir(String moduleName) {
        return buildDir(moduleName).resolve("reports").resolve("tests")
                .resolve("test");
    }

    /**
     * Artefact jar d'un module.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/libs/<module>.jar} (nom aplati).
     */
    public Path jarFile(String moduleName) {
        return buildDir(moduleName).resolve("libs")
                .resolve(flatModuleName(moduleName) + ".jar");
    }

    /**
     * Répertoire du magasin d'état (empreintes, décision D-12).
     *
     * @return {@code <racine>/.forge/state}.
     */
    public Path stateDir() {
        return root.resolve(".forge").resolve("state");
    }

    /**
     * Répertoire des RÉSULTATS DE TEST d'un module (constat D8) : le format JUnit
     * XML ({@code TEST-<classe>.xml}) y est écrit — lu par les IDE et la CI —
     * aux côtés du résumé JSON de Forge (entrée d'oracle).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/test-results/test}.
     */
    public Path testResultsDir(String moduleName) {
        return buildDir(moduleName).resolve("test-results").resolve("test");
    }

    /**
     * Répertoire des sources GÉNÉRÉES par les processeurs d'annotations d'un
     * module (v0.4.3) — la trace lisible de ce que l'apt a produit (les classes
     * générées vivent dans le répertoire de classes du module, comme javac).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/generated/sources/annotations}.
     */
    public Path generatedAnnotationsDir(String moduleName) {
        return buildDir(moduleName).resolve("generated").resolve("sources")
                .resolve("annotations");
    }

    /**
     * Répertoire des sources GÉNÉRÉES par les processeurs KSP d'un module
     * (v0.4.4) — la racine collectée par les compilations aval
     * ({@code compileKotlin} y prend les {@code .kt} et les {@code .java} de
     * la résolution jointe, {@code compileJava} y prend les {@code .java}).
     * Sous-répertoires : {@code kotlin/}, {@code java/}, {@code resources/}.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/generated/sources/ksp}.
     */
    public Path generatedKspSourcesDir(String moduleName) {
        return buildDir(moduleName).resolve("generated").resolve("sources")
                .resolve("ksp");
    }

    /**
     * Répertoire des états KSP d'un module, HORS de la racine des sources
     * générées (v0.4.4) : les classes générées ({@code classOutputDir} de
     * KSP) et les caches du frontal — jamais collectés comme sources, jamais
     * dans l'empreinte des compilations.
     *
     * <p>Constat D7 : le nom sur disque est ASCII ({@code ksp-state}, avant
     * « ksp-état ») — les textes affichés restent traduits, les CHEMINS restent
     * sobres (normalisation NFC/NFD, outils zip, scripts).</p>
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/<module>/build/generated/ksp-state}.
     */
    public Path generatedKspStateDir(String moduleName) {
        return buildDir(moduleName).resolve("generated").resolve("ksp-state");
    }

    /**
     * Répertoires sources Java existants d'un module (les répertoires déclarés mais
     * absents sont omis : un module peut n'avoir que des ressources).
     *
     * @param module le module.
     * @return les chemins absolus existants.
     */
    public List<Path> existingSourceDirs(ForgeModule module) {
        return existingDirs(module, module.sources());
    }

    /**
     * Répertoires de ressources Java existants d'un module.
     *
     * @param module le module.
     * @return les chemins absolus existants.
     */
    public List<Path> existingResourceDirs(ForgeModule module) {
        return existingDirs(module, module.resources());
    }

    private List<Path> existingDirs(ForgeModule module, List<String> paths) {
        List<Path> result = new ArrayList<>();
        for (String path : paths) {
            Path dir = moduleDir(module.name()).resolve(path);
            if (java.nio.file.Files.isDirectory(dir)) {
                result.add(dir);
            }
        }
        return result;
    }
}

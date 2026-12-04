package jo.forge.engine.pipeline;

import jo.forge.engine.model.ForgeModule;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Disposition canonique des répertoires d'un projet Forge (source de vérité unique —
 * les tâches, le magasin d'état et les diagnostics s'y réfèrent).
 *
 * <pre>
 *   &lt;racine&gt;/&lt;module&gt;/src/...          sources et ressources déclarées
 *   &lt;racine&gt;/build/&lt;module&gt;/classes/    sorties de compilation
 *   &lt;racine&gt;/build/&lt;module&gt;/libs/       artefacts (jar, plus tard APK)
 *   &lt;racine&gt;/.forge/state/              magasin d'empreintes (décision D-12)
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
     * Répertoire de build d'un module (racine de toutes ses sorties).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/build/<module>}.
     */
    public Path buildDir(String moduleName) {
        return root.resolve("build").resolve(toModuleDirectory(moduleName));
    }

    /**
     * Répertoire des classes compilées d'un module.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/build/<module>/classes}.
     */
    public Path classesDir(String moduleName) {
        return buildDir(moduleName).resolve("classes");
    }

    /**
     * Répertoire de la COPIE réécrite par la transformation Hilt d'un module
     * (v0.4.5, décision D-29) : la sortie de compilation y est copiée PUIS les
     * superclasses des classes {@code @AndroidEntryPoint} y sont permutées —
     * l'original ({@link #classesDir(String)}) n'est JAMAIS modifié en place
     * (il reste l'oracle d'empreinte des tâches de compilation). C'est ce
     * répertoire que le dexeur et les consommateurs aval collectent quand
     * Hilt est actif pour le module.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/build/<module>/classes-hilt}.
     */
    public Path classesHiltDir(String moduleName) {
        return buildDir(moduleName).resolve("classes-hilt");
    }

    /**
     * Artefact jar d'un module.
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/build/<module>/libs/<module>.jar} (nom aplati).
     */
    public Path jarFile(String moduleName) {
        return root.resolve("build").resolve(toModuleDirectory(moduleName))
                .resolve("libs")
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
     * Répertoire des sources GÉNÉRÉES par les processeurs d'annotations d'un
     * module (v0.4.3) — la trace lisible de ce que l'apt a produit (les classes
     * générées vivent dans le répertoire de classes du module, comme javac).
     *
     * @param moduleName nom du module.
     * @return {@code <racine>/build/<module>/generated/sources/annotations}.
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
     * @return {@code <racine>/build/<module>/generated/sources/ksp}.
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
     * @param moduleName nom du module.
     * @return {@code <racine>/build/<module>/generated/ksp-état}.
     */
    public Path generatedKspStateDir(String moduleName) {
        return buildDir(moduleName).resolve("generated").resolve("ksp-état");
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

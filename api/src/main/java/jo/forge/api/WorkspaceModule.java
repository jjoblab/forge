package jo.forge.api;

import java.util.List;

/**
 * Un module tel que le moteur le présente à l'ÉDITEUR (protocole 15, réponse
 * {@code WORKSPACE_MODEL}) : le routeur fichier → module de lspjava en déduit
 * ses contextes, la session lspkotlin ses racines, lspxml ses racines res.
 *
 * <p>Les racines sont des chemins ABSOLUS : l'éditeur n'a pas à connaître la
 * disposition {@code build/<module>} du moteur — le moteur les résout toutes
 * (sources déclarées, sources GÉNÉRÉES : BuildConfig, ViewBinding, KSP, Hilt).
 * Les racines générées ne vivent que si la génération correspondante existe
 * (une racine inexistante n'est pas listée — jamais un leurre).</p>
 *
 * @param name              nom unique du module (ex. {@code app}).
 * @param type              type du module ({@code application},
 *                          {@code android-library}, {@code java-library}).
 * @param language          langage principal ({@code java} ou {@code kotlin}).
 * @param javaRelease       niveau Java de compilation.
 * @param sourceRoots       racines de sources existantes (chemins absolus).
 * @param generatedRoots    racines de sources GÉNÉRÉES existantes (BuildConfig,
 *                          ViewBinding, KSP, Hilt — chemins absolus, seulement
 *                          celles qui existent sur disque).
 * @param testSourceRoots   racines de sources de test existantes.
 * @param resourceRoots     répertoires de ressources (chemins absolus, Android).
 * @param moduleDependencies noms des modules frères dont celui-ci dépend.
 * @param android           vrai si le module porte une facette Android.
 * @param composeActive     Compose ACTIF pour ce module (sonde du classpath
 *                          résolu si disponible, sinon le drapeau déclaré du
 *                          DSL — l'éditeur signale les fonctions
 *                          {@code @Composable}).
 * @param compilerPlugins   les plugins compilateur Kotlin que le moteur passe à
 *                          kotlinc pour ce module (noms de fichiers des jars,
 *                          ex. {@code compose-compiler.jar}) ; vide sans Compose.
 */
public record WorkspaceModule(String name, String type, String language,
                              int javaRelease, List<String> sourceRoots,
                              List<String> generatedRoots,
                              List<String> testSourceRoots,
                              List<String> resourceRoots,
                              List<String> moduleDependencies, boolean android,
                              boolean composeActive,
                              List<String> compilerPlugins) {

    public WorkspaceModule {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Nom de module absent");
        }
        type = type == null ? "" : type;
        language = language == null ? "java" : language;
        sourceRoots = sourceRoots == null ? List.of() : List.copyOf(sourceRoots);
        generatedRoots = generatedRoots == null ? List.of()
                : List.copyOf(generatedRoots);
        testSourceRoots = testSourceRoots == null ? List.of()
                : List.copyOf(testSourceRoots);
        resourceRoots = resourceRoots == null ? List.of()
                : List.copyOf(resourceRoots);
        moduleDependencies = moduleDependencies == null ? List.of()
                : List.copyOf(moduleDependencies);
        compilerPlugins = compilerPlugins == null ? List.of()
                : List.copyOf(compilerPlugins);
    }
}

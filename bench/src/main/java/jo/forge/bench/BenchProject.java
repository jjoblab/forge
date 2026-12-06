package jo.forge.bench;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Un projet du banc : les scénarios qui s'y appliquent et leurs éditions
 * scriptées. Le catalogue ci-dessous est la TABLE DE RÉFÉRENCE du chantier 0 —
 * chaque éditeur d'un marqueur cassé doit mettre à jour la définition (le test
 * {@code BenchProjectTest} vérifie que chaque marqueur existe toujours, exactement
 * une fois, dans l'exemple du dépôt).
 *
 * <p>Pourquoi ces projets : la feuille de route exige au minimum
 * {@code application-compose}, {@code kotlin-hilt}, {@code multi-modules-java}
 * et {@code application-moderne} ; {@code application-android} s'y ajoute —
 * c'est l'exemple de référence du chantier 9 (déploiement sans réinstallation),
 * il faut ses valeurs de départ dès maintenant.</p>
 *
 * <p>Pourquoi ces cibles : les modifications touchent des fichiers STABLES des
 * exemples (salutations, formatage, padding Compose) — des corps de méthode
 * sans effet en cascade (S3/S4), une méthode publique AJOUTÉE dans un module
 * consommé (S5 : l'ABI change, les consommateurs doivent recompiler), une
 * entrée de ressource (S6) et une dépendance réelle (S7 : gson 2.10.1,
 * résolue depuis Maven Central comme en production).</p>
 *
 * <p>Les contenus multi-lignes vivent dans des CONSTANTES en concaténation
 * explicite : un bloc de texte imbriqué dans le constructeur perdrait son
 * indentation à la compilation du marqueur (mesuré au premier passage du banc
 * — l'ancrage S5 se fait sur le DÉBUT du javadoc, multi-lignes).</p>
 *
 * @param nom       le nom du répertoire sous {@code examples/}.
 * @param scenarios les scénarios applicables, et leurs éditions (S1/S2
 *                  n'éditent rien).
 */
public record BenchProject(String name, Map<CodeScenario, List<EditionScenario>> scenarios) {

    /**
     * Marqueur S5 de multi-modules-java : le DÉBUT du javadoc de join,
     * multi-lignes — insérer avant une ligne DU javadoc casserait le
     * commentaire, insérer avant la signature collerait la méthode sous un
     * javadoc qui n'est pas le sien.
     */
    private static final String MARQUEUR_JAVADOC_JOIN =
            "    /**\n     * Joint des mots avec un séparateur.";

    /** La méthode publique ajoutée par S5 à multi-modules-java (ABI changée). */
    private static final String SPLIT_METHOD = "    /**\n"
            + "     * Coupe un texte en mots (méthode publique ajoutée par le\n"
            + "     * scénario S5 du banc : l'ABI du module change, ses\n"
            + "     * consommateurs doivent recompiler).\n"
            + "     */\n"
            + "    public static String[] split(String text) {\n"
            + "        return text.isBlank() ? new String[0] : text.trim().split(\"\\\\s+\");\n"
            + "    }\n";

    /** La méthode publique ajoutée par S5 à application-moderne (ABI changée). */
    private static final String BRACKET_METHOD = "    /**\n"
            + "     * Encadre un texte (méthode publique ajoutée par le scénario S5\n"
            + "     * du banc : l'ABI du module change, ses consommateurs doivent\n"
            + "     * recompiler).\n"
            + "     */\n"
            + "    public static String bracket(String text) {\n"
            + "        return \"[\" + text + \"]\";\n"
            + "    }\n";

    /** La ligne de dépendance ajoutée par S7 (dans le bloc dependencies). */
    private static final String GSON_DEPENDENCY =
            "    implementation 'com.google.code.gson:gson:2.10.1'";

    /** L'entrée de ressource ajoutée par S6 (avant la fermante). */
    private static final String RESSOURCE_S6 =
            "    <string name=\"banc_s6\">Ajout du scénario S6</string>";

    /** Les scénarios applicables, dans l'ordre S1..S7. */
    public Set<CodeScenario> applicable() {
        return scenarios.keySet();
    }

    /** Les éditions d'un scénario (vide pour S1/S2). */
    public List<EditionScenario> editions(CodeScenario scenario) {
        return scenarios.getOrDefault(scenario, List.of());
    }

    /** Le catalogue des projets du banc, dans l'ordre d'exécution. */
    public static List<BenchProject> catalog() {
        return List.of(
                new BenchProject("multi-modules-java", Map.of(
                        CodeScenario.S3, List.of(new EditionScenario(
                                "core/src/main/java/demo/core/Greetings.java",
                                EditionScenario.Type.REMPLACER,
                                "\"Bonjour, \"", "\"Bonsoir, \"")),
                        CodeScenario.S5, List.of(new EditionScenario(
                                "core/src/main/java/demo/core/Texts.java",
                                EditionScenario.Type.REMPLACER,
                                MARQUEUR_JAVADOC_JOIN,
                                SPLIT_METHOD + "\n" + MARQUEUR_JAVADOC_JOIN)),
                        CodeScenario.S7, List.of(new EditionScenario(
                                "app/build.gradle",
                                EditionScenario.Type.INSERT_AFTER,
                                "dependencies {", GSON_DEPENDENCY)))),
                new BenchProject("application-android", Map.of(
                        CodeScenario.S3, List.of(new EditionScenario(
                                "core/src/main/java/demo/core/Greetings.java",
                                EditionScenario.Type.REMPLACER,
                                "\"Salutations de Forge\"", "\"Salutations du banc\"")),
                        CodeScenario.S6, List.of(new EditionScenario(
                                "app/src/main/res/values/strings.xml",
                                EditionScenario.Type.INSERT_BEFORE,
                                "</resources>", RESSOURCE_S6)))),
                new BenchProject("application-compose", Map.of(
                        CodeScenario.S4, List.of(new EditionScenario(
                                "app/src/main/kotlin/demo/app/MainActivity.kt",
                                EditionScenario.Type.REMPLACER,
                                "Modifier.padding(16.dp)", "Modifier.padding(24.dp)")),
                        CodeScenario.S6, List.of(new EditionScenario(
                                "app/src/main/res/values/strings.xml",
                                EditionScenario.Type.INSERT_BEFORE,
                                "</resources>", RESSOURCE_S6)))),
                new BenchProject("kotlin-hilt", Map.of(
                        CodeScenario.S4, List.of(new EditionScenario(
                                "di/src/main/kotlin/demo/di/Greeter.kt",
                                EditionScenario.Type.REMPLACER,
                                "override fun greet(): String = message",
                                "override fun greet(): String = message.trim()")))),
                new BenchProject("application-moderne", Map.of(
                        CodeScenario.S3, List.of(new EditionScenario(
                                "core/src/main/java/demo/core/Formatter.java",
                                EditionScenario.Type.REMPLACER,
                                "\"=== \" + text + \" ===\"", "\"== \" + text + \" ==\"")),
                        CodeScenario.S4, List.of(new EditionScenario(
                                "core/src/main/kotlin/demo/core/Formats.kt",
                                EditionScenario.Type.REMPLACER,
                                "Formatter.title(text)", "Formatter.title(text).trim()")),
                        CodeScenario.S5, List.of(new EditionScenario(
                                "core/src/main/java/demo/core/Formatter.java",
                                EditionScenario.Type.INSERT_BEFORE,
                                "public static String user(long id, String name)",
                                BRACKET_METHOD + "\n")),
                        CodeScenario.S6, List.of(new EditionScenario(
                                "app/src/main/res/values/strings.xml",
                                EditionScenario.Type.INSERT_BEFORE,
                                "</resources>", RESSOURCE_S6)))));
    }

    /** Retrouve un projet du catalogue par nom (null si absent). */
    public static BenchProject byName(String name) {
        for (BenchProject project : catalog()) {
            if (project.name().equals(name)) {
                return project;
            }
        }
        return null;
    }

    /**
     * Les scénarios EFFECTIFS d'un projet pour une sélection demandée :
     * l'intersection, dans l'ordre S1..S7 — S1 et S2 sont applicables à tout
     * projet (ils n'éditent rien), les autres selon le projet. Une sélection
     * vide ou nulle demande TOUT l'applicable. Le banc complète lui-même :
     * sans S1, un échauffement non mesuré précède (S2 « sans modification »
     * n'a de sens que sur un état déjà bâti).
     */
    public List<CodeScenario> effectiveScenarios(List<CodeScenario> requests) {
        List<CodeScenario> effective = new java.util.ArrayList<>();
        for (CodeScenario code : CodeScenario.values()) {
            boolean requested = requests == null || requests.contains(code);
            if (!requested) {
                continue;
            }
            if (code == CodeScenario.S1 || code == CodeScenario.S2
                    || scenarios.containsKey(code)) {
                effective.add(code);
            }
        }
        return effective;
    }
}

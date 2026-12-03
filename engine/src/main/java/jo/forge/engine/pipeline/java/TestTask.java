package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Tâche {@code <module>:test} (lot L3, constat F-6) : exécute les tests
 * compilés du module — la tâche concrète qui fait EXISTER les agrégats
 * {@code test} et {@code build} du répertoire de tâches.
 *
 * <p>Exécution EN PROCESSUS par réflexion — le moteur ne dépend d'aucun
 * framework de test (même principe que le compilateur Kotlin, réflexion
 * uniquement) : JUnit 4 ({@code org.junit.runner.JUnitCore}) et JUnit 5
 * ({@code org.junit.platform.launcher}) sont découverts sur le CLASSPATH DE
 * TEST et invoqués par réflexion. Les classes candidates sont celles qui
 * portent {@code @Test} (JUnit 4 ou Jupiter) ou {@code @ParameterizedTest}
 * (Jupiter).</p>
 *
 * <p>Périmètre assumé (documenté, jamais silencieux) : l'exécution exige un
 * chargeur d'URLs (tests de bibliothèques Java sur JVM de développement) ;
 * sur l'ART d'un appareil, les tests sont COMPILÉS mais leur exécution
 * demanderait le dexage préalable du classpath de test (feuille de route) —
 * la tâche le dit en WARN et réussit.</p>
 */
public final class TestTask implements Task {

    /** Version du code de cette tâche. */
    static final String TASK_VERSION = "1";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final Path classpathFileTest;

    /**
     * Crée la tâche.
     *
     * @param module           module concerné.
     * @param layout           disposition du projet.
     * @param classpathFileTest fichier de classpath de TEST résolu.
     */
    public TestTask(ForgeModule module, ProjectLayout layout, Path classpathFileTest) {
        this.module = module;
        this.layout = layout;
        this.classpathFileTest = classpathFileTest;
    }

    @Override
    public String name() {
        return module.testTaskName();
    }

    @Override
    public List<String> dependencies() {
        return List.of(module.compileTestTaskName());
    }

    @Override
    public TaskIO io() {
        List<Path> entrées = new ArrayList<>(List.of(répertoireClassesTest(),
                layout.classesDir(module.name())));
        List<Path> fichiers = new ArrayList<>(List.of(classpathFileTest));
        return new TaskIO(fichiers, entrées,
                Map.of("runner", "forge-test:" + TASK_VERSION),
                List.of(fichierRésultats()), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws Exception {
        context.checkCancelled();
        Path classesTest = répertoireClassesTest();
        if (!Files.isDirectory(classesTest) || vide(classesTest)) {
            context.logger().info("aucun test — rien à exécuter");
            écrireRésultats(0, 0, 0, "aucun test");
            return;
        }
        List<Path> jars = jarsTest();
        List<URL> urls = new ArrayList<>();
        urls.add(classesTest.toUri().toURL());
        urls.add(layout.classesDir(module.name()).toUri().toURL());
        for (Path jar : jars) {
            urls.add(jar.toUri().toURL());
        }
        try (URLClassLoader chargeur = new URLClassLoader(urls.toArray(URL[]::new),
                TestTask.class.getClassLoader())) {
            List<String> candidates = classesCandidate(classesTest, chargeur);
            if (candidates.isEmpty()) {
                context.logger().info("aucune classe de test (ni @Test JUnit 4 ni"
                        + " Jupiter) — rien à exécuter");
                écrireRésultats(0, 0, 0, "aucune classe de test");
                return;
            }
            RésultatEssai résultat = exécuter(candidates, chargeur, context);
            écrireRésultats(résultat.exécutés, résultat.échecs, résultat.ignorés,
                    résultat.exécutés + " test(s)");
            context.logger().info(résultat.exécutés + " test(s) exécuté(s), "
                    + résultat.échecs + " échec(s)");
            if (résultat.échecs > 0) {
                throw new IllegalStateException(résultat.échecs
                        + " test(s) en échec — voir les diagnostics");
            }
        } catch (IOException | RuntimeException chargeImpossible) {
            if (estArt()) {
                // Documenté : l'exécution sur ART exige le dexage du classpath.
                context.logger().warn("tests compilés mais NON exécutés sur"
                        + " l'appareil (ART : dexage du classpath de test à venir,"
                        + " feuille de route) — " + chargeImpossible.getMessage());
                écrireRésultats(0, 0, 0, "non exécutés sur ART");
                return;
            }
            throw chargeImpossible;
        }
    }

    /** Le moteur tourne-t-il sur l'ART d'un appareil ? */
    private static boolean estArt() {
        return EcjCompiler.surArt();
    }

    /** Exécute les classes candidates : Jupiter d'abord, JUnit 4 ensuite. */
    private RésultatEssai exécuter(List<String> classes, URLClassLoader chargeur,
                                    TaskContext context) throws Exception {
        List<String> jupiter = new ArrayList<>();
        List<String> junit4 = new ArrayList<>();
        for (String nom : classes) {
            Class<?> classe = charger(nom, chargeur, context);
            if (classe == null) {
                continue;
            }
            if (porteAnnotation(classe, chargeur, "org.junit.jupiter.api.Test")
                    || porteAnnotation(classe, chargeur,
                    "org.junit.jupiter.params.ParameterizedTest")) {
                jupiter.add(nom);
            } else if (porteAnnotation(classe, chargeur, "org.junit.Test")) {
                junit4.add(nom);
            }
        }
        RésultatEssai total = new RésultatEssai(0, 0, 0);
        if (!jupiter.isEmpty()) {
            if (chargeur.loadClass("org.junit.platform.launcher.LauncherFactory")
                    .getClassLoader() == chargeur) {
                total = total.plus(jupiter(jupiter, chargeur, context));
            } else {
                context.logger().warn(jupiter.size() + " classe(s) Jupiter mais"
                        + " junit-platform-launcher absent du classpath de test"
                        + " — ajoutez-le (testRuntimeOnly)");
            }
        }
        if (!junit4.isEmpty()) {
            total = total.plus(junit4(junit4, chargeur, context));
        }
        if (jupiter.isEmpty() && junit4.isEmpty()) {
            context.logger().warn("aucun framework de test sur le classpath"
                    + " (JUnit 4 ou Jupiter) — tests non exécutés");
        }
        return total;
    }

    /** JUnit 5 : launcher + SummaryGeneratingListener, tout par réflexion. */
    private RésultatEssai jupiter(List<String> classes, URLClassLoader chargeur,
                                   TaskContext context) throws Exception {
        Class<?> sélecteurs = chargeur.loadClass(
                "org.junit.platform.engine.discovery.DiscoverySelectors");
        Class<?> typeSélecteur = chargeur.loadClass("org.junit.platform.engine.DiscoverySelector");
        Object builder = chargeur.loadClass(
                "org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder")
                .getMethod("request").invoke(null);
        Object tableau = Array.newInstance(typeSélecteur, classes.size());
        for (int i = 0; i < classes.size(); i++) {
            Object sélecteur = sélecteurs.getMethod("selectClass", String.class)
                    .invoke(null, classes.get(i));
            Array.set(tableau, i, sélecteur);
        }
        builder.getClass().getMethod("selectors", tableau.getClass())
                .invoke(builder, tableau);
        Object requête = builder.getClass().getMethod("build").invoke(builder);
        Object lanceur = chargeur.loadClass(
                "org.junit.platform.launcher.core.LauncherFactory")
                .getMethod("create").invoke(null);
        Object écouteur = chargeur.loadClass(
                "org.junit.platform.launcher.listeners.SummaryGeneratingListener")
                .getConstructor().newInstance();
        lanceur.getClass().getMethod("execute",
                        chargeur.loadClass("org.junit.platform.launcher.LauncherDiscoveryRequest"),
                        chargeur.loadClass("org.junit.platform.launcher.TestExecutionListener"))
                .invoke(lanceur, requête, écouteur);
        Object résumé = écouteur.getClass().getMethod("getSummary").invoke(écouteur);
        long réussis = (long) résumé.getClass().getMethod("getTestsSucceededCount")
                .invoke(résumé);
        long échecs = (long) résumé.getClass().getMethod("getTestsFailedCount")
                .invoke(résumé);
        long ignorés = (long) résumé.getClass().getMethod("getTestsSkippedCount")
                .invoke(résumé);
        // Les échecs : diagnostics structurés (l'éditeur saute au test fautif).
        @SuppressWarnings("unchecked")
        List<Object> pannes = (List<Object>) résumé.getClass()
                .getMethod("getFailures").invoke(résumé);
        for (Object panne : pannes) {
            String entête = (String) panne.getClass().getMethod("getTestHeader")
                    .invoke(panne);
            Throwable cause = (Throwable) panne.getClass().getMethod("getException")
                    .invoke(panne);
            context.diagnostics().report(Diagnostic.error("test",
                    entête + " : " + (cause == null ? "" : cause.getMessage())));
            context.logger().error(entête + " : " + (cause == null ? "" : cause.getMessage()));
        }
        return new RésultatEssai((int) (réussis + échecs), (int) échecs, (int) ignorés);
    }

    /** JUnit 4 : JUnitCore.run(Class…), tout par réflexion. */
    private RésultatEssai junit4(List<String> classes, URLClassLoader chargeur,
                                  TaskContext context) throws Exception {
        Object noyau = chargeur.loadClass("org.junit.runner.JUnitCore")
                .getConstructor().newInstance();
        Object tableau = Array.newInstance(Class.class, classes.size());
        for (int i = 0; i < classes.size(); i++) {
            Array.set(tableau, i, chargeur.loadClass(classes.get(i)));
        }
        Object résultat = noyau.getClass().getMethod("run", tableau.getClass())
                .invoke(noyau, tableau);
        int exécutés = (int) résultat.getClass().getMethod("getRunCount").invoke(résultat);
        int échecs = (int) résultat.getClass().getMethod("getFailureCount").invoke(résultat);
        int ignorés = (int) résultat.getClass().getMethod("getIgnoreCount").invoke(résultat);
        @SuppressWarnings("unchecked")
        List<Object> pannes = (List<Object>) résultat.getClass()
                .getMethod("getFailures").invoke(résultat);
        for (Object panne : pannes) {
            String entête = (String) panne.getClass().getMethod("getTestHeader")
                    .invoke(panne);
            String message = (String) panne.getClass().getMethod("getMessage")
                    .invoke(panne);
            context.diagnostics().report(Diagnostic.error("test",
                    entête + " : " + (message == null ? "" : message)));
            context.logger().error(entête + " : " + (message == null ? "" : message));
        }
        return new RésultatEssai(exécutés, échecs, ignorés);
    }

    /** Charge une classe candidate ; un échec de chargement est signalé, jamais fatal. */
    private static Class<?> charger(String nom, URLClassLoader chargeur,
                                    TaskContext context) {
        try {
            Class<?> classe = Class.forName(nom, false, chargeur);
            return classe.isInterface() || java.lang.reflect.Modifier.isAbstract(
                    classe.getModifiers()) ? null : classe;
        } catch (ClassNotFoundException | NoClassDefFoundError illisible) {
            context.logger().warn("classe de test non chargeable : " + nom);
            return null;
        }
    }

    /** La classe porte-t-elle l'annotation (méthodes propres et héritées) ? */
    private static boolean porteAnnotation(Class<?> classe, ClassLoader chargeur,
                                           String annotation) {
        Class<?> typeAnnotation;
        try {
            typeAnnotation = Class.forName(annotation, false, chargeur);
        } catch (ClassNotFoundException absente) {
            return false;
        }
        java.util.Set<Method> méthodes = new java.util.LinkedHashSet<>();
        méthodes.addAll(List.of(classe.getMethods()));
        méthodes.addAll(List.of(classe.getDeclaredMethods()));
        for (Method méthode : méthodes) {
            for (var annotée : méthode.getAnnotations()) {
                if (typeAnnotation.isInstance(annotée)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Les classes candidates du répertoire de tests (chemins → noms). */
    private static List<String> classesCandidate(Path répertoire, URLClassLoader chargeur)
            throws IOException {
        List<String> noms = new ArrayList<>();
        try (Stream<Path> parcours = Files.walk(répertoire)) {
            parcours.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .filter(p -> !p.getFileName().toString().contains("$"))
                    .forEach(p -> {
                        String relatif = répertoire.relativize(p).toString()
                                .replace('\\', '/');
                        noms.add(relatif.substring(0, relatif.length() - ".class".length())
                                .replace('/', '.'));
                    });
        }
        noms.sort(String::compareTo);
        return noms;
    }

    /** Le classpath de test : jars de compilation + d'exécution du fichier résolu. */
    private List<Path> jarsTest() throws IOException {
        Map<String, Path> jars = new LinkedHashMap<>();
        if (Files.isRegularFile(classpathFileTest)) {
            for (Path jar : ClasspathFile.lireJarsCompilation(classpathFileTest)) {
                jars.put(jar.toString(), jar);
            }
            for (Path jar : ClasspathFile.lireJarsExécution(classpathFileTest)) {
                jars.put(jar.toString(), jar);
            }
        }
        return new ArrayList<>(jars.values());
    }

    private static boolean vide(Path répertoire) throws IOException {
        try (Stream<Path> parcours = Files.walk(répertoire)) {
            return parcours.noneMatch(Files::isRegularFile);
        }
    }

    /** Écrit le petit fichier de résultats (entrée d'oracle de l'avenir). */
    private void écrireRésultats(int exécutés, int échecs, int ignorés, String détail)
            throws IOException {
        Map<String, Object> racine = new LinkedHashMap<>();
        racine.put("exécutés", exécutés);
        racine.put("échecs", échecs);
        racine.put("ignorés", ignorés);
        racine.put("détail", détail);
        Path cible = fichierRésultats();
        Files.createDirectories(cible.getParent());
        Files.writeString(cible, jo.forge.json.Json.write(racine));
    }

    private Path répertoireClassesTest() {
        return layout.buildDir(module.name()).resolve("testClasses");
    }

    private Path fichierRésultats() {
        return layout.buildDir(module.name()).resolve("test-results")
                .resolve("résultats.json");
    }

    /** Le résultat d'un passage de tests. */
    private record RésultatEssai(int exécutés, int échecs, int ignorés) {
        RésultatEssai plus(RésultatEssai autre) {
            return new RésultatEssai(exécutés + autre.exécutés,
                    échecs + autre.échecs, ignorés + autre.ignorés);
        }
    }
}

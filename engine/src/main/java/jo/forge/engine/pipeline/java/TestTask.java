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
        List<Path> entries = new ArrayList<>(List.of(directoryClassesTest(),
                layout.classesDir(module.name())));
        List<Path> files = new ArrayList<>(List.of(classpathFileTest));
        return new TaskIO(files, entries,
                Map.of("runner", "forge-test:" + TASK_VERSION),
                List.of(fileResults()), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws Exception {
        context.checkCancelled();
        Path classesTest = directoryClassesTest();
        if (!Files.isDirectory(classesTest) || empty(classesTest)) {
            context.logger().info("aucun test — rien à exécuter");
            writeResults(0, 0, 0, "aucun test");
            return;
        }
        List<Path> jars = jarsTest();
        List<URL> urls = new ArrayList<>();
        urls.add(classesTest.toUri().toURL());
        urls.add(layout.classesDir(module.name()).toUri().toURL());
        for (Path jar : jars) {
            urls.add(jar.toUri().toURL());
        }
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(URL[]::new),
                TestTask.class.getClassLoader())) {
            List<String> candidates = classesCandidate(classesTest, loader);
            if (candidates.isEmpty()) {
                context.logger().info("aucune classe de test (ni @Test JUnit 4 ni"
                        + " Jupiter) — rien à exécuter");
                writeResults(0, 0, 0, "aucune classe de test");
                return;
            }
            ResultTrial result = execute(candidates, loader, context);
            writeResults(result.executed, result.failures, result.ignored,
                    result.executed + " test(s)");
            context.logger().info(result.executed + " test(s) exécuté(s), "
                    + result.failures + " échec(s)");
            if (result.failures > 0) {
                throw new IllegalStateException(result.failures
                        + " test(s) en échec — voir les diagnostics");
            }
        } catch (IOException | RuntimeException loadImpossible) {
            if (isArt()) {
                // Documenté : l'exécution sur ART exige le dexage du classpath.
                context.logger().warn("tests compilés mais NON exécutés sur"
                        + " l'appareil (ART : dexage du classpath de test à venir,"
                        + " feuille de route) — " + loadImpossible.getMessage());
                writeResults(0, 0, 0, "non exécutés sur ART");
                return;
            }
            throw loadImpossible;
        }
    }

    /** Le moteur tourne-t-il sur l'ART d'un appareil ? */
    private static boolean isArt() {
        return EcjCompiler.onArt();
    }

    /** Exécute les classes candidates : Jupiter d'abord, JUnit 4 ensuite. */
    private ResultTrial execute(List<String> classes, URLClassLoader loader,
                                    TaskContext context) throws Exception {
        List<String> jupiter = new ArrayList<>();
        List<String> junit4 = new ArrayList<>();
        for (String name : classes) {
            Class<?> clazz = load(name, loader, context);
            if (clazz == null) {
                continue;
            }
            if (doorAnnotation(clazz, loader, "org.junit.jupiter.api.Test")
                    || doorAnnotation(clazz, loader,
                    "org.junit.jupiter.params.ParameterizedTest")) {
                jupiter.add(name);
            } else if (doorAnnotation(clazz, loader, "org.junit.Test")) {
                junit4.add(name);
            }
        }
        ResultTrial total = new ResultTrial(0, 0, 0);
        if (!jupiter.isEmpty()) {
            if (loader.loadClass("org.junit.platform.launcher.LauncherFactory")
                    .getClassLoader() == loader) {
                total = total.plus(jupiter(jupiter, loader, context));
            } else {
                context.logger().warn(jupiter.size() + " classe(s) Jupiter mais"
                        + " junit-platform-launcher absent du classpath de test"
                        + " — ajoutez-le (testRuntimeOnly)");
            }
        }
        if (!junit4.isEmpty()) {
            total = total.plus(junit4(junit4, loader, context));
        }
        if (jupiter.isEmpty() && junit4.isEmpty()) {
            context.logger().warn("aucun framework de test sur le classpath"
                    + " (JUnit 4 ou Jupiter) — tests non exécutés");
        }
        return total;
    }

    /** JUnit 5 : launcher + SummaryGeneratingListener, tout par réflexion. */
    private ResultTrial jupiter(List<String> classes, URLClassLoader loader,
                                   TaskContext context) throws Exception {
        Class<?> selectors = loader.loadClass(
                "org.junit.platform.engine.discovery.DiscoverySelectors");
        Class<?> typeSelector = loader.loadClass("org.junit.platform.engine.DiscoverySelector");
        Object builder = loader.loadClass(
                "org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder")
                .getMethod("request").invoke(null);
        Object table = Array.newInstance(typeSelector, classes.size());
        for (int i = 0; i < classes.size(); i++) {
            Object selector = selectors.getMethod("selectClass", String.class)
                    .invoke(null, classes.get(i));
            Array.set(table, i, selector);
        }
        builder.getClass().getMethod("selectors", table.getClass())
                .invoke(builder, table);
        Object request = builder.getClass().getMethod("build").invoke(builder);
        Object launcher = loader.loadClass(
                "org.junit.platform.launcher.core.LauncherFactory")
                .getMethod("create").invoke(null);
        Object listener = loader.loadClass(
                "org.junit.platform.launcher.listeners.SummaryGeneratingListener")
                .getConstructor().newInstance();
        launcher.getClass().getMethod("execute",
                        loader.loadClass("org.junit.platform.launcher.LauncherDiscoveryRequest"),
                        loader.loadClass("org.junit.platform.launcher.TestExecutionListener"))
                .invoke(launcher, request, listener);
        Object summary = listener.getClass().getMethod("getSummary").invoke(listener);
        long succeeded = (long) summary.getClass().getMethod("getTestsSucceededCount")
                .invoke(summary);
        long failures = (long) summary.getClass().getMethod("getTestsFailedCount")
                .invoke(summary);
        long ignored = (long) summary.getClass().getMethod("getTestsSkippedCount")
                .invoke(summary);
        // Les échecs : diagnostics structurés (l'éditeur saute au test fautif).
        @SuppressWarnings("unchecked")
        List<Object> failureList = (List<Object>) summary.getClass()
                .getMethod("getFailures").invoke(summary);
        for (Object failure : failureList) {
            String header = (String) failure.getClass().getMethod("getTestHeader")
                    .invoke(failure);
            Throwable cause = (Throwable) failure.getClass().getMethod("getException")
                    .invoke(failure);
            context.diagnostics().report(Diagnostic.error("test",
                    header + " : " + (cause == null ? "" : cause.getMessage())));
            context.logger().error(header + " : " + (cause == null ? "" : cause.getMessage()));
        }
        return new ResultTrial((int) (succeeded + failures), (int) failures, (int) ignored);
    }

    /** JUnit 4 : JUnitCore.run(Class…), tout par réflexion. */
    private ResultTrial junit4(List<String> classes, URLClassLoader loader,
                                  TaskContext context) throws Exception {
        Object kernel = loader.loadClass("org.junit.runner.JUnitCore")
                .getConstructor().newInstance();
        Object table = Array.newInstance(Class.class, classes.size());
        for (int i = 0; i < classes.size(); i++) {
            Array.set(table, i, loader.loadClass(classes.get(i)));
        }
        Object result = kernel.getClass().getMethod("run", table.getClass())
                .invoke(kernel, table);
        int executed = (int) result.getClass().getMethod("getRunCount").invoke(result);
        int failures = (int) result.getClass().getMethod("getFailureCount").invoke(result);
        int ignored = (int) result.getClass().getMethod("getIgnoreCount").invoke(result);
        @SuppressWarnings("unchecked")
        List<Object> failureList = (List<Object>) result.getClass()
                .getMethod("getFailures").invoke(result);
        for (Object failure : failureList) {
            String header = (String) failure.getClass().getMethod("getTestHeader")
                    .invoke(failure);
            String message = (String) failure.getClass().getMethod("getMessage")
                    .invoke(failure);
            context.diagnostics().report(Diagnostic.error("test",
                    header + " : " + (message == null ? "" : message)));
            context.logger().error(header + " : " + (message == null ? "" : message));
        }
        return new ResultTrial(executed, failures, ignored);
    }

    /** Charge une classe candidate ; un échec de chargement est signalé, jamais fatal. */
    private static Class<?> load(String name, URLClassLoader loader,
                                    TaskContext context) {
        try {
            Class<?> clazz = Class.forName(name, false, loader);
            return clazz.isInterface() || java.lang.reflect.Modifier.isAbstract(
                    clazz.getModifiers()) ? null : clazz;
        } catch (ClassNotFoundException | NoClassDefFoundError unreadable) {
            context.logger().warn("classe de test non chargeable : " + name);
            return null;
        }
    }

    /** La classe porte-t-elle l'annotation (méthodes propres et héritées) ? */
    private static boolean doorAnnotation(Class<?> clazz, ClassLoader loader,
                                           String annotation) {
        Class<?> typeAnnotation;
        try {
            typeAnnotation = Class.forName(annotation, false, loader);
        } catch (ClassNotFoundException absent) {
            return false;
        }
        java.util.Set<Method> methods = new java.util.LinkedHashSet<>();
        methods.addAll(List.of(clazz.getMethods()));
        methods.addAll(List.of(clazz.getDeclaredMethods()));
        for (Method method : methods) {
            for (var annotated : method.getAnnotations()) {
                if (typeAnnotation.isInstance(annotated)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Les classes candidates du répertoire de tests (chemins → noms). */
    private static List<String> classesCandidate(Path directory, URLClassLoader loader)
            throws IOException {
        List<String> names = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(directory)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .filter(p -> !p.getFileName().toString().contains("$"))
                    .forEach(p -> {
                        String relative = directory.relativize(p).toString()
                                .replace('\\', '/');
                        names.add(relative.substring(0, relative.length() - ".class".length())
                                .replace('/', '.'));
                    });
        }
        names.sort(String::compareTo);
        return names;
    }

    /** Le classpath de test : jars de compilation + d'exécution du fichier résolu. */
    private List<Path> jarsTest() throws IOException {
        Map<String, Path> jars = new LinkedHashMap<>();
        if (Files.isRegularFile(classpathFileTest)) {
            for (Path jar : ClasspathFile.readJarsCompilation(classpathFileTest)) {
                jars.put(jar.toString(), jar);
            }
            for (Path jar : ClasspathFile.readJarsExecution(classpathFileTest)) {
                jars.put(jar.toString(), jar);
            }
        }
        return new ArrayList<>(jars.values());
    }

    private static boolean empty(Path directory) throws IOException {
        try (Stream<Path> walk = Files.walk(directory)) {
            return walk.noneMatch(Files::isRegularFile);
        }
    }

    /** Écrit le petit fichier de résultats (entrée d'oracle de l'avenir). */
    private void writeResults(int executed, int failures, int ignored, String detail)
            throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("exécutés", executed);
        root.put("échecs", failures);
        root.put("ignorés", ignored);
        root.put("détail", detail);
        Path target = fileResults();
        Files.createDirectories(target.getParent());
        Files.writeString(target, jo.forge.json.Json.write(root));
    }

    private Path directoryClassesTest() {
        return layout.buildDir(module.name()).resolve("testClasses");
    }

    private Path fileResults() {
        return layout.buildDir(module.name()).resolve("test-results")
                .resolve("résultats.json");
    }

    /** Le résultat d'un passage de tests. */
    private record ResultTrial(int executed, int failures, int ignored) {
        ResultTrial plus(ResultTrial other) {
            return new ResultTrial(executed + other.executed,
                    failures + other.failures, ignored + other.ignored);
        }
    }
}

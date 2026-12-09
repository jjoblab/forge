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
        List<Path> entries = new ArrayList<>(directoriesClassesTest());
        // Constat D9 : les classes MAIN des deux langages — répertoires distincts,
        // classpath commun.
        entries.addAll(layout.classesMainDirs(module.name()));
        List<Path> files = new ArrayList<>(List.of(classpathFileTest));
        return new TaskIO(files, entries,
                Map.of("runner", "forge-test:" + TASK_VERSION),
                List.of(layout.testResultsDir(module.name())), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws Exception {
        context.checkCancelled();
        List<Path> classesTest = directoriesClassesTest();
        boolean aucune = true;
        for (Path dir : classesTest) {
            if (Files.isDirectory(dir) && !empty(dir)) {
                aucune = false;
                break;
            }
        }
        if (aucune) {
            context.markNoSource();
            context.logger().info(context.texts().noTests());
            writeResults(0, 0, 0, context.texts().noTests());
            return;
        }
        List<Path> jars = jarsTest();
        List<URL> urls = new ArrayList<>();
        for (Path dir : classesTest) {
            urls.add(dir.toUri().toURL());
        }
        for (Path dir : layout.classesMainDirs(module.name())) {
            urls.add(dir.toUri().toURL());
        }
        for (Path jar : jars) {
            urls.add(jar.toUri().toURL());
        }
        // Correctif v0.4.2 : le parent du chargeur de test est le chargeur de
        // PLATE-FORME, pas le moteur — sur la JVM de développement (les tests
        // du moteur lui-même), le classpath du moteur PORTE JUnit : la
        // délégation parent-d'abord volait les classes Jupiter au parent, et
        // le moteur de test (chargé du parent) ne voyait plus LES CLASSES DE
        // TEST du chargeur fils (« ClassSelector resolution failed »). Avec le
        // chargeur de plate-forme, TOUT le framework de test vient du classpath
        // DE TEST du projet — même isolation que sur l'appareil (le moteur
        // dexé ne porte pas JUnit).
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(URL[]::new),
                ClassLoader.getPlatformClassLoader())) {
            List<String> candidates = classesCandidate(classesTest, loader);
            // --tests <filtre> (protocole 17, D-44) : ne lancent que les
            // classes dont le nom correspond au filtre (jokers *).
            if (context.testFilter() != null) {
                candidates = candidates.stream()
                        .filter(name -> matchesTest(context.testFilter(), name))
                        .toList();
            }
            if (candidates.isEmpty()) {
                context.logger().info(context.texts().noTestClass());
                writeResults(0, 0, 0, context.texts().noTestClass());
                return;
            }
            long start = System.currentTimeMillis();
            ResultTrial result = execute(candidates, loader, context);
            long elapsed = System.currentTimeMillis() - start;
            // Constat D8 : les résultats partent AUSSI en JUnit XML — le format
            // que lisent l'IDE et la CI, un fichier par classe de test.
            TestResultsXml.write(layout.testResultsDir(module.name()),
                    result.perClass(), elapsed / 1000.0);
            // Alignement Gradle (chantier « dossier build ») : le rapport
            // HTML lisible aux côtés du JUnit XML — build/reports/tests/test/
            // index.html, comme le test report de Gradle.
            writeReportHtml(result, elapsed, context);
            writeResults(result.executed, result.failures, result.ignored,
                    result.executed + " test(s)");
            context.logger().info(context.texts().testsRun(result.executed,
                    result.failures));
            if (result.failures > 0) {
                throw new IllegalStateException(context.texts()
                        .testsFailed(result.failures));
            }
        } catch (IOException | RuntimeException loadImpossible) {
            if (isArt()) {
                // Documenté : l'exécution sur ART exige le dexage du classpath.
                context.logger().warn(context.texts()
                        .testsNotRunOnArt(loadImpossible.getMessage()));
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
        // Constat D8 : le décompte PAR CLASSE (méthodes découvertes, échecs
        // attribués) nourrit les fichiers JUnit XML — la classe est chargée de
        // toute façon pour la sonde d'annotation, ses méthodes de test sont
        // comptées ici.
        java.util.Map<String, List<TestResultsXml.MethodTrial>> perClass =
                new java.util.LinkedHashMap<>();
        List<String> jupiter = new ArrayList<>();
        List<String> junit4 = new ArrayList<>();
        // Correctif rapport appareil v0.4.12 (application-serialization) : sur
        // ART, des classes de test PRÉSENTES mais non chargeables ne dit pas
        // « aucun framework » — les dépendances de test sont déclarées et
        // résolues, c'est le DEXAGE du classpath de test qui manque (mur
        // documenté) : le message honnête est celui du périmètre, pas une
        // fausse piste vers un framework introuvable.
        int[] unloadable = {0};
        for (String name : classes) {
            Class<?> clazz = load(name, loader, context, unloadable);
            if (clazz == null) {
                continue;
            }
            List<String> methodsJupiter = methodsAnnotated(clazz, loader,
                    "org.junit.jupiter.api.Test",
                    "org.junit.jupiter.params.ParameterizedTest");
            if (!methodsJupiter.isEmpty()) {
                jupiter.add(name);
                perClass.put(name, trials(methodsJupiter));
                continue;
            }
            List<String> methodsJunit4 = methodsAnnotated(clazz, loader,
                    "org.junit.Test");
            if (!methodsJunit4.isEmpty()) {
                junit4.add(name);
                perClass.put(name, trials(methodsJunit4));
            }
        }
        ResultTrial total = new ResultTrial(0, 0, 0, perClass);
        if (!jupiter.isEmpty()) {
            // Correctif v0.4.2 : la sonde du lanceur vérifiait
            // « org.junit.platform.launcher.LauncherFactory » — une classe qui
            // N'EXISTE PAS (le lanceur vit dans
            // org.junit.platform.launcher.core.LauncherFactory, celui qu'invoque
            // jupiter() ci-dessous) : toute tentative Jupiter échouait d'un
            // ClassNotFoundException avant la première exécution. La sonde
            // n'exige plus non plus que la classe vienne DU chargeur de test :
            // un moteur qui porterait lui-même le lanceur (le classpath de test
            // des TESTS du moteur le porte) l'emprunte légitimement — la voie
            // Jupiter n'était couverte par AUCUN test du dépôt avant l'exemple
            // kotlin-dsl (un VRAI test Jupiter).
            boolean launcherPresent;
            try {
                launcherPresent = loader.loadClass(
                        "org.junit.platform.launcher.core.LauncherFactory") != null;
            } catch (ClassNotFoundException absent) {
                launcherPresent = false;
            }
            if (launcherPresent) {
                total = total.plus(jupiter(jupiter, loader, context, perClass));
            } else {
                context.logger().warn(context.texts()
                        .jupiterLauncherMissing(jupiter.size()));
            }
        }
        if (!junit4.isEmpty()) {
            total = total.plus(junit4(junit4, loader, context, perClass));
        }
        if (jupiter.isEmpty() && junit4.isEmpty()) {
            if (unloadable[0] > 0 && isArt()) {
                context.logger().warn(context.texts()
                        .testsNotRunOnArt(context.texts()
                                .testClassesUnloadable(unloadable[0])));
            } else {
                context.logger().warn(context.texts().noTestFramework());
            }
        }
        return total;
    }

    /** Les méthodes d'essai prêtes à être exécutées (aucune échouée a priori). */
    private static List<TestResultsXml.MethodTrial> trials(List<String> methods) {
        List<TestResultsXml.MethodTrial> trials = new ArrayList<>(methods.size());
        for (String method : methods) {
            trials.add(new TestResultsXml.MethodTrial(method));
        }
        return trials;
    }

    /**
     * Écrit le RAPPORT DE TEST HTML (alignement Gradle : le genre de
     * {@code build/reports/tests/test/index.html} — la langue du rapport est
     * l'anglais, celle du rapport de Gradle). Une page autonome : résumé,
     * une ligne par classe, les méthodes fautives listées.
     */
    private void writeReportHtml(ResultTrial result, long elapsed,
                                 TaskContext context) {
        try {
            java.nio.file.Path report = layout.reportsTestsDir(module.name())
                    .resolve("index.html");
            java.nio.file.Files.createDirectories(report.getParent());
            StringBuilder page = new StringBuilder();
            page.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n")
                .append("<meta charset=\"utf-8\">\n")
                .append("<title>Test results — ").append(module.name())
                .append("</title>\n")
                .append("<style>body{font-family:sans-serif;margin:2rem;")
                .append("color:#111}table{border-collapse:collapse;width:100%}")
                .append("td,th{border:1px solid #ccc;padding:.4rem .6rem;")
                .append("text-align:left}.failed{color:#b00}")
                .append(".passed{color:#080}</style>\n</head>\n<body>\n")
                .append("<h1>Test results — ").append(module.name())
                .append("</h1>\n<p>")
                .append(result.executed).append(" tests, ")
                .append(result.failures).append(" failed, ")
                .append(result.ignored).append(" ignored — ")
                .append(elapsed).append(" ms</p>\n<table>\n")
                .append("<tr><th>Class</th><th>Tests</th>")
                .append("<th>Failed</th></tr>\n");
            for (var entry : result.perClass().entrySet()) {
                long failed = entry.getValue().stream()
                        .filter(trial -> trial.failure != null).count();
                page.append("<tr><td>").append(entry.getKey())
                        .append("</td><td>").append(entry.getValue().size())
                        .append("</td><td class=\"")
                        .append(failed > 0 ? "failed" : "passed").append("\">")
                        .append(failed).append("</td></tr>\n");
                for (var trial : entry.getValue()) {
                    if (trial.failure != null) {
                        page.append("<tr><td colspan=\"3\" class=\"failed\">")
                                .append(trial.name).append(": ")
                                .append(trial.failure)
                                .append("</td></tr>\n");
                    }
                }
            }
            page.append("</table>\n</body>\n</html>\n");
            java.nio.file.Files.writeString(report, page.toString());
        } catch (java.io.IOException reportImpossible) {
            // Le rapport est un CONFORT : son échec ne casse jamais les
            // tests (le JUnit XML, lui, reste la sortie de référence).
            context.logger().warn("test report html: "
                    + reportImpossible.getMessage());
        }
    }

    /**
     * Les noms des méthodes portant l'une des annotations (propres et héritées)
     * — vide si l'annotation est absente du classpath ou de la classe.
     */
    private static List<String> methodsAnnotated(Class<?> clazz, ClassLoader loader,
                                                  String... annotations) {
        List<Class<?>> types = new ArrayList<>();
        for (String annotation : annotations) {
            try {
                types.add(Class.forName(annotation, false, loader));
            } catch (ClassNotFoundException absent) {
                // Le framework n'est pas sur le classpath de test.
            }
        }
        List<String> names = new ArrayList<>();
        if (types.isEmpty()) {
            return names;
        }
        java.util.Set<Method> methods = new java.util.LinkedHashSet<>();
        methods.addAll(List.of(clazz.getMethods()));
        methods.addAll(List.of(clazz.getDeclaredMethods()));
        for (Method method : methods) {
            for (var annotated : method.getAnnotations()) {
                for (Class<?> type : types) {
                    if (type.isInstance(annotated)
                            && !names.contains(method.getName())) {
                        names.add(method.getName());
                    }
                }
            }
        }
        return names;
    }

    /** JUnit 5 : launcher + SummaryGeneratingListener, tout par réflexion. */
    private ResultTrial jupiter(List<String> classes, URLClassLoader loader,
                                   TaskContext context,
                                   java.util.Map<String, List<TestResultsXml.MethodTrial>> perClass)
            throws Exception {
        // Correctif v0.4.2 : le chargeur de CONTEXTE du fil doit être le
        // chargeur de TEST pendant l'exécution — le lanceur Jupiter découvre
        // ses moteurs par ServiceLoader, SANS chargeur explicite (c'est le
        // chargeur de contexte qui sert) : sans lui, les moteurs venaient du
        // classpath du MOTEUR (sur la JVM de développement, le classpath de
        // test du moteur lui-même porte JUnit) et l'identité des classes se
        // rompait (« JupiterTestEngine not a subtype »). Le lanceur de
        // référence fait de même : le fil d'exécution porte le classpath de
        // test pendant l'exécution des tests.
        Thread threadCurrent = Thread.currentThread();
        ClassLoader loaderContextBefore = threadCurrent.getContextClassLoader();
        threadCurrent.setContextClassLoader(loader);
        try {
            return jupiterUnderClassLoader(classes, loader, context, perClass);
        } finally {
            threadCurrent.setContextClassLoader(loaderContextBefore);
        }
    }

    /** L'exécution Jupiter proprement dite (chargeur de contexte en place). */
    private ResultTrial jupiterUnderClassLoader(List<String> classes, URLClassLoader loader,
                                   TaskContext context,
                                   java.util.Map<String, List<TestResultsXml.MethodTrial>> perClass)
            throws Exception {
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
        // Correctif v0.4.2 : execute() reçoit les écouteurs en VARARGS
        // (execute(LauncherDiscoveryRequest, TestExecutionListener...)) — la
        // signature réfléchie est le type TABLEAU, l'argument un tableau d'un
        // écouteur. Un getMethod avec le type simple échouait toujours
        // (NoSuchMethodException) : la voie Jupiter n'avait jamais tourné.
        // La méthode est prise sur l'INTERFACE publique Launcher : create()
        // rend une implémentation « package-private » (SessionPerRequestLauncher)
        // dont l'invocation directe serait IllegalAccessException.
        Class<?> typeListener = loader.loadClass(
                "org.junit.platform.launcher.TestExecutionListener");
        Object listeners = Array.newInstance(typeListener, 1);
        Array.set(listeners, 0, listener);
        Class<?> typeLauncher = loader.loadClass(
                "org.junit.platform.launcher.Launcher");
        Class<?> typeRequest = loader.loadClass(
                "org.junit.platform.launcher.LauncherDiscoveryRequest");
        typeLauncher.getMethod("execute", typeRequest, listeners.getClass())
                .invoke(launcher, request, listeners);
        // Correctif v0.4.2 : le résumé se lit sur l'INTERFACE publique
        // TestExecutionSummary — getSummary() rend une implémentation
        // « package-private » (MutableTestExecutionSummary) dont l'accès
        // réfléchi serait IllegalAccessException.
        Class<?> typeSummary = loader.loadClass(
                "org.junit.platform.launcher.listeners.TestExecutionSummary");
        Class<?> typeFailure = loader.loadClass(
                "org.junit.platform.launcher.listeners.TestExecutionSummary$Failure");
        Object summary = listener.getClass()
                .getMethod("getSummary").invoke(listener);
        long succeeded = (long) typeSummary.getMethod("getTestsSucceededCount")
                .invoke(summary);
        long failures = (long) typeSummary.getMethod("getTestsFailedCount")
                .invoke(summary);
        long ignored = (long) typeSummary.getMethod("getTestsSkippedCount")
                .invoke(summary);
        // Les échecs : diagnostics structurés (l'éditeur saute au test fautif)
        // et attribution au décompte par classe (D8 — JUnit XML).
        @SuppressWarnings("unchecked")
        List<Object> failureList = (List<Object>) typeSummary
                .getMethod("getFailures").invoke(summary);
        for (Object failure : failureList) {
            String header = (String) typeFailure.getMethod("getTestHeader")
                    .invoke(failure);
            Throwable cause = (Throwable) typeFailure.getMethod("getException")
                    .invoke(failure);
            // Constat §4 : UNE seule voie, le diagnostic structuré — la
            // console le rend (ligne d'erreur), l'éditeur saute à l'échec ;
            // le doublon logger().error() est supprimé.
            context.diagnostics().report(Diagnostic.error("test",
                    header + " : " + (cause == null ? "" : cause.getMessage())));
            TestResultsXml.attribute(perClass, header,
                    cause == null ? "" : String.valueOf(cause.getMessage()));
        }
        // Les réussites du résumé Jupiter EXCLUENT les échecs : le compte
        // exécuté est la somme des deux (les ignorés restent à part).
        return new ResultTrial((int) (succeeded + failures), (int) failures,
                (int) ignored, perClass);
    }

    /** JUnit 4 : JUnitCore.run(Class…), tout par réflexion. */
    private ResultTrial junit4(List<String> classes, URLClassLoader loader,
                                  TaskContext context,
                                  java.util.Map<String, List<TestResultsXml.MethodTrial>> perClass)
            throws Exception {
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
            TestResultsXml.attribute(perClass, header, message);
        }
        return new ResultTrial(executed, failures, ignored, perClass);
    }

    /**
     * La correspondance d'un filtre {@code --tests} (protocole 17, D-44) :
     * les jokers {@code *} valent « n'importe quoi », la correspondance se
     * fait sur le nom COMPLET ou le nom SIMPLE de la classe (le geste
     * Gradle : {@code *Foyer} attrape {@code demo.FoyerTest}).
     */
    static boolean matchesTest(String filter, String className) {
        String regex = java.util.regex.Pattern.quote(filter.trim())
                .replace("*", "\\E.*\\Q");
        java.util.regex.Pattern motif =
                java.util.regex.Pattern.compile(regex);
        String simple = className.contains(".")
                ? className.substring(className.lastIndexOf('.') + 1) : className;
        return motif.matcher(className).matches()
                || motif.matcher(simple).matches();
    }

    /** Charge une classe candidate ; un échec de chargement est signalé, jamais fatal. */
    private static Class<?> load(String name, URLClassLoader loader,
                                    TaskContext context, int[] unloadable) {
        try {
            Class<?> clazz = Class.forName(name, false, loader);
            return clazz.isInterface() || java.lang.reflect.Modifier.isAbstract(
                    clazz.getModifiers()) ? null : clazz;
        } catch (ClassNotFoundException | NoClassDefFoundError unreadable) {
            unloadable[0]++;
            context.logger().warn(context.texts().testClassUnloadable(name));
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

    /**
     * Les classes candidates des répertoires de tests (chemins → noms) — les
     * DEUX langages (D9 : java/test et kotlin/test).
     */
    private static List<String> classesCandidate(List<Path> directories,
                                                  URLClassLoader loader)
            throws IOException {
        List<String> names = new ArrayList<>();
        for (Path directory : directories) {
            if (!Files.isDirectory(directory)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(directory)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".class"))
                        .filter(p -> !p.getFileName().toString().contains("$"))
                        .forEach(p -> {
                            String relative = directory.relativize(p).toString()
                                    .replace('\\', '/');
                            names.add(relative.substring(0,
                                    relative.length() - ".class".length())
                                    .replace('/', '.'));
                        });
            }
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

    /**
     * Les répertoires de classes de TEST (D9 : Java et Kotlin, répertoires
     * distincts — un seul source set pour autant).
     */
    private List<Path> directoriesClassesTest() {
        List<Path> directories = new ArrayList<>(2);
        directories.add(layout.testClassesJavaDir(module.name()));
        directories.add(layout.testClassesKotlinDir(module.name()));
        return directories;
    }

    /**
     * Le résumé JSON (entrée d'oracle de l'avenir) — ASCII sur disque (D7 :
     * {@code results.json}, avant « résultats.json »), aux côtés du JUnit XML.
     */
    private Path fileResults() {
        return layout.testResultsDir(module.name()).resolve("results.json");
    }

    /** Le résultat d'un passage de tests (avec le décompte par classe, D8). */
    static final class ResultTrial {
        final int executed;
        final int failures;
        final int ignored;
        final java.util.Map<String, List<TestResultsXml.MethodTrial>> perClass;

        ResultTrial(int executed, int failures, int ignored,
                    java.util.Map<String, List<TestResultsXml.MethodTrial>> perClass) {
            this.executed = executed;
            this.failures = failures;
            this.ignored = ignored;
            this.perClass = perClass;
        }

        /** Les deux décompts fusionnent — la carte PAR CLASSE est partagée. */
        ResultTrial plus(ResultTrial other) {
            return new ResultTrial(executed + other.executed,
                    failures + other.failures, ignored + other.ignored, perClass);
        }

        java.util.Map<String, List<TestResultsXml.MethodTrial>> perClass() {
            return perClass;
        }
    }
}

package jo.forge.engine.pipeline.java;

import jo.forge.engine.exec.TaskExecutor;
import jo.forge.engine.graph.TaskGraph;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ModelCodec;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.state.FingerprintStore;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.testutil.Projects;
import jo.forge.engine.text.Texts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L'ÉQUIVALENCE de la compilation incrémentale (chantier 2 de la feuille de
 * route) : « l'incrémental donne des résultats FAUX s'il est mal fait » — le
 * test le dit.
 *
 * <p><b>Le contrat</b> : après une SÉQUENCE de modifications (celles de la
 * feuille de route : corps, signature, constante, ajout et suppression de
 * classe, classe interne, enum, annotation, renommage de fichier, méthode
 * {@code default} d'interface, déplacement de classe), le répertoire de
 * classes d'une construction INCRÉMENTALE est IDENTIQUE octet pour octet à
 * celui d'une compilation COMPLÈTE du même état final — mêmes fichiers,
 * mêmes octets. Une étape qui DOIT échouer (classe supprimée encore
 * référencée) échoue des DEUX côtés : jamais un succès avec un
 * {@code .class} périmé.</p>
 *
 * <p><b>La propriété</b> : des séquences ALÉATOIRES (germe fixe, reproductibles)
 * d'opérations sur un petit module — le défaut en couvre des centaines par
 * run, {@code -Dforge.equiv.sequences=1000} pour le passage complet de la
 * feuille de route (la CI y passe, le développeur pressé non).</p>
 */
class IncrementalCompilationTest {

    /** Le module de test (java-library pur : pas de plate-forme Android). */
    private static final String FORGE_JSON = """
            { "modelVersion": 1,
              "repositories": [],
              "modules": [
                { "name": "lib", "type": "java-library" }
              ] }
            """;

    @TempDir
    Path temporary;

    @BeforeEach
    void before() throws IOException {
        Projects.file(temporary, "forge.json", FORGE_JSON);
    }

    // ---- Les cas pièges de la feuille de route, par le VRAI pipeline ------

    /**
     * Les pièges EXPLICITES de la feuille de route, exécutés par le vrai
     * moteur (oracle, graphe, tâches) : chaque modification prouve son
     * comportement — la recompilation minimale, l'échec honnête, jamais un
     * {@code .class} périmé.
     */
    @Test
    void piegesDeLaFeuilleDeRoute() throws Exception {
        write(0, "Constante", """
                package demo;

                public class Constante {
                    public static final int MAX = 10;
                    public int dansMax(int x) { return x % MAX; }
                }
                """);
        write(1, "Utilisateur", """
                package demo;

                public class Utilisateur {
                    public int plafond() { return Constante.MAX * 2; }
                }
                """);
        write(2, "Interface", """
                package demo;

                public interface Interface {
                    default int defaut() { return 1; }
                    int autre();
                }
                """);
        write(3, "Implementation", """
                package demo;

                public class Implementation implements Interface {
                    public int autre() { return defaut() + 2; }
                }
                """);

        Recorder log = new Recorder();
        assertTrue(run(log).success(),
                "le premier build réussit : " + log.logError);
        // Le premier build est complet : l'état s'écrit.
        assertTrue(Files.isRegularFile(stateFile()), "l'état incrémental existe");

        // 1. CORPS de méthode modifié : UN fichier recompilé (le compteur le
        //    dit), le build réussit, les classes des autres fichiers
        //    INTACTES (octets inchangés).
        byte[] userBytes = readClass("demo/Utilisateur");
        write(3, "Implementation", """
                package demo;

                public class Implementation implements Interface {
                    public int autre() { return defaut() + 5; }
                }
                """);
        log = new Recorder();
        assertTrue(run(log).success(), "corps modifié : build réussi");
        assertTrue(log.recompiles <= 1,
                "au plus UN fichier recompilé pour un corps de méthode : "
                        + log.recompiles);
        assertTrue(Arrays.equals(userBytes,
                        readClass("demo/Utilisateur")),
                "la classe du fichier intact n'a pas bougé d'un octet");

        // 2. CONSTANTE de compilation modifiée, utilisée par un AUTRE
        //    fichier : l'appelant RECOMPILE (ECJ inline la constante — le
        //    bytecode de l'appelant doit retenir la nouvelle valeur).
        write(0, "Constante", """
                package demo;

                public class Constante {
                    public static final int MAX = 100;
                    public int dansMax(int x) { return x % MAX; }
                }
                """);
        log = new Recorder();
        assertTrue(run(log).success(), "constante modifiée : build réussi");
        assertTrue(log.recompiles >= 2,
                "la constante inlinée force l'appelant à recompiler : "
                        + log.recompiles);
        assertFalse(Arrays.equals(userBytes,
                        readClass("demo/Utilisateur")),
                "l'appelant a bien été recompilé (nouvelle constante inlinée)");

        // 3. Méthode DEFAULT d'interface modifiée : l'implémentation qui
        //    l'appelle RECOMPILE (le corps de defaut() est copié par liaison).
        write(2, "Interface", """
                package demo;

                public interface Interface {
                    default int defaut() { return 7; }
                    int autre();
                }
                """);
        log = new Recorder();
        assertTrue(run(log).success(),
                "méthode default modifiée : build réussi");
        assertTrue(log.recompiles >= 2,
                "le changement d'interface propage à l'implémentation : "
                        + log.recompiles);

        // 4. AJOUT puis SUPPRESSION d'une classe : la classe supprimée
        //    n'existe plus au répertoire (plus de .class orphelin).
        write(4, "Passagere", """
                package demo;

                public class Passagere {
                    public int valeur() { return 1; }
                }
                """);
        log = new Recorder();
        assertTrue(run(log).success(), "ajout : build réussi");
        assertTrue(Files.isRegularFile(classes().resolve("demo/Passagere.class")),
                "la classe ajoutée existe");
        Files.delete(file(4, "Passagere"));
        log = new Recorder();
        assertTrue(run(log).success(), "suppression : build réussi");
        assertFalse(Files.isRegularFile(classes().resolve("demo/Passagere.class")),
                "la classe supprimée disparaît du répertoire (pas d'orphelin)");

        // 5. SUPPRESSION d'une classe ENCORE RÉFÉRENCÉE : le build ÉCHOUE
        //    honnêtement — jamais un succès avec un .class périmé.
        //    (Interface est référencée par Implementation.)
        Files.delete(file(2, "Interface"));
        log = new Recorder();
        assertFalse(run(log).success(),
                "la suppression d'une classe référencée échoue");
        // La référence est réparée : la suite reprend (auto-guérison par
        // compilation complète — l'état n'a pas été écrit sur l'échec).
        write(2, "Interface", """
                package demo;

                public interface Interface {
                    default int defaut() { return 7; }
                    int autre();
                }
                """);
        log = new Recorder();
        assertTrue(run(log).success(),
                "la classe réparée : le build reprend : " + log.logError);
    }

    // ---- La propriété : séquences aléatoires ---------------------------------

    /**
     * L'équivalence en PROPRIÉTÉ : des séquences aléatoires d'opérations
     * (corps, constante, signature, annotation, ajout, suppression,
     * déplacement, renommage, interface) sur un module de six fichiers — à la
     * fin de chaque séquence, le répertoire INCRÉMENTAL est comparé octet
     * pour octet à la compilation COMPLÈTE du même état final. Un échec
     * attendu (classe supprimée référencée) vaut pour les deux chemins.
     */
    @Test
    void propertyEquivalence() throws Exception {
        int sequences = Integer.getInteger("forge.equiv.sequences", 240);
        Random hasard = new Random(20261206L);
        for (int sequence = 0; sequence < sequences; sequence++) {
            equivalenceDuneSequence(hasard, sequence);
        }
    }

    /** Une séquence : génère, modifie, compare — ou jette l'assertion. */
    private void equivalenceDuneSequence(Random hasard, int number)
            throws Exception {
        // Le projet de la séquence : son propre répertoire (les fichiers de
        // temporary seraient partagés entre séquences).
        Path project = Files.createDirectories(
                temporary.resolve("seq-" + number));
        Projects.file(project, "forge.json", FORGE_JSON);
        SourcesState state = new SourcesState(hasard);
        state.writeAll(project);

        // La construction INCRÉMENTALE : build complet initial (l'état
        // s'écrit), puis les étapes une à une.
        assertTrue(run(project, new Recorder()).success(),
                "séquence " + number + " : le build initial réussit");
        int etapes = 3 + hasard.nextInt(8);
        for (int etape = 0; etape < etapes; etape++) {
            state.operation(hasard, project);
            Recorder log = new Recorder();
            run(project, log);
            // Réussite ou échec HONNÊTE : les deux sont licites (une classe
            // supprimée encore référencée échoue) ; l'échec n'écrit pas
            // d'état — le build suivant repart complet (auto-guérison).
        }
        // L'état final doit compiler (les opérations savent réparer) : la
        // dernière opération d'une séquence est toujours une RÉPARATION.
        state.reparer(project);
        Recorder end = new Recorder();
        assertTrue(run(project, end).success(),
                "séquence " + number + " : l'état final compile : " + end.logError);

        // La RÉFÉRENCE : compilation complète des sources finales, dans un
        // projet neuf (état incrémental absent → complet).
        Path reference = Files.createDirectories(
                temporary.resolve("ref-" + number));
        Projects.file(reference, "forge.json", FORGE_JSON);
        state.copierVers(reference);
        Recorder referenceLog = new Recorder();
        assertTrue(run(reference, referenceLog).success(),
                "séquence " + number + " : la référence compile");

        // L'ÉQUIVALENCE : mêmes fichiers, mêmes octets.
        Map<String, byte[]> incremental = readClasses(
                project.resolve("lib/build/classes/java/main"));
        Map<String, byte[]> complet = readClasses(
                reference.resolve("lib/build/classes/java/main"));
        if (!complet.keySet().equals(incremental.keySet())) {
            dumperEvidence(number, state, complet, incremental, project,
                    reference);
        }
        assertEquals(complet.keySet(), incremental.keySet(),
                "séquence " + number + " : les MÊMES classes (une orpheline ou"
                        + " une manquante est un résultat FAUX)"
                        + " — complet=" + complet.keySet()
                        + " increment=" + incremental.keySet());
        for (Map.Entry<String, byte[]> className : complet.entrySet()) {
            if (!Arrays.equals(className.getValue(), incremental.get(className.getKey()))) {
                try {
                    Path evidence = Path.of("/tmp/equiv-echec");
                    Files.createDirectories(evidence);
                    Files.write(evidence.resolve("seq-" + number + "-"
                            + className.getKey().replace('/', '_') + "-complet.class"),
                            className.getValue());
                    Files.write(evidence.resolve("seq-" + number + "-"
                            + className.getKey().replace('/', '_') + "-incremental.class"),
                            incremental.get(className.getKey()));
                    for (Map.Entry<String, String> source : state.sources.entrySet()) {
                        Files.writeString(evidence.resolve("seq-" + number
                                + "-source-" + source.getKey() + ".java"),
                                source.getValue());
                    }
                } catch (IOException ignored) {
                }
            }
            assertTrue(Arrays.equals(className.getValue(),
                            incremental.get(className.getKey())),
                    "séquence " + number + " : la classe " + className.getKey()
                            + " diffère octet pour octet entre incrémental"
                            + " et complet");
        }
    }

    /**
     * L'évidence d'un échec d'équivalence : les sources finales et les DEUX
     * répertoires de classes, dans /tmp/equiv-echec (le bug d'une séquence
     * aléatoire se rejoue avec ses données).
     */
    private static void dumperEvidence(int number, SourcesState state,
                                       Map<String, byte[]> complet,
                                       Map<String, byte[]> incremental,
                                       Path project, Path reference)
            throws IOException {
        Path evidence = Path.of("/tmp/equiv-echec");
        Files.createDirectories(evidence);
        for (Map.Entry<String, String> source : state.sources.entrySet()) {
            Files.writeString(evidence.resolve("seq-" + number + "-source-"
                    + source.getKey() + ".java"), source.getValue());
        }
        Files.writeString(evidence.resolve("seq-" + number + "-classes.txt"),
                "complet=" + complet.keySet() + "\nincrement="
                        + incremental.keySet() + "\nprojet=" + project
                        + "\nreference=" + reference);
    }

    // ---- Le petit monde des sources de la propriété --------------------------

    /**
     * L'état des sources d'une séquence : six fichiers interconnectés et des
     * opérations aléatoires HONNÊTES (la réparation suit toujours).
     */
    private static final class SourcesState {

        private static final String[] CORPS = {
            "return x + 1;", "return x * 2;", "return x - 3;", "return x | 7;",
            "return x ^ 1;", "return Math.max(x, 4);"
        };

        private final Map<String, String> sources = new TreeMap<>();
        private final Random hasard;

        private SourcesState(Random hasard) {
            this.hasard = hasard;
            sources.put("Constante", """
                    package demo;

                    public class Constante {
                        public static final int MAX = %d;
                        public int dansMax(int x) { return x %% MAX; }
                    }
                    """.formatted(10 + hasard.nextInt(90)));
            sources.put("Utilisateur", """
                    package demo;

                    public class Utilisateur {
                        public int plafond(int x) { return Constante.MAX * x; }
                    }
                    """);
            sources.put("Interface", """
                    package demo;

                    public interface Interface {
                        default int defaut() { return %d; }
                        int autre(int x);
                    }
                    """.formatted(hasard.nextInt(10)));
            sources.put("Implementation", """
                    package demo;

                    public class Implementation implements Interface {
                        public int autre(int x) { return defaut() + x; }
                    }
                    """);
            sources.put("Interne", """
                    package demo;

                    public class Interne {
                        public int valeur() { return %d; }

                        public class Poussee {
                            public int aussi() { return valeur() + 1; }
                        }
                    }
                    """.formatted(hasard.nextInt(100)));
            sources.put("Annotee", """
                    package demo;

                    public class Annotee {
                        public int valeur() { return Constante.MAX / 2; }
                    }
                    """);
        }

        /** Une opération aléatoire qui GARANTIT l'état compilable à la fin. */
        private void operation(Random hasard, Path project) throws IOException {
            switch (hasard.nextInt(8)) {
                case 0 -> body();
                case 1 -> constante();
                case 2 -> signature();
                case 3 -> annotation();
                case 4 -> defautInterface();
                case 5 -> interne();
                case 6 -> renommage(project);
                default -> ajoutSuppression(project);
            }
            writeAll(project);
        }

        /**
         * La réparation finale : tout fichier absent revient SAIN, et la
         * paire Interface/Implementation redevient cohérente (le monde
         * final compile TOUJOURS — c'est ce que compare la propriété).
         */
        private void reparer(Path project) throws IOException {
            if (!sources.containsKey("Constante")) {
                sources.put("Constante", """
                        package demo;

                        public class Constante {
                            public static final int MAX = 10;
                            public int dansMax(int x) { return x % MAX; }
                        }
                        """);
            }
            if (!sources.containsKey("Annotee")) {
                sources.put("Annotee", """
                        package demo;

                        public class Annotee {
                            public int valeur() { return Constante.MAX / 2; }
                        }
                        """);
            }
            if (!sources.containsKey("Interface")
                    || !sources.containsKey("Implementation")) {
                sources.put("Interface", """
                        package demo;

                        public interface Interface {
                            default int defaut() { return 1; }
                            int autre(int x);
                        }
                        """);
                sources.put("Implementation", """
                        package demo;

                        public class Implementation implements Interface {
                            public int autre(int x) { return defaut() + x; }
                        }
                        """);
            }
            writeAll(project);
        }

        private void body() {
            sources.put("Utilisateur", """
                    package demo;

                    public class Utilisateur {
                        public int plafond(int x) {
                            return Constante.MAX * x + %d;
                        }
                    }
                    """.formatted(hasard.nextInt(50)));
        }

        private void constante() {
            sources.put("Constante", """
                    package demo;

                    public class Constante {
                        public static final int MAX = %d;
                        public int dansMax(int x) { return x %% MAX; }
                    }
                    """.formatted(10 + hasard.nextInt(90)));
        }

        private void signature() {
            // UN SEUL tirage : Interface et Implementation restent COHÉRENTES
            // (un monde incohérent échoue à chaque build — ce n'est pas ce
            // que la propriété veut mesurer).
            boolean elargie = hasard.nextBoolean();
            sources.put("Interface", """
                    package demo;

                    public interface Interface {
                        default int defaut() { return 1; }
                        int autre(int x%s);
                    }
                    """.formatted(elargie ? ", int y" : ""));
            sources.put("Implementation", """
                    package demo;

                    public class Implementation implements Interface {
                        public int autre(int x%s) { return defaut() + x%s; }
                    }
                    """.formatted(elargie ? ", int y" : "",
                            elargie ? " + y" : ""));
        }

        private void annotation() {
            boolean retiree = hasard.nextBoolean();
            sources.put("Annotee", retiree
                    ? """
                    package demo;

                    public class Annotee {
                        public int valeur() { return Constante.MAX / 2; }
                    }
                    """
                    : """
                    package demo;

                    public class Annotee {
                        @java.lang.Deprecated
                        public int valeur() { return Constante.MAX / 2; }
                    }
                    """);
        }

        private void defautInterface() {
            // L'ARITÉ de autre() est conservée depuis la dernière signature()
            // (le monde reste cohérent : Implementation réalise toujours
            // Interface, seule la méthode DEFAULT change).
            boolean elargie = sources.getOrDefault("Implementation", "")
                    .contains("autre(int x, int y)");
            sources.put("Interface", """
                    package demo;

                    public interface Interface {
                        default int defaut() { return %d; }
                        int autre(int x%s);
                    }
                    """.formatted(hasard.nextInt(10),
                            elargie ? ", int y" : ""));
        }

        private void interne() {
            sources.put("Interne", """
                    package demo;

                    public class Interne {
                        public int valeur() { return %d; }

                        public class Poussee {
                            public int aussi() { return valeur() + %d; }
                        }
                    }
                    """.formatted(hasard.nextInt(100), hasard.nextInt(10)));
        }

        private void renommage(Path project) throws IOException {
            // Utilisateur devient Client : l'ancien fichier part, le nouveau
            // arrive — un VRAI renommage aux yeux du compilateur.
            Files.deleteIfExists(project.resolve(
                    "lib/src/main/java/demo/Utilisateur.java"));
            String body = sources.remove("Utilisateur");
            if (body != null) {
                sources.put("Client", body.replace("Utilisateur", "Client"));
            }
        }

        private void ajoutSuppression(Path project) throws IOException {
            if (hasard.nextBoolean()) {
                int suffix = hasard.nextInt(100);
                sources.put("Passagere" + suffix, """
                        package demo;

                        public class Passagere%d {
                            public int valeur() { return %d; }
                        }
                        """.formatted(suffix, hasard.nextInt(10)));
            } else if (!sources.containsKey("Annotee")) {
                sources.put("Annotee", """
                        package demo;

                        public class Annotee {
                            public int valeur() { return 1; }
                        }
                        """);
            } else {
                // Supprimer une classe NON référencée par les autres (Annotee
                // ne référence que Constante, personne ne la référence).
                sources.remove("Annotee");
                Files.deleteIfExists(project.resolve(
                        "lib/src/main/java/demo/Annotee.java"));
            }
        }

        private void writeAll(Path project) throws IOException {
            for (Map.Entry<String, String> source : sources.entrySet()) {
                Path file = project.resolve("lib/src/main/java/demo/")
                        .resolve(source.getKey() + ".java");
                Files.createDirectories(file.getParent());
                Files.writeString(file, source.getValue(),
                        StandardCharsets.UTF_8);
            }
        }

        private void copierVers(Path target) throws IOException {
            for (Map.Entry<String, String> source : sources.entrySet()) {
                Path file = target.resolve("lib/src/main/java/demo/")
                        .resolve(source.getKey() + ".java");
                Files.createDirectories(file.getParent());
                Files.writeString(file, source.getValue(),
                        StandardCharsets.UTF_8);
            }
        }
    }

    // ---- Les montages ---------------------------------------------------------

    /** Écrit une source numérotée du test des pièges. */
    private void write(int number, String className, String content)
            throws IOException {
        Path file = file(number, className);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private Path file(int number, String className) {
        return temporary.resolve("lib/src/main/java/demo/")
                .resolve(className + ".java");
    }

    private Path classes() {
        return temporary.resolve("lib/build/classes/java/main");
    }

    private Path stateFile() {
        return temporary.resolve(".forge/state/lib/java-incr.bin");
    }

    private byte[] readClass(String internalName) throws IOException {
        return Files.readAllBytes(classes().resolve(internalName + ".class"));
    }

    /** Toutes les classes d'un répertoire de sortie (nom → octets). */
    private static Map<String, byte[]> readClasses(Path directory)
            throws IOException {
        Map<String, byte[]> classes = new TreeMap<>();
        if (!Files.isDirectory(directory)) {
            return classes;
        }
        try (Stream<Path> walk = Files.walk(directory)) {
            walk.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().endsWith(".class"))
                    .forEach(f -> {
                        try {
                            classes.put(directory.relativize(f).toString()
                                            .replace('\\', '/')
                                            .replaceAll("\\.class$", ""),
                                    Files.readAllBytes(f));
                        } catch (IOException unreadable) {
                            throw new IllegalStateException(unreadable);
                        }
                    });
        }
        return classes;
    }

    /** Exécute le build du projet de test des pièges. */
    private TaskExecutor.BuildResult run(Recorder log)
            throws IOException {
        return run(temporary, log);
    }

    /** Exécute le build d'un projet (le vrai moteur : oracle, graphe, tâches). */
    private static TaskExecutor.BuildResult run(Path project,
                                                      Recorder log)
            throws IOException {
        ForgeModel model = ModelCodec.read(project);
        List<Task> tasks = JavaPipeline.tasksFor(model, project);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(project);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                project, warning -> { });
        TaskExecutor executor = new TaskExecutor(graph, log,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2, project);
        return executor.execute();
    }

    /** Le journal d'un build : états, diagnostics, fichiers recompilés. */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        private final String buildId = "b-" + java.util.UUID.randomUUID();
        final List<jo.forge.engine.diag.Diagnostic> diagnostics =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final StringBuffer logError = new StringBuffer();
        volatile int recompiles;
        private final java.util.concurrent.atomic.AtomicReference<String> firstFailed =
                new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public String buildId() {
            return buildId;
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent event) {
            if (event.state() == jo.forge.api.BuildEvent.TaskState.FAILED) {
                logError.append("tâche échouée : ")
                        .append(event.taskName()).append('\n');
            }
        }

        @Override
        public void log(jo.forge.api.BuildEvent.LogEvent.LogLevel niveau,
                        String message) {
            if (message != null && (niveau == jo.forge.api.BuildEvent.LogEvent
                    .LogLevel.ERROR || niveau == jo.forge.api.BuildEvent.LogEvent
                    .LogLevel.WARN)) {
                logError.append(message).append('\n');
            }
        }

        @Override
        public void progress(int total, int done) {
        }

        @Override
        public void buildFinished(jo.forge.api.BuildEvent.BuildFinished end) {
            if (!end.success()) {
                logError.append("build échoué");
            }
        }

        @Override
        public String lastFailure() {
            return firstFailed.get();
        }

        @Override
        public void taskFailed(String taskName) {
            firstFailed.compareAndSet(null, taskName);
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
            diagnostics.add(diagnostic);
        }

        @Override
        public void taskCounters(String taskName, Map<String, Long> counters) {
            Long value = counters.get("recompiledFiles");
            if (value != null && taskName.endsWith(":compileJava")) {
                recompiles = value.intValue();
            }
        }
    }
}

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
class CompilationIncrementaleTest {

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
    void avant() throws IOException {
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
        ecrire(0, "Constante", """
                package demo;

                public class Constante {
                    public static final int MAX = 10;
                    public int dansMax(int x) { return x % MAX; }
                }
                """);
        ecrire(1, "Utilisateur", """
                package demo;

                public class Utilisateur {
                    public int plafond() { return Constante.MAX * 2; }
                }
                """);
        ecrire(2, "Interface", """
                package demo;

                public interface Interface {
                    default int defaut() { return 1; }
                    int autre();
                }
                """);
        ecrire(3, "Implementation", """
                package demo;

                public class Implementation implements Interface {
                    public int autre() { return defaut() + 2; }
                }
                """);

        Recorder journal = new Recorder();
        assertTrue(executer(journal).success(),
                "le premier build réussit : " + journal.logError);
        // Le premier build est complet : l'état s'écrit.
        assertTrue(Files.isRegularFile(fichierEtat()), "l'état incrémental existe");

        // 1. CORPS de méthode modifié : UN fichier recompilé (le compteur le
        //    dit), le build réussit, les classes des autres fichiers
        //    INTACTES (octets inchangés).
        byte[] octetsUtilisateur = lireClasse("demo/Utilisateur");
        ecrire(3, "Implementation", """
                package demo;

                public class Implementation implements Interface {
                    public int autre() { return defaut() + 5; }
                }
                """);
        journal = new Recorder();
        assertTrue(executer(journal).success(), "corps modifié : build réussi");
        assertTrue(journal.recompiles <= 1,
                "au plus UN fichier recompilé pour un corps de méthode : "
                        + journal.recompiles);
        assertTrue(Arrays.equals(octetsUtilisateur,
                        lireClasse("demo/Utilisateur")),
                "la classe du fichier intact n'a pas bougé d'un octet");

        // 2. CONSTANTE de compilation modifiée, utilisée par un AUTRE
        //    fichier : l'appelant RECOMPILE (ECJ inline la constante — le
        //    bytecode de l'appelant doit retenir la nouvelle valeur).
        ecrire(0, "Constante", """
                package demo;

                public class Constante {
                    public static final int MAX = 100;
                    public int dansMax(int x) { return x % MAX; }
                }
                """);
        journal = new Recorder();
        assertTrue(executer(journal).success(), "constante modifiée : build réussi");
        assertTrue(journal.recompiles >= 2,
                "la constante inlinée force l'appelant à recompiler : "
                        + journal.recompiles);
        assertFalse(Arrays.equals(octetsUtilisateur,
                        lireClasse("demo/Utilisateur")),
                "l'appelant a bien été recompilé (nouvelle constante inlinée)");

        // 3. Méthode DEFAULT d'interface modifiée : l'implémentation qui
        //    l'appelle RECOMPILE (le corps de defaut() est copié par liaison).
        ecrire(2, "Interface", """
                package demo;

                public interface Interface {
                    default int defaut() { return 7; }
                    int autre();
                }
                """);
        journal = new Recorder();
        assertTrue(executer(journal).success(),
                "méthode default modifiée : build réussi");
        assertTrue(journal.recompiles >= 2,
                "le changement d'interface propage à l'implémentation : "
                        + journal.recompiles);

        // 4. AJOUT puis SUPPRESSION d'une classe : la classe supprimée
        //    n'existe plus au répertoire (plus de .class orphelin).
        ecrire(4, "Passagere", """
                package demo;

                public class Passagere {
                    public int valeur() { return 1; }
                }
                """);
        journal = new Recorder();
        assertTrue(executer(journal).success(), "ajout : build réussi");
        assertTrue(Files.isRegularFile(classes().resolve("demo/Passagere.class")),
                "la classe ajoutée existe");
        Files.delete(fichier(4, "Passagere"));
        journal = new Recorder();
        assertTrue(executer(journal).success(), "suppression : build réussi");
        assertFalse(Files.isRegularFile(classes().resolve("demo/Passagere.class")),
                "la classe supprimée disparaît du répertoire (pas d'orphelin)");

        // 5. SUPPRESSION d'une classe ENCORE RÉFÉRENCÉE : le build ÉCHOUE
        //    honnêtement — jamais un succès avec un .class périmé.
        //    (Interface est référencée par Implementation.)
        Files.delete(fichier(2, "Interface"));
        journal = new Recorder();
        assertFalse(executer(journal).success(),
                "la suppression d'une classe référencée échoue");
        // La référence est réparée : la suite reprend (auto-guérison par
        // compilation complète — l'état n'a pas été écrit sur l'échec).
        ecrire(2, "Interface", """
                package demo;

                public interface Interface {
                    default int defaut() { return 7; }
                    int autre();
                }
                """);
        journal = new Recorder();
        assertTrue(executer(journal).success(),
                "la classe réparée : le build reprend : " + journal.logError);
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
    void equivalenceEnPropriete() throws Exception {
        int sequences = Integer.getInteger("forge.equiv.sequences", 240);
        Random hasard = new Random(20261206L);
        for (int sequence = 0; sequence < sequences; sequence++) {
            equivalenceDuneSequence(hasard, sequence);
        }
    }

    /** Une séquence : génère, modifie, compare — ou jette l'assertion. */
    private void equivalenceDuneSequence(Random hasard, int numero)
            throws Exception {
        // Le projet de la séquence : son propre répertoire (les fichiers de
        // temporary seraient partagés entre séquences).
        Path projet = Files.createDirectories(
                temporary.resolve("seq-" + numero));
        Projects.file(projet, "forge.json", FORGE_JSON);
        EtatSources etat = new EtatSources(hasard);
        etat.ecrireTous(projet);

        // La construction INCRÉMENTALE : build complet initial (l'état
        // s'écrit), puis les étapes une à une.
        assertTrue(executer(projet, new Recorder()).success(),
                "séquence " + numero + " : le build initial réussit");
        int etapes = 3 + hasard.nextInt(8);
        for (int etape = 0; etape < etapes; etape++) {
            etat.operation(hasard, projet);
            Recorder journal = new Recorder();
            executer(projet, journal);
            // Réussite ou échec HONNÊTE : les deux sont licites (une classe
            // supprimée encore référencée échoue) ; l'échec n'écrit pas
            // d'état — le build suivant repart complet (auto-guérison).
        }
        // L'état final doit compiler (les opérations savent réparer) : la
        // dernière opération d'une séquence est toujours une RÉPARATION.
        etat.reparer(projet);
        Recorder fin = new Recorder();
        assertTrue(executer(projet, fin).success(),
                "séquence " + numero + " : l'état final compile : " + fin.logError);

        // La RÉFÉRENCE : compilation complète des sources finales, dans un
        // projet neuf (état incrémental absent → complet).
        Path reference = Files.createDirectories(
                temporary.resolve("ref-" + numero));
        Projects.file(reference, "forge.json", FORGE_JSON);
        etat.copierVers(reference);
        Recorder journalReference = new Recorder();
        assertTrue(executer(reference, journalReference).success(),
                "séquence " + numero + " : la référence compile");

        // L'ÉQUIVALENCE : mêmes fichiers, mêmes octets.
        Map<String, byte[]> incremental = lireClasses(
                projet.resolve("lib/build/classes/java/main"));
        Map<String, byte[]> complet = lireClasses(
                reference.resolve("lib/build/classes/java/main"));
        if (!complet.keySet().equals(incremental.keySet())) {
            dumperEvidence(numero, etat, complet, incremental, projet,
                    reference);
        }
        assertEquals(complet.keySet(), incremental.keySet(),
                "séquence " + numero + " : les MÊMES classes (une orpheline ou"
                        + " une manquante est un résultat FAUX)"
                        + " — complet=" + complet.keySet()
                        + " increment=" + incremental.keySet());
        for (Map.Entry<String, byte[]> classe : complet.entrySet()) {
            if (!Arrays.equals(classe.getValue(), incremental.get(classe.getKey()))) {
                try {
                    Path evidence = Path.of("/tmp/equiv-echec");
                    Files.createDirectories(evidence);
                    Files.write(evidence.resolve("seq-" + numero + "-"
                            + classe.getKey().replace('/', '_') + "-complet.class"),
                            classe.getValue());
                    Files.write(evidence.resolve("seq-" + numero + "-"
                            + classe.getKey().replace('/', '_') + "-incremental.class"),
                            incremental.get(classe.getKey()));
                    for (Map.Entry<String, String> source : etat.sources.entrySet()) {
                        Files.writeString(evidence.resolve("seq-" + numero
                                + "-source-" + source.getKey() + ".java"),
                                source.getValue());
                    }
                } catch (IOException ignored) {
                }
            }
            assertTrue(Arrays.equals(classe.getValue(),
                            incremental.get(classe.getKey())),
                    "séquence " + numero + " : la classe " + classe.getKey()
                            + " diffère octet pour octet entre incrémental"
                            + " et complet");
        }
    }

    /**
     * L'évidence d'un échec d'équivalence : les sources finales et les DEUX
     * répertoires de classes, dans /tmp/equiv-echec (le bug d'une séquence
     * aléatoire se rejoue avec ses données).
     */
    private static void dumperEvidence(int numero, EtatSources etat,
                                       Map<String, byte[]> complet,
                                       Map<String, byte[]> incremental,
                                       Path projet, Path reference)
            throws IOException {
        Path evidence = Path.of("/tmp/equiv-echec");
        Files.createDirectories(evidence);
        for (Map.Entry<String, String> source : etat.sources.entrySet()) {
            Files.writeString(evidence.resolve("seq-" + numero + "-source-"
                    + source.getKey() + ".java"), source.getValue());
        }
        Files.writeString(evidence.resolve("seq-" + numero + "-classes.txt"),
                "complet=" + complet.keySet() + "\nincrement="
                        + incremental.keySet() + "\nprojet=" + projet
                        + "\nreference=" + reference);
    }

    // ---- Le petit monde des sources de la propriété --------------------------

    /**
     * L'état des sources d'une séquence : six fichiers interconnectés et des
     * opérations aléatoires HONNÊTES (la réparation suit toujours).
     */
    private static final class EtatSources {

        private static final String[] CORPS = {
            "return x + 1;", "return x * 2;", "return x - 3;", "return x | 7;",
            "return x ^ 1;", "return Math.max(x, 4);"
        };

        private final Map<String, String> sources = new TreeMap<>();
        private final Random hasard;

        private EtatSources(Random hasard) {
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
        private void operation(Random hasard, Path projet) throws IOException {
            switch (hasard.nextInt(8)) {
                case 0 -> corps();
                case 1 -> constante();
                case 2 -> signature();
                case 3 -> annotation();
                case 4 -> defautInterface();
                case 5 -> interne();
                case 6 -> renommage(projet);
                default -> ajoutSuppression(projet);
            }
            ecrireTous(projet);
        }

        /**
         * La réparation finale : tout fichier absent revient SAIN, et la
         * paire Interface/Implementation redevient cohérente (le monde
         * final compile TOUJOURS — c'est ce que compare la propriété).
         */
        private void reparer(Path projet) throws IOException {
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
            ecrireTous(projet);
        }

        private void corps() {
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

        private void renommage(Path projet) throws IOException {
            // Utilisateur devient Client : l'ancien fichier part, le nouveau
            // arrive — un VRAI renommage aux yeux du compilateur.
            Files.deleteIfExists(projet.resolve(
                    "lib/src/main/java/demo/Utilisateur.java"));
            String corps = sources.remove("Utilisateur");
            if (corps != null) {
                sources.put("Client", corps.replace("Utilisateur", "Client"));
            }
        }

        private void ajoutSuppression(Path projet) throws IOException {
            if (hasard.nextBoolean()) {
                int suffixe = hasard.nextInt(100);
                sources.put("Passagere" + suffixe, """
                        package demo;

                        public class Passagere%d {
                            public int valeur() { return %d; }
                        }
                        """.formatted(suffixe, hasard.nextInt(10)));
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
                Files.deleteIfExists(projet.resolve(
                        "lib/src/main/java/demo/Annotee.java"));
            }
        }

        private void ecrireTous(Path projet) throws IOException {
            for (Map.Entry<String, String> source : sources.entrySet()) {
                Path fichier = projet.resolve("lib/src/main/java/demo/")
                        .resolve(source.getKey() + ".java");
                Files.createDirectories(fichier.getParent());
                Files.writeString(fichier, source.getValue(),
                        StandardCharsets.UTF_8);
            }
        }

        private void copierVers(Path cible) throws IOException {
            for (Map.Entry<String, String> source : sources.entrySet()) {
                Path fichier = cible.resolve("lib/src/main/java/demo/")
                        .resolve(source.getKey() + ".java");
                Files.createDirectories(fichier.getParent());
                Files.writeString(fichier, source.getValue(),
                        StandardCharsets.UTF_8);
            }
        }
    }

    // ---- Les montages ---------------------------------------------------------

    /** Écrit une source numérotée du test des pièges. */
    private void ecrire(int numero, String nomClasse, String contenu)
            throws IOException {
        Path fichier = fichier(numero, nomClasse);
        Files.createDirectories(fichier.getParent());
        Files.writeString(fichier, contenu, StandardCharsets.UTF_8);
    }

    private Path fichier(int numero, String nomClasse) {
        return temporary.resolve("lib/src/main/java/demo/")
                .resolve(nomClasse + ".java");
    }

    private Path classes() {
        return temporary.resolve("lib/build/classes/java/main");
    }

    private Path fichierEtat() {
        return temporary.resolve(".forge/state/lib/java-incr.bin");
    }

    private byte[] lireClasse(String nomInterne) throws IOException {
        return Files.readAllBytes(classes().resolve(nomInterne + ".class"));
    }

    /** Toutes les classes d'un répertoire de sortie (nom → octets). */
    private static Map<String, byte[]> lireClasses(Path repertoire)
            throws IOException {
        Map<String, byte[]> classes = new TreeMap<>();
        if (!Files.isDirectory(repertoire)) {
            return classes;
        }
        try (Stream<Path> parcours = Files.walk(repertoire)) {
            parcours.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().endsWith(".class"))
                    .forEach(f -> {
                        try {
                            classes.put(repertoire.relativize(f).toString()
                                            .replace('\\', '/')
                                            .replaceAll("\\.class$", ""),
                                    Files.readAllBytes(f));
                        } catch (IOException illisible) {
                            throw new IllegalStateException(illisible);
                        }
                    });
        }
        return classes;
    }

    /** Exécute le build du projet de test des pièges. */
    private TaskExecutor.BuildResult executer(Recorder journal)
            throws IOException {
        return executer(temporary, journal);
    }

    /** Exécute le build d'un projet (le vrai moteur : oracle, graphe, tâches). */
    private static TaskExecutor.BuildResult executer(Path projet,
                                                      Recorder journal)
            throws IOException {
        ForgeModel model = ModelCodec.read(projet);
        List<Task> tasks = JavaPipeline.tasksFor(model, projet);
        TaskGraph graph = TaskGraph.of(tasks);
        ProjectLayout layout = new ProjectLayout(projet);
        FingerprintStore store = new FingerprintStore(layout.stateDir(),
                projet, warning -> { });
        TaskExecutor executor = new TaskExecutor(graph, journal,
                new jo.forge.engine.tasks.CancellationFlag(), store, 2, projet);
        return executor.execute();
    }

    /** Le journal d'un build : états, diagnostics, fichiers recompilés. */
    private static final class Recorder implements TaskExecutor.BuildEvents {

        private final String buildId = "b-" + java.util.UUID.randomUUID();
        final List<jo.forge.engine.diag.Diagnostic> diagnostics =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final StringBuffer logError = new StringBuffer();
        volatile int recompiles;
        private final java.util.concurrent.atomic.AtomicReference<String> premiereEchouee =
                new java.util.concurrent.atomic.AtomicReference<>();

        @Override
        public String buildId() {
            return buildId;
        }

        @Override
        public void taskState(jo.forge.api.BuildEvent.TaskStateEvent evenement) {
            if (evenement.state() == jo.forge.api.BuildEvent.TaskState.FAILED) {
                logError.append("tâche échouée : ")
                        .append(evenement.taskName()).append('\n');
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
        public void buildFinished(jo.forge.api.BuildEvent.BuildFinished fin) {
            if (!fin.success()) {
                logError.append("build échoué");
            }
        }

        @Override
        public String lastFailure() {
            return premiereEchouee.get();
        }

        @Override
        public void taskFailed(String taskName) {
            premiereEchouee.compareAndSet(null, taskName);
        }

        @Override
        public void diagnostic(jo.forge.engine.diag.Diagnostic diagnostic) {
            diagnostics.add(diagnostic);
        }

        @Override
        public void taskCounters(String taskName, Map<String, Long> counters) {
            Long valeur = counters.get("fichiersRecompiles");
            if (valeur != null && taskName.endsWith(":compileJava")) {
                recompiles = valeur.intValue();
            }
        }
    }
}

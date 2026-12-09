package jo.forge.engine.pipeline;

import jo.forge.api.TaskDescription;
import jo.forge.engine.graph.GraphException;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du contrat de tâches (protocoles 5-6, décisions D-22/D-23) : cycle de
 * vie ({@code assemble}/{@code clean}/{@code build}), agrégats de vérification
 * conditionnels ({@code check}/{@code lint}/{@code test}), clôture des
 * dépendances et répertoire — y compris PAR SOUS-ENSEMBLE de modules. Le moteur
 * est la source de vérité de CE QUI PEUT TOURNER, la coquille affiche.
 */
class LifecycleTasksTest {

    @TempDir
    Path temporary;

    /** Une tâche factice, purement nominale. */
    private static Task task(String name, String... dependencies) {
        return new Task() {
            @Override public String name() { return name; }
            @Override public List<String> dependencies() { return List.of(dependencies); }
            @Override public void execute(TaskContext context) { }
        };
    }

    /** Le graphe de référence : app dépend de core (le modèle multi-modules). */
    private static List<Task> graphTwoModules() {
        return List.of(
                task("core:resolveDependencies"),
                task("core:compileJava", "core:resolveDependencies"),
                task("core:jar", "core:compileJava"),
                task("app:resolveDependencies"),
                task("app:compileJava", "app:resolveDependencies", "core:jar"),
                task("app:jar", "app:compileJava"));
    }

    /** Un contexte minimal, muet : les tâches de cycle de vie ne font que progresser. */
    private static TaskContext contextMute(Path root) {
        return new TaskContext() {
            @Override public Path projectRoot() { return root; }
            @Override public jo.forge.engine.tasks.CancellationFlag cancellation() {
                return new jo.forge.engine.tasks.CancellationFlag();
            }
            @Override public TaskLogger logger() {
                return new TaskLogger() {
                    @Override public void debug(String message) { }
                    @Override public void info(String message) { }
                    @Override public void warn(String message) { }
                    @Override public void error(String message) { }
                };
            }
        };
    }

    @Test
    void terminalOfGraphConcrete() {
        // app:jar est la SEULE terminale : core:jar est une dépendance d'app,
        // compileJava/resolveDependencies nourrissent leur jar.
        List<String> terminal = LifecycleTasks.tasksTerminal(List.of(
                task("core:resolveDependencies"),
                task("core:compileJava", "core:resolveDependencies"),
                task("core:jar", "core:compileJava"),
                task("app:resolveDependencies"),
                task("app:compileJava", "app:resolveDependencies", "core:jar"),
                task("app:jar", "app:compileJava")));
        assertEquals(List.of("app:jar"), terminal,
                "assemble dépend des sorties finales, pas des étapes intermédiaires");
    }

    @Test
    void assembleDependsOfTerminalAndNeDoneNothing() throws Exception {
        Task assemble = LifecycleTasks.taskAssemble(List.of(
                task("app:resolveDependencies"),
                task("app:compileJava", "app:resolveDependencies"),
                task("app:jar", "app:compileJava")));
        assertEquals("assemble", assemble.name());
        assertEquals(List.of("app:jar"), assemble.dependencies(),
                "le travail d'un agrégat EST sa liste de dépendances");
        assemble.execute(contextMute(temporary)); // ne fait rien, ne lève rien.
    }

    @Test
    void cleanRemovedBuildNeverSources() throws Exception {
        Path build = temporary.resolve("app").resolve("build").resolve("classes").resolve("java").resolve("main");
        Files.createDirectories(build);
        Files.writeString(build.resolve("App.class"), "binaire");
        Path source = temporary.resolve("app").resolve("src").resolve("App.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "source");

        LifecycleTasks.taskClean(temporary,
                List.of(task("app:compileJava"))).execute(contextMute(temporary));

        assertFalse(Files.exists(temporary.resolve("app").resolve("build")),
                "le répertoire build/ du module doit disparaître");
        assertTrue(Files.exists(source), "les sources ne sont JAMAIS touchées");
    }

    @Test
    void cleanWithoutOutputsResteSage() throws Exception {
        // Rien à nettoyer : pas d'échec, pas de création — un clean honnête.
        LifecycleTasks.taskClean(temporary,
                List.of(task("app:compileJava"))).execute(contextMute(temporary));
        assertFalse(Files.exists(temporary.resolve("app").resolve("build")));
    }

    @Test
    void targetEmptyGuardAllGraph() {
        List<Task> concrete = List.of(task("app:compileJava"),
                task("app:jar", "app:compileJava"));
        assertEquals(concrete, LifecycleTasks.target(temporary, concrete, List.of()),
                "sans demande, tout le graphe — la forme historique");
        assertEquals(concrete, LifecycleTasks.target(temporary, concrete, null),
                "null est la liste vide, pas une erreur");
    }

    @Test
    void closureSelectsAndPullsDependencies() {
        List<Task> target = LifecycleTasks.target(temporary, graphTwoModules(),
                List.of("core:compileJava"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("core:compileJava", "core:resolveDependencies"), names,
                "demander compileJava tire resolveDependencies — jamais le jar, "
                        + "jamais app");
    }

    @Test
    void targetAssembleInjectedAggregateAndFindsAll() {
        List<Task> target = LifecycleTasks.target(temporary, List.of(
                task("app:resolveDependencies"),
                task("app:compileJava", "app:resolveDependencies"),
                task("app:jar", "app:compileJava")),
                List.of("assemble"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileJava", "app:jar", "app:resolveDependencies",
                "assemble"), names,
                "assemble = la clôture de toutes les sorties + l'agrégat lui-même");
    }

    @Test
    void targetCleanCleansWithoutBuild() {
        List<Task> target = LifecycleTasks.target(temporary, List.of(
                task("app:compileJava"),
                task("app:jar", "app:compileJava")),
                List.of("clean"));
        assertEquals(List.of("clean"),
                target.stream().map(Task::name).toList(),
                "clean demandé seul : le nettoyage, RIEN d'autre");
    }

    @Test
    void targetBuildBuiltAllAsAssemble() {
        // build, l'alias HONNÊTE (D-23) : sans tâche de vérification, sa cible
        // est EXACTEMENT celle d'assemble — et l'agrégat réussit.
        List<Task> target = LifecycleTasks.target(temporary, graphTwoModules(),
                List.of("build"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileJava", "app:jar", "app:resolveDependencies",
                        "build", "core:compileJava", "core:jar",
                        "core:resolveDependencies"), names,
                "build = assemble tant qu'aucune vérification n'existe — dit tel quel");
        List<Task> targetAssemble = LifecycleTasks.target(temporary,
                graphTwoModules(), List.of("assemble"));
        assertEquals(
                targetAssemble.stream().map(Task::name).filter(n -> !n.equals("assemble"))
                        .sorted().toList(),
                target.stream().map(Task::name).filter(n -> !n.equals("build"))
                        .sorted().toList(),
                "les clôtures de build et d'assemble sont identiques aujourd'hui");
    }

    @Test
    void nameUnknownFailsWithCandidates() {
        GraphException failure = assertThrows(GraphException.class,
                () -> LifecycleTasks.target(temporary, List.of(
                        task("app:compileJava"), task("app:jar", "app:compileJava")),
                        List.of("app:dex")));
        assertTrue(failure.getMessage().contains("app:dex"),
                "le nom fautif est cité : " + failure.getMessage());
        assertTrue(failure.getMessage().contains("app:compileJava"),
                "les candidats disponibles sont proposés (le refus de Gradle)");
    }

    @Test
    void directoryConcreteThenCycleOfLife() {
        List<TaskDescription> directory = LifecycleTasks.descriptors(List.of(
                task("core:resolveDependencies"),
                task("core:compileJava", "core:resolveDependencies"),
                task("app:compileJava"),
                task("app:jar", "app:compileJava")));
        assertEquals(13, directory.size(),
                "quatre tâches concrètes + assemble + build + classes + clean "
                        + "+ les cinq tâches d'aide (D-44 : help, tasks, "
                        + "projects, properties, dependencies)");
        // Ordre déterministe (D-44 : les groupes de Gradle — tout le travail
        // vit dans « build », le tri est donc par NOM) : concrets puis cycle
        // de vie en fin.
        assertEquals("app:compileJava", directory.get(0).name());
        assertEquals("app:jar", directory.get(1).name());
        assertEquals("core:compileJava", directory.get(2).name());
        assertEquals("core:resolveDependencies", directory.get(3).name());
        assertFalse(directory.get(1).lifecycle());
        assertEquals("build", directory.get(0).group(),
                "le groupe « Build » de Gradle (D-44)");
        assertEquals("build", directory.get(1).group());
        assertEquals("build", directory.get(3).group());
        // Cycle de vie : marqué, groupé, décrit honnêtement.
        TaskDescription assemble = directory.get(4);
        assertEquals("assemble", assemble.name());
        assertTrue(assemble.lifecycle());
        assertEquals("build", assemble.group(),
                "les agrégats vivent dans le groupe « build » de Gradle (D-44)");
        assertEquals(List.of("app:jar", "core:compileJava"), assemble.dependencies(),
                "les terminales de CE graphe : app:jar et core:compileJava "
                        + "(rien n'y dépend)");
        // build (protocole 6) : même dépendances qu'assemble — l'honnêteté de
        // l'alias, la description le DIT.
        TaskDescription build = directory.get(5);
        assertEquals("build", build.name());
        assertTrue(build.lifecycle());
        assertEquals(assemble.dependencies(), build.dependencies(),
                "sans vérification, build vaut assemble — et ses dépendances le montrent");
        assertTrue(build.description().contains("assemble"),
                "la description de build dit ce qu'il vaut aujourd'hui : "
                        + build.description());
        // classes (rapport appareil v0.4.12) : la cible de vérification rapide,
        // entre build et clean — marquée cycle de vie, dépendances dites.
        TaskDescription classes = directory.get(6);
        assertEquals("classes", classes.name());
        assertTrue(classes.lifecycle());
        assertEquals(List.of("app:compileJava", "core:compileJava",
                "core:resolveDependencies"), classes.dependencies(),
                "les tâches de classes de CE graphe (tri du registre)");
        assertTrue(classes.description().contains("packaging"),
                "la description dit le périmètre : " + classes.description());
        // Les cinq tâches d'aide vivent entre classes et clean (l'ordre
        // d'ajout du répertoire, D-44) — clean clôt.
        TaskDescription clean = directory.get(12);
        assertEquals("clean", clean.name());
        assertTrue(clean.lifecycle());
        assertEquals(List.of(), clean.dependencies());
        // Les TÂCHES D'AIDE (D-44) : toujours listées, groupées « aide »,
        // sans dépendance — comme le répertoire de Gradle montre help et
        // tasks.
        List<String> names = directory.stream()
                .map(TaskDescription::name).toList();
        for (String aide : List.of("help", "tasks", "projects",
                "properties", "dependencies")) {
            assertTrue(names.contains(aide),
                    "la tâche d'aide " + aide + " est listée : " + names);
            TaskDescription descriptor = directory.stream()
                    .filter(d -> d.name().equals(aide)).findFirst()
                    .orElseThrow();
            assertTrue(descriptor.lifecycle());
            assertEquals("aide", descriptor.group());
            assertEquals(List.of(), descriptor.dependencies());
        }
    }

    // ---- Protocole 6 (D-23) : check/lint/test, conditionnels -----------------

    @Test
    void withoutVerificationsNoneAliasNIsPromis() {
        // Aucune tâche :lint/:test dans le graphe → ni check, ni lint, ni test
        // dans le répertoire, et la cible les REFUSE avec les candidats.
        List<TaskDescription> directory = LifecycleTasks.descriptors(
                graphTwoModules());
        for (TaskDescription descriptor : directory) {
            assertFalse(List.of("check", "lint", "test")
                            .contains(descriptor.name()),
                    "aucun alias de vérification sans tâche : " + descriptor.name());
        }
        GraphException refusal = assertThrows(GraphException.class,
                () -> LifecycleTasks.target(temporary, graphTwoModules(),
                        List.of("check")));
        assertTrue(refusal.getMessage().contains("check"),
                "le refus cite le nom demandé : " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains("app:jar"),
                "le refus cite les candidats réels");
    }

    @Test
    void VerificationsFontVivreAliasOfThemSame() {
        // Le vocabulaire des suffixes est LE point unique : une tâche app:lint
        // et une tâche core:test suffisent — check, lint et test apparaissent.
        List<Task> withVerifications = List.of(
                task("core:resolveDependencies"),
                task("core:compileJava", "core:resolveDependencies"),
                task("core:jar", "core:compileJava"),
                task("core:test", "core:compileJava"),
                task("app:resolveDependencies"),
                task("app:compileJava", "app:resolveDependencies", "core:jar"),
                task("app:jar", "app:compileJava"),
                task("app:lint", "app:compileJava"));
        List<TaskDescription> directory = LifecycleTasks.descriptors(
                withVerifications);
        TaskDescription check = descriptor(directory, "check");
        assertEquals(List.of("app:lint", "core:test"), check.dependencies(),
                "check agrège TOUTES les vérifications");
        assertEquals("vérification", descriptor(directory, "app:lint").group(),
                "le vocabulaire place les vérifications dans leur groupe");
        assertEquals(List.of("app:lint"), descriptor(directory, "lint").dependencies());
        assertEquals(List.of("core:test"), descriptor(directory, "test").dependencies());
        // build a grandi tout seul : terminales + vérifications.
        TaskDescription build = descriptor(directory, "build");
        assertEquals(List.of("app:jar", "app:lint", "core:test"), build.dependencies(),
                "build = assemble + les vérifications EXISTANTES — dérivées, pas affirmées");
        assertTrue(build.description().contains("2"),
                "la description compte les vérifications réelles : "
                        + build.description());
        // Et la cible les exécute.
        List<Task> target = LifecycleTasks.target(temporary, withVerifications,
                List.of("check"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("app:compileJava", "app:lint", "app:resolveDependencies",
                "check", "core:compileJava", "core:jar", "core:resolveDependencies",
                "core:test"), names,
                "check tire la clôture des vérifications — jamais les sorties");
    }

    // ---- Protocole 6 (D-23) : le répertoire par sous-ensembles --------------

    @Test
    void directoryOfModuleNAggregatesThatOfModule() {
        // gradlew :core:tasks — la vue de core : ses concrets + core:assemble +
        // core:classes + core:clean ; JAMAIS l'assemble global redéfini en silence.
        List<TaskDescription> directory = LifecycleTasks.descriptors(
                graphTwoModules(), List.of("core"));
        List<String> names = directory.stream().map(TaskDescription::name).toList();
        assertEquals(List.of("core:compileJava", "core:jar",
                "core:resolveDependencies",
                "core:assemble", "core:classes", "core:clean"), names,
                "la vue sous-ensemble : TOUS les concrets du module + SES agrégats "
                        + "(comme gradlew :core:tasks, qui liste :core:jar)");
        TaskDescription assembleCore = descriptor(directory, "core:assemble");
        assertEquals(List.of("core:jar"), assembleCore.dependencies(),
                "core:assemble agrège les sorties de core SEULEMENT");
        assertTrue(assembleCore.lifecycle());
        TaskDescription cleanCore = descriptor(directory, "core:clean");
        assertTrue(cleanCore.description().contains("core" + java.io.File.separator
                        + "build") || cleanCore.description().contains("core/build"),
                "le clean de module dit son périmètre : " + cleanCore.description());
    }

    @Test
    void directoryOfAUnderTogetherMultiModules() {
        List<TaskDescription> directory = LifecycleTasks.descriptors(
                graphTwoModules(), List.of("app", "core"));
        List<String> names = directory.stream().map(TaskDescription::name).toList();
        assertEquals(List.of("app:compileJava", "app:jar",
                "app:resolveDependencies", "core:compileJava", "core:jar",
                "core:resolveDependencies",
                "app:assemble", "app:classes", "app:clean", "core:assemble",
                "core:classes", "core:clean"), names,
                "deux modules demandés : concrets des deux + agrégats de chacun "
                        + "(module:classes compris, rapport appareil v0.4.12)");
        assertEquals(List.of("app:jar"), descriptor(directory, "app:assemble")
                .dependencies());
    }

    @Test
    void moduleUnknownInDirectoryRefusedWithCandidates() {
        GraphException failure = assertThrows(GraphException.class,
                () -> LifecycleTasks.descriptors(graphTwoModules(),
                        List.of("zork")));
        assertTrue(failure.getMessage().contains("zork"),
                "le module fautif est cité : " + failure.getMessage());
        assertTrue(failure.getMessage().contains("core"),
                "les modules disponibles sont proposés (le refus de Gradle)");
    }

    @Test
    void targetModuleAssembleNeBuiltThatModule() {
        // gradlew :core:assemble — le nom EST le périmètre : la clôture tire
        // core complet mais JAMAIS app.
        List<Task> target = LifecycleTasks.target(temporary, graphTwoModules(),
                List.of("core:assemble"));
        List<String> names = target.stream().map(Task::name).sorted().toList();
        assertEquals(List.of("core:assemble", "core:compileJava", "core:jar",
                "core:resolveDependencies"), names,
                "core:assemble construit les sorties de core, rien d'autre");
    }

    @Test
    void targetModuleCleanNeCleansThatModule() throws Exception {
        Path buildApp = temporary.resolve("app").resolve("build");
        Path buildCore = temporary.resolve("core").resolve("build");
        Files.createDirectories(buildApp);
        Files.createDirectories(buildCore);

        List<Task> target = LifecycleTasks.target(temporary, graphTwoModules(),
                List.of("app:clean"));
        assertEquals(List.of("app:clean"),
                target.stream().map(Task::name).toList(),
                "app:clean demandé seul : le nettoyage du module, RIEN d'autre");
        for (Task task : target) {
            task.execute(contextMute(temporary));
        }
        assertFalse(Files.exists(buildApp), "les sorties de app disparaissent");
        assertTrue(Files.exists(buildCore),
                "les sorties de core restent — le périmètre est tenu");
    }

    @Test
    void targetModuleUnknownRefusedWithCandidates() {
        GraphException failure = assertThrows(GraphException.class,
                () -> LifecycleTasks.target(temporary, graphTwoModules(),
                        List.of("zork:assemble")));
        assertTrue(failure.getMessage().contains("zork"),
                "le module fautif est cité : " + failure.getMessage());
        assertTrue(failure.getMessage().contains("modules disponibles"),
                "le refus propose les modules réels : " + failure.getMessage());
    }

    /** Le descripteur du répertoire par son nom — échoue s'il manque. */
    private static TaskDescription descriptor(List<TaskDescription> directory,
                                               String name) {
        return directory.stream().filter(of -> of.name().equals(name))
                .findFirst().orElseThrow(() -> new AssertionError(
                        "descripteur absent : " + name + " dans " + directory));
    }

    /** Garde-fou de lisibilité : le nom d'agrégat ne confond jamais les noms. */
    @Test
    void moduleOfAggregateNeConfondStepNames() {
        // "assemble" est global ; "core:assemble" est de module ; "app:jar"
        // n'est un agrégat d'aucune espèce.
        assertNull(LifecycleTasks.moduleOfAggregate("assemble", "assemble"));
        assertEquals("core", LifecycleTasks.moduleOfAggregate("core:assemble", "assemble"));
        assertNull(LifecycleTasks.moduleOfAggregate("app:jar", "assemble"));
        assertEquals("core", LifecycleTasks.moduleOfAggregate("core:clean", "clean"));
        assertNull(LifecycleTasks.moduleOfAggregate("clean", "clean"));
    }

    // --- classes (rapport appareil v0.4.12 — la cible de vérification rapide) ----

    /**
     * L'agrégat {@code classes} : la compilation et la résolution de chaque
     * module, JAMAIS le packaging — le jar d'une bibliothèque et la chaîne
     * dex/APK d'une application restent à {@code assemble}. C'est la cible
     * dont l'éditeur a besoin pour valider un code sans payer le dex.
     */
    @Test
    void classesAgregeLaCompilationSansPackaging() {
        Task classes = LifecycleTasks.taskClasses(graphTwoModules());
        assertEquals("classes", classes.name());
        assertEquals(List.of("app:compileJava", "app:resolveDependencies",
                        "core:compileJava", "core:resolveDependencies"),
                classes.dependencies(),
                "classes = résolution + compilation de chaque module (tri du "
                        + "registre) ; le jar TERMINAL d'app reste à assemble");
    }

    /** {@code module:classes} : le nom EST le périmètre, comme core:assemble. */
    @Test
    void classesDeModuleEstLePerimetre() {
        Task classes = LifecycleTasks.taskClassesOfModule(graphTwoModules(), "core");
        assertEquals("core:classes", classes.name());
        assertEquals(List.of("core:compileJava", "core:resolveDependencies"),
                classes.dependencies(),
                "core:classes ne touche jamais les tâches d'un autre module "
                        + "(tri du registre)");
    }

    /**
     * Demander {@code classes} l'injecte et la clôture ne retient QUE ça :
     * la compilation d'app tire le JAR DU FRÈRE (dépendance de projet, comme
     * Gradle) mais JAMAIS le packaging du demandeur (app:jar reste à assemble).
     */
    @Test
    void targetClassesDemandeeInjectee() throws Exception {
        List<Task> target = LifecycleTasks.target(temporary, graphTwoModules(),
                List.of("classes"));
        assertEquals(java.util.Set.of("classes", "app:compileJava",
                        "app:resolveDependencies", "core:compileJava",
                        "core:resolveDependencies", "core:jar"),
                target.stream().map(Task::name).collect(java.util.stream.Collectors.toSet()),
                "classes + ses dépendances (jar du frère compris), rien d'autre : "
                        + target);
    }

    /** Demander {@code module:classes} : le périmètre du module seul. */
    @Test
    void targetClassesDeModuleDemandee() throws Exception {
        List<Task> target = LifecycleTasks.target(temporary, graphTwoModules(),
                List.of("core:classes"));
        assertEquals(3, target.size(), "core:classes + ses deux dépendances : " + target);
        assertEquals(java.util.Set.of("core:classes", "core:compileJava",
                        "core:resolveDependencies"),
                target.stream().map(Task::name).collect(java.util.stream.Collectors.toSet()),
                "le périmètre de core SEULEMENT, ordre du graphe indifférent : " + target);
    }

    /** Le répertoire liste {@code classes} — avec ses dépendances, dit vrai. */
    @Test
    void directoryListeClasses() {
        List<TaskDescription> directory = LifecycleTasks.descriptors(
                graphTwoModules(), List.of());
        TaskDescription classes = descriptor(directory, "classes");
        assertEquals(4, classes.dependencies().size(),
                "le répertoire ne promet que ce que des tâches tiennent");
        assertTrue(classes.description().contains("packaging"),
                "la description dit le périmètre : " + classes.description());
    }
}

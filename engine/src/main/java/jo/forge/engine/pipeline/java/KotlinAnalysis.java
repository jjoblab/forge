package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.api.WorkspaceAnalyzeKotlin;
import jo.forge.api.WorkspaceDiagnostic;
import jo.forge.api.WorkspaceKotlinAnalysis;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.model.ForgeModel;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.text.Texts;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * L'analyse Kotlin faisant AUTORITÉ (chantier 8.4) : la compilation K2
 * incrémentale <em>sans écriture de sortie</em> — le second niveau de
 * diagnostics du plan d'espace de travail (code-lsp historique) (lot 6), au-dessus du résolveur instantané de
 * lspkotlin.
 *
 * <p><b>Le câblage est celui de la compilation, EXACTEMENT</b> : le graphe du
 * projet est assemblé (aucune tâche n'est exécutée), la tâche
 * {@code compileKotlin} du module en est extraite comme PORTEUSE de câblage —
 * mêmes racines de sources, même classpath (frères + Maven + plate-forme),
 * mêmes plugins (Compose par sonde) — un diagnostic différent du build serait
 * un mensonge.</p>
 *
 * <p><b>Sans écriture de sortie</b> : K2 exige un répertoire d'émission ; il
 * vit sous {@code .forge/workspace/analysis/<module>/} — JAMAIS dans
 * {@code build/}, jamais empaqueté, jamais lu par le build (ses caches
 * incrémentaux lui sont propres, l'état du build n'est PAS touché : un build
 * qui suit une analyse repart de SON état, inchangé).</p>
 *
 * <p><b>Contenus non enregistrés</b> : l'analyse voit ce que l'éditeur
 * AFFICHE. Chaque fichier non enregistré reçoit un CALQUE stable sous
 * {@code .forge/workspace/analysis/<module>/overlay/} (liens matériels pour
 * les fichiers intacts, contenu donné pour les modifiés) — le calque est
 * STABLE d'un appel à l'autre, les caches incrémentaux de l'analyse voient
 * SEULEMENT les fichiers dont le contenu a changé.</p>
 *
 * <p><b>La voie</b> : le travailleur chaud d'abord (le runner K2 y vit, caches
 * traversant les analyses — le critère « moins d'une seconde » se joue là) ;
 * le repli complet in-process est DIT dans la réponse ({@code warm=false}),
 * jamais caché.</p>
 */
public final class KotlinAnalysis {

    /** L'état d'analyse n'est pas celui du build : son PROPRE fichier. */
    private static final String STATE_FILE = "analysis-kotlin.bin";

    private KotlinAnalysis() {
        // Une méthode statique seulement.
    }

    /**
     * Analyse un module Kotlin : diagnostics K2, durée, fichiers recompilés.
     *
     * @param model      modèle validé du projet.
     * @param root       racine du projet.
     * @param engineHome répertoire du moteur installé (null en développement).
     * @param cachesShared racine des caches partagés (null : le .forge/ du projet).
     * @param request    la requête (module, contenus non enregistrés).
     * @param texts      le catalogue de la langue.
     * @return l'analyse (diagnostics, voie, durée) — {@code available=false}
     *         quand le chemin ne tient pas (module sans Kotlin, compilateur
     *         absent) : le diagnostic honnête le dit.
     */
    public static WorkspaceKotlinAnalysis analyze(ForgeModel model, Path root,
                                                  Path engineHome, Path cachesShared,
                                                  WorkspaceAnalyzeKotlin request,
                                                  Texts texts) {
        long start = System.currentTimeMillis();
        ForgeModule module = model.module(request.module()).orElse(null);
        if (module == null || !module.isKotlin()) {
            return unavailable(request, root, start,
                    module == null ? "module inconnu : " + request.module()
                            : "module sans Kotlin : " + request.module());
        }
        if (!KotlinCompiler.available()) {
            return unavailable(request, root, start,
                    "le composant kotlin-compiler est absent");
        }
        // Le câblage de la compilation, SANS l'exécuter : le graphe est
        // assemblé (le motif du répertoire de tâches), la tâche compileKotlin
        // du module porte les racines et le classpath.
        List<Task> tasks = JavaPipeline.tasksFor(model, root, false, "arm64-v8a",
                engineHome, cachesShared);
        KotlinCompilerTask wiring = null;
        for (Task task : tasks) {
            if (task.name().equals(module.kotlinCompileTaskName())
                    && task instanceof KotlinCompilerTask holder) {
                wiring = holder;
                break;
            }
        }
        if (wiring == null) {
            return unavailable(request, root, start,
                    "tâche " + module.kotlinCompileTaskName() + " introuvable");
        }
        ProjectLayout layout = new ProjectLayout(root);
        Path analysisDir = layout.root().resolve(".forge").resolve("workspace")
                .resolve("analysis").resolve(ProjectLayout.flatModuleName(module.name()));
        Path outputDir = analysisDir.resolve("classes");
        Path cachesDir = analysisDir.resolve("ic");
        Path stateFile = layout.stateDir().resolve(module.name())
                .resolve(STATE_FILE);
        // Le calque des contenus non enregistrés : les racines concernées y
        // sont projetées (liens matériels), les fichiers modifiés y reçoivent
        // le contenu donné. STABLE d'un appel à l'autre.
        Map<Path, Path> overlay;
        try {
            overlay = writeOverlay(analysisDir.resolve("overlay"), module, layout,
                    wiring, request.unsaved());
        } catch (IOException unreadable) {
            return unavailable(request, root, start,
                    "calque d'analyse illisible : " + unreadable.getMessage());
        }

        List<Diagnostic> collected = new ArrayList<>();
        DiagnosticSink sink = collected::add;
        try {
            List<Path> sources = collectSources(module, layout, wiring, overlay,
                    true);
            List<Path> sourcesJava = collectSources(module, layout, wiring,
                    overlay, false);

            // Le classpath effectif : répertoires de frères EXISTANTS seuls
            // (constat D9 — l'entrée absente quitte le classpath), puis les
            // jars Maven, puis les plugins par sonde Compose.
            List<Path> classpath = new ArrayList<>();
            for (Path dir : wiring.viewClasspathDirs()) {
                if (Files.isDirectory(dir)) {
                    classpath.add(dir);
                }
            }
            Path classpathFile = wiring.viewClasspathFile();
            if (Files.isRegularFile(classpathFile)) {
                classpath.addAll(ClasspathFile.readJarsCompilation(classpathFile));
            }
            List<Path> plugins = List.of();
            if (KotlinCompiler.moduleComposed(classpath)) {
                Path jarPlugin = wiring.viewJarComposedPlugin();
                if (jarPlugin != null && Files.isRegularFile(jarPlugin)) {
                    plugins = List.of(jarPlugin);
                } else {
                    // La compilation ÉCHOUIRAIT ici ; l'analyse le DIT au lieu
                    // de mourir — le diagnostic honnête est le contrat.
                    sink.report(Diagnostic.error(KotlinCompiler.TOOL,
                            texts.composePluginMissing(false)));
                }
            }
            // Chantier 10 : les plugins compilateur DÉCLARÉS (serialization,
            // parcelize) — le câblage EXACT de la compilation les porte ; un
            // jar déclaré introuvable rend l'analyse INDISPONIBLE (des
            // diagnostics sans le plugin seraient un mensonge : le build, lui,
            // refuse francement).
            List<Path> pluginsDeclared = new ArrayList<>(plugins);
            if (wiring.viewJarsDeclaredPlugins().size()
                    != module.kotlinCompilerPlugins().size()) {
                return unavailable(request, root, start,
                        "plugin compilateur déclaré introuvable (le build le"
                                + " refusera nommément — réinstallez les"
                                + " composants du moteur)");
            }
            pluginsDeclared.addAll(wiring.viewJarsDeclaredPlugins());
            plugins = List.copyOf(pluginsDeclared);
            Path runtimeParcelize = wiring.viewJarParcelizeRuntime();
            if (runtimeParcelize != null && Files.isRegularFile(runtimeParcelize)) {
                // Le runtime parcelize en compileOnly — le câblage de la
                // compilation, exactement (l'annotation @Parcelize y vit).
                classpath.add(runtimeParcelize);
            }

            // Le contexte incrémental de l'ANALYSE : son empreinte propre (ses
            // répertoires, son état) — un contexte changé vide ses caches, un
            // contexte identique ne recompile que le diff.
            String contextFingerprint = KotlinIncremental.contextFingerprint(
                    module.javaRelease(), module.javaRelease(), classpathFile,
                    wiring.viewClasspathDirs(), List.of(), wiring.viewPlatform(),
                    plugins, KotlinCompiler.compilerVersion());
            KotlinIncremental.State state = KotlinIncremental.load(stateFile);
            List<Path> modified;
            List<Path> removed = List.of();
            if (state == null
                    || !state.contextFingerprint().equals(contextFingerprint)) {
                if (state != null) {
                    KotlinIncremental.wipe(cachesDir);
                }
                modified = sources;
            } else {
                // La vérité du diff est l'ÉTAT de l'analyse (les empreintes du
                // calque), jamais la liste DÉCLARÉE par l'éditeur — un fichier
                // oublié par l'éditeur reste vu.
                KotlinIncremental.Changes changes = KotlinIncremental.diff(
                        state, sources, sourcesJava, layout.root());
                modified = changes.modified();
                removed = changes.removed();
                if (changes.nothing()) {
                    // Rien n'a bougé : les diagnostics du dernier passage
                    // restent les bons — la réponse est immédiate.
                    return new WorkspaceKotlinAnalysis(root.toString(),
                            request.module(), request.documentVersion(),
                            diagnosticsOf(collected, overlay),
                            System.currentTimeMillis() - start, 0, true, true);
                }
            }

            KotlinIncremental.Result result;
            boolean warm;
            // v0.4.9 (rapport appareil) : sur ART le runner incrémental ne
            // peut pas tourner (compilateur dexé, ressources introuvables).
            // L'ÉTAT et le DIFF restent — ils vivent côté moteur et servent la
            // réponse immédiate « rien n'a bougé » — mais le passage qui
            // COMPILE est complet : cachesDir NUL au travailleur (compilation
            // complète), compilateur complet en local. Dit une fois par
            // processus (le service d'analyse tourne à chaque saisie — le
            // bruit répété cacherait les vrais diagnostics).
            boolean incremental = KotlinCompiler.incrementalAvailable();
            if (!incremental) {
                saidIncrementalOffDevice(sink, texts);
            }
            KotlinIncremental.Result byWorker = CompilerWorker.compilerKotlin(
                    sources, sourcesJava, classpath, wiring.viewPlatform(),
                    wiring.viewJarCompiler(), plugins, outputDir,
                    module.javaRelease(), incremental ? cachesDir : null,
                    modified, removed,
                    layout.root(), layout.buildDir(module.name()),
                    module.name(), sink, texts);
            if (byWorker != null) {
                result = byWorker;
                warm = true;
            } else if (!incremental) {
                warm = false;
                result = new KotlinIncremental.Result(
                        KotlinCompiler.compiler(sources, sourcesJava, classpath,
                                wiring.viewPlatform(), wiring.viewJarCompiler(),
                                plugins, outputDir, module.javaRelease(),
                                module.name(), sink, texts),
                        sources.size());
            } else {
                warm = false;
                try {
                    result = KotlinCompiler.compileIncremental(sources, sourcesJava,
                            classpath, wiring.viewPlatform(),
                            wiring.viewJarCompiler(), plugins, outputDir,
                            module.javaRelease(), cachesDir, modified, removed,
                            layout.root(), layout.buildDir(module.name()),
                            module.name(), sink, texts);
                } catch (ReflectiveOperationException unavailable) {
                    // Le chemin incrémental ne tient pas : le repli franc du
                    // build (caches vidés, analyse complète) — DIT, jamais muet.
                    KotlinIncremental.wipe(cachesDir);
                    sink.report(new Diagnostic(BuildEvent.Severity.WARNING,
                            "", 0, 0, null,
                            "chemin incrémental indisponible ("
                                    + (unavailable.getMessage() == null
                                    ? unavailable.getClass().getSimpleName()
                                    : unavailable.getMessage())
                                    + ") — analyse complète", KotlinCompiler.TOOL));
                    result = new KotlinIncremental.Result(
                            KotlinCompiler.compiler(sources, sourcesJava, classpath,
                                    wiring.viewPlatform(), wiring.viewJarCompiler(),
                                    plugins, outputDir, module.javaRelease(),
                                    module.name(), sink, texts),
                            sources.size());
                }
            }
            int recompiled = result.recompiledFiles();
            if (recompiled < 0) {
                recompiled = sources.size();
            }
            if (result.result().success()) {
                // L'état de l'analyse suivante : après le succès SEULEMENT (le
                // motif du build — jamais un état qui ment).
                KotlinIncremental.write(stateFile, contextFingerprint, sources,
                        sourcesJava, layout.root());
            }
            return new WorkspaceKotlinAnalysis(root.toString(), request.module(),
                    request.documentVersion(), diagnosticsOf(collected, overlay),
                    System.currentTimeMillis() - start, recompiled, warm, true);
        } catch (IOException failure) {
            sink.report(Diagnostic.error(KotlinCompiler.TOOL,
                    "l'analyse a échoué : " + failure.getMessage()));
            return new WorkspaceKotlinAnalysis(root.toString(), request.module(),
                    request.documentVersion(), diagnosticsOf(collected, overlay),
                    System.currentTimeMillis() - start, 0, false, true);
        } catch (RuntimeException failure) {
            sink.report(Diagnostic.error(KotlinCompiler.TOOL,
                    "l'analyse a échoué : " + failure.getMessage()));
            return new WorkspaceKotlinAnalysis(root.toString(), request.module(),
                    request.documentVersion(), diagnosticsOf(collected, overlay),
                    System.currentTimeMillis() - start, 0, false, true);
        }
    }

    /** La réponse honnête d'un chemin qui ne tient pas : DITE, jamais muette. */
    private static WorkspaceKotlinAnalysis unavailable(WorkspaceAnalyzeKotlin request,
                                                       Path root, long start,
                                                       String reason) {
        WorkspaceDiagnostic diagnostic = new WorkspaceDiagnostic("ERROR",
                root.toString(), 0, 0, "", "analyse Kotlin indisponible : "
                + reason, KotlinCompiler.TOOL);
        return new WorkspaceKotlinAnalysis(root.toString(), request.module(),
                request.documentVersion(), List.of(diagnostic),
                System.currentTimeMillis() - start, 0, false, false);
    }

    /**
     * L'incrémental indisponible sur appareil : dit UNE fois par processus
     * (v0.4.9) — le service d'analyse tourne à chaque saisie, la répétition
     * cacherait les vrais diagnostics sous le bruit.
     */
    private static final java.util.concurrent.atomic.AtomicBoolean
            SAID_INCREMENTAL_OFF_DEVICE = new java.util.concurrent.atomic.AtomicBoolean();

    /** Le message d'incrémental indisponible, une fois par processus. */
    private static void saidIncrementalOffDevice(DiagnosticSink sink,
                                                 Texts texts) {
        if (SAID_INCREMENTAL_OFF_DEVICE.compareAndSet(false, true)) {
            sink.report(new Diagnostic(BuildEvent.Severity.INFO, "", 0, 0,
                    null, texts.kotlinIncrementalOffDevice(),
                    KotlinCompiler.TOOL));
        }
    }

    /**
     * Le calque des contenus non enregistrés : chaque racine qui porte un
     * fichier non enregistré est projetée sous le calque (liens matériels —
     * les fichiers intacts ne copient AUCUNE donnée), les fichiers non
     * enregistrés y reçoivent le contenu donné.
     *
     * @param overlayDir  le répertoire STABLE du calque.
     * @param module      le module analysé.
     * @param layout      la disposition du projet.
     * @param wiring      le câblage de la compilation (racines additionnelles).
     * @param unsaved     les contenus non enregistrés.
     * @return la correspondance chemin RÉEL → chemin du CALQUE (les fichiers
     *         concernés), vide sans contenu non enregistré.
     */
    private static Map<Path, Path> writeOverlay(Path overlayDir, ForgeModule module,
                                                ProjectLayout layout,
                                                KotlinCompilerTask wiring,
                                                List<WorkspaceAnalyzeKotlin.UnsavedContent> unsaved)
            throws IOException {
        Map<Path, Path> mapping = new LinkedHashMap<>();
        if (unsaved.isEmpty()) {
            return mapping;
        }
        // Les racines qui portent au moins un fichier non enregistré — les
        // racines EXISTANTES seules (le R.java absent n'y entre pas).
        Map<Path, List<WorkspaceAnalyzeKotlin.UnsavedContent>> perRoot =
                new LinkedHashMap<>();
        List<Path> roots = new ArrayList<>(layout.existingSourceDirs(module));
        for (Path root : wiring.viewRootsKsp()) {
            if (Files.isDirectory(root)) {
                roots.add(root);
            }
        }
        for (Path root : wiring.viewRootsJavaAdditional()) {
            if (Files.isDirectory(root)) {
                roots.add(root);
            }
        }
        for (WorkspaceAnalyzeKotlin.UnsavedContent content : unsaved) {
            Path file = Path.of(content.path()).toAbsolutePath().normalize();
            Path carrying = null;
            for (Path root : roots) {
                if (file.startsWith(root)) {
                    carrying = root;
                    break;
                }
            }
            if (carrying == null) {
                continue; // Hors racine : ignoré (documenté — le contrat ne le promet pas).
            }
            perRoot.computeIfAbsent(carrying, r -> new ArrayList<>()).add(content);
        }
        if (perRoot.isEmpty()) {
            return mapping;
        }
        int index = 0;
        for (Map.Entry<Path, List<WorkspaceAnalyzeKotlin.UnsavedContent>> entry
                : perRoot.entrySet()) {
            Path root = entry.getKey();
            Path projected = overlayDir.resolve("root-" + index++);
            // Les chemins NON ENREGISTRÉS de cette racine : ils ne passent
            // JAMAIS par le lien matériel — un lien partage l'inoeud avec la
            // source réelle, écrire à travers lui RÉÉCRIRAIT le fichier de
            // l'utilisateur (pris sur le fait par le test : la source réelle
            // doit rester intacte). Le calque les écrit frais, après la
            // projection des fichiers intacts seuls.
            Set<Path> unsavedFiles = new LinkedHashSet<>();
            for (WorkspaceAnalyzeKotlin.UnsavedContent content : entry.getValue()) {
                unsavedFiles.add(
                        Path.of(content.path()).toAbsolutePath().normalize());
            }
            // Le calque se REFAIT à chaque appel : les liens matériels ne
            // copient pas les données, le coût tient en métadonnées.
            deleteContent(projected);
            Files.createDirectories(projected);
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isRegularFile)
                        .filter(file -> !unsavedFiles.contains(
                                file.toAbsolutePath().normalize()))
                        .forEach(file -> {
                    try {
                        Path target = projected.resolve(root.relativize(file));
                        Files.createDirectories(target.getParent());
                        try {
                            Files.createLink(target, file);
                        } catch (IOException noLink) {
                            Files.copy(file, target);
                        }
                    } catch (IOException unreadable) {
                        // Le calque dira l'absence à la compilation suivante.
                    }
                });
            }
            for (WorkspaceAnalyzeKotlin.UnsavedContent content : entry.getValue()) {
                Path target = projected.resolve(
                        root.relativize(Path.of(content.path())));
                Files.createDirectories(target.getParent());
                Files.writeString(target, content.content());
                mapping.put(Path.of(content.path()).toAbsolutePath().normalize(),
                        target);
            }
        }
        return mapping;
    }

    /**
     * Collecte les sources de l'analyse (Kotlin ou Java de la résolution
     * jointe) en projetant les fichiers non enregistrés sur le calque.
     *
     * <p>Les racines ABSENTENT du disque quittent la collecte (constat D9 —
     * le R.java d'une application n'existe qu'après la liaison de ressources,
     * l'analyse ne l'EXIGE pas : elle analyse ce qui est là, le build complet
     * l'exige lui).</p>
     */
    private static List<Path> collectSources(ForgeModule module,
                                             ProjectLayout layout,
                                             KotlinCompilerTask wiring,
                                             Map<Path, Path> overlay, boolean kotlin)
            throws IOException {
        List<Path> roots = new ArrayList<>(layout.existingSourceDirs(module));
        for (Path root : wiring.viewRootsKsp()) {
            if (Files.isDirectory(root)) {
                roots.add(root);
            }
        }
        if (!kotlin) {
            for (Path root : wiring.viewRootsJavaAdditional()) {
                if (Files.isDirectory(root)) {
                    roots.add(root);
                }
            }
        }
        java.util.function.Predicate<Path> filter =
                kotlin ? KotlinCompiler::isSourceKotlin : KotlinCompiler::isSourceJava;
        List<Path> files = new ArrayList<>();
        for (Path dir : roots) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile).filter(filter).forEach(files::add);
            }
        }
        files.sort(Path::compareTo);
        // La projection : un fichier non enregistré remplace son original.
        List<Path> projected = new ArrayList<>(files.size());
        for (Path file : files) {
            Path absolute = file.toAbsolutePath().normalize();
            Path replacement = overlay.get(absolute);
            projected.add(replacement != null ? replacement : file);
        }
        return projected;
    }

    /** Les diagnostics collectés, traduits pour le contrat de l'espace de
     *  travail : les ERREURS et AVERTISSEMENTS seulement — le bavardage du
     *  compilateur (lignes « Output:/Sources: » de son collecteur) est le
     *  journal du build, pas les diagnostics d'un éditeur. */
    private static List<WorkspaceDiagnostic> diagnosticsOf(
            List<Diagnostic> collected, Map<Path, Path> overlay) {
        Map<Path, Path> reverse = new LinkedHashMap<>();
        for (Map.Entry<Path, Path> entry : overlay.entrySet()) {
            reverse.put(entry.getValue(), entry.getKey());
        }
        List<WorkspaceDiagnostic> diagnostics = new ArrayList<>(collected.size());
        for (Diagnostic diagnostic : collected) {
            if (diagnostic.severity() != BuildEvent.Severity.ERROR
                    && diagnostic.severity() != BuildEvent.Severity.WARNING) {
                continue;
            }
            String file = diagnostic.file();
            // Le fichier du diagnostic peut être celui du CALQUE : l'éditeur
            // attend son chemin RÉEL.
            Path real = reverse.get(Path.of(file).toAbsolutePath().normalize());
            if (real != null) {
                file = real.toString();
            }
            diagnostics.add(new WorkspaceDiagnostic(
                    diagnostic.severity().name(), file, diagnostic.line(),
                    diagnostic.column(), diagnostic.code(), diagnostic.message(),
                    diagnostic.tool()));
        }
        return List.copyOf(diagnostics);
    }

    /** Vide un répertoire (le calque se refait à chaque appel). */
    private static void deleteContent(Path directory) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .filter(path -> !path.equals(directory))
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                            // Déjà mort : le vidage continue au mieux.
                        }
                    });
        } catch (IOException unreadable) {
            // Répertoire illisible : l'écriture suivante le dira.
        }
    }
}

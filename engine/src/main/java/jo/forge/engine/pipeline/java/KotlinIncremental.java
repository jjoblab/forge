package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * La compilation incrémentale KOTLIN officielle (chantier 2.B de la feuille de
 * route) : la MACHINE de kotlin-compiler lui-même, pas une imitation.
 *
 * <p><b>Le pont</b> : {@code IncrementalFirJvmCompilerRunner} — la classe que
 * le plugin Gradle de Kotlin instancie pour ses builds incrémentaux — vit
 * DÉJÀ dans le jar du compilateur embarqué ({@code kotlin-compiler.jar}, le
 * même que {@link KotlinCompiler} charge par réflexion). Le pont réflexif
 * reproduit la danse de {@code CompilerRunnerUtils.makeJvmIncrementally} :
 * runner FIR (K2), extensions kt/kts/java, suivi de classpath désactivé
 * (l'empreinte de CONTEXTE du moteur joue ce rôle — voir ci-dessous). La
 * signature du runner a changé entre 2.0.21 et 2.2.10 (l'historique
 * multi-modules et le fichier d'historique sont passés dans le constructeur
 * abstrait) : le pont cible la 2.2.10, la ligne du compilateur du moteur.</p>
 *
 * <p><b>La sélection</b> : le runner exige des fichiers changés CONNUS —
 * {@code ChangedFiles.Unknown} vaut reconstruction complète (le source du
 * compilateur répond {@code RequiresRebuild} : le doute est une
 * recompilation). C'est le MOTEUR qui calcule le diff : l'état
 * {@code .forge/state/<module>/kotlin-incr.bin} retient l'empreinte SHA-256
 * de chaque source ({@code .kt} ET {@code .java} — la résolution jointe
 * dépend des deux) ; modifiées et supprimées en sortent. La FERMETURE
 * transitive (qui recompiler parce qu'une dépendance a changé) appartient au
 * runner : ses caches de symboles (« lookups ») la calculent, comme sous
 * Gradle.</p>
 *
 * <p><b>Le contexte</b> : le suivi de classpath du runner est DÉSACTIVÉ (il
 * exige les clichés du plugin Gradle, une plomberie qui n'existe pas ici) —
 * le moteur joue ce rôle : l'empreinte du contexte (niveau Java, cible JVM,
 * classpath par résolution et par CONTENU des frères, plate-forme, version du
 * compilateur, plugins) invalide l'état et VIDE les caches quand elle change —
 * même règle que la compilation Java incrémentale (chantier 2.A) : le moindre
 * doute vaut une recompilation complète.</p>
 *
 * <p><b>Le repli</b> : toute panne du chemin incrémental (classes absentes
 * d'un composant plus ancien, exception du runner) vide les caches et retombe
 * sur la compilation complète historique, DITE en avertissement — jamais un
 * résultat faux, jamais un échec silencieux (règle 0.3).</p>
 */
final class KotlinIncremental {

    /** La magie du fichier d'état (Forge Kotlin Incremental State). */
    private static final String MAGIC = "FKIS";

    /** La version du format d'état. */
    private static final int VERSION = 1;

    /** Les extensions que le runner suit : celles de Kotlin, plus le Java joint. */
    private static final Set<String> EXTENSIONS = Set.of("kt", "kts", "java");

    private KotlinIncremental() {
    }

    // ---- L'état : sources → empreintes -----------------------------------

    /**
     * Ce que le build précédent savait : l'empreinte de chaque source et
     * l'empreinte du contexte qui l'entourait.
     */
    record State(String contextFingerprint, Map<String, String> sources) {
    }

    /**
     * Le diff des sources depuis l'état : modifiées (ou nouvelles) et
     * supprimées — ce que le runner exige.
     */
    record Changes(List<Path> modified, List<Path> removed) {

        /** Vrai quand AUCUNE source n'a bougé. */
        boolean nothing() {
            return modified.isEmpty() && removed.isEmpty();
        }
    }

    /**
     * Charge l'état — {@code null} s'il est absent, d'une autre version ou
     * corrompu : la compilation complète suivante, DITE en information, est
     * la réponse honnête.
     */
    static State load(Path stateFile) {
        if (!Files.isRegularFile(stateFile)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(
                Files.newInputStream(stateFile))) {
            if (!MAGIC.equals(in.readUTF()) || in.readInt() != VERSION) {
                return null;
            }
            String contextFingerprint = in.readUTF();
            int count = in.readInt();
            Map<String, String> sources = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                sources.put(in.readUTF(), in.readUTF());
            }
            return new State(contextFingerprint, sources);
        } catch (IOException unreadable) {
            return null;
        }
    }

    /**
     * Écrit l'état — atomiquement (un fichier temporaire puis le
     * remplacement) : un build tué en pleine écriture ne laisse jamais un
     * état tronqué qui serait lu au suivant.
     */
    static void write(Path stateFile, String contextFingerprint,
                      List<Path> sources, List<Path> sourcesJava,
                      Path rootProject) throws IOException {
        Files.createDirectories(stateFile.getParent());
        Path temporary = stateFile.resolveSibling(
                stateFile.getFileName() + ".part");
        try (DataOutputStream out = new DataOutputStream(
                Files.newOutputStream(temporary))) {
            out.writeUTF(MAGIC);
            out.writeInt(VERSION);
            out.writeUTF(contextFingerprint);
            Map<String, String> hashed = hashes(sources, sourcesJava,
                    rootProject);
            out.writeInt(hashed.size());
            for (Map.Entry<String, String> entry
                    : new TreeMap<>(hashed).entrySet()) {
                out.writeUTF(entry.getKey());
                out.writeUTF(entry.getValue());
            }
        }
        Files.move(temporary, stateFile,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /** Les empreintes SHA-256 des sources (à la clé relative du projet). */
    private static Map<String, String> hashes(List<Path> sources,
                                              List<Path> sourcesJava,
                                              Path rootProject) throws IOException {
        Map<String, String> hashed = new LinkedHashMap<>();
        for (Path source : sources) {
            hashed.put(IncrementalState.sourceKey(rootProject,
                    source.toAbsolutePath()), fingerprint(source));
        }
        for (Path source : sourcesJava) {
            hashed.put(IncrementalState.sourceKey(rootProject,
                    source.toAbsolutePath()), fingerprint(source));
        }
        return hashed;
    }

    /** L'empreinte SHA-256 du CONTENU d'un fichier (absent : marqueur honnête). */
    private static String fingerprint(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return "absent";
        }
        byte[] content;
        try {
            content = Files.readAllBytes(file);
        } catch (IOException unreadable) {
            return "illisible";
        }
        return IncrementalState.hash(content);
    }

    /**
     * Le diff des sources depuis un état : modifiées ou nouvelles d'un côté,
     * disparues de l'autre. Les clés sont relatives au projet — le build
     * déplacé garde son état.
     */
    static Changes diff(State state, List<Path> sources,
                        List<Path> sourcesJava, Path rootProject)
            throws IOException {
        Map<String, String> current = hashes(sources, sourcesJava,
                rootProject);
        List<Path> modified = new ArrayList<>();
        for (Map.Entry<String, String> entry : current.entrySet()) {
            String before = state.sources().get(entry.getKey());
            if (before == null || !before.equals(entry.getValue())) {
                // Chemin ABSOLU : le runner compare ces fichiers à sa liste
                // de sources — la clé de l'état est relative (portable), le
                // diff résout au projet.
                modified.add(rootProject.resolve(Path.of(entry.getKey()))
                        .toAbsolutePath().normalize());
            }
        }
        List<Path> removed = new ArrayList<>();
        for (String key : state.sources().keySet()) {
            if (!current.containsKey(key)) {
                removed.add(rootProject.resolve(Path.of(key))
                        .toAbsolutePath().normalize());
            }
        }
        return new Changes(modified, removed);
    }

    /**
     * L'empreinte du CONTEXTE d'une compilation Kotlin : tout ce qui, sans
     * changer une source, change le résultat — niveau Java, cible JVM,
     * classpath (jars par leur fichier de résolution, répertoires PROPRES par
     * leur CONTENU, FRÈRES par leur FICHIER D'ABI — chantier 3 : un frère
     * reconstruit sans changer d'ABI n'invalide plus le contexte),
     * plate-forme, version du compilateur, plugins.
     */
    static String contextFingerprint(int release, int jvmTarget,
                                     Path classpathJars,
                                     List<Path> classesOwn,
                                     List<Path> abisBrothers,
                                     List<Path> platform,
                                     List<Path> plugins,
                                     String compilerVersion) {
        StringBuilder canonical = new StringBuilder(512);
        canonical.append("release ").append(release).append('\n');
        canonical.append("jvmTarget ").append(jvmTarget).append('\n');
        canonical.append("compiler ").append(compilerVersion).append('\n');
        canonical.append("jars ").append(IncrementalState.fileFingerprint(
                classpathJars)).append('\n');
        for (Path directory : classesOwn) {
            canonical.append("dir ").append(directory).append(' ')
                    .append(IncrementalState.directoryFingerprint(directory))
                    .append('\n');
        }
        for (Path abi : abisBrothers) {
            canonical.append("abi ").append(abi).append(' ')
                    .append(IncrementalState.fileFingerprint(abi)).append('\n');
        }
        for (Path jar : platform) {
            canonical.append("platform ").append(jar).append(' ')
                    .append(IncrementalState.fileFingerprint(jar)).append('\n');
        }
        for (Path plugin : plugins) {
            canonical.append("plugin ").append(plugin).append(' ')
                    .append(IncrementalState.fileFingerprint(plugin))
                    .append('\n');
        }
        return IncrementalState.hash(canonical.toString());
    }

    /** Supprime récursivement un répertoire de caches (le repli part propre). */
    static void wipe(Path cachesDir) {
        if (!Files.exists(cachesDir)) {
            return;
        }
        try (var walk = Files.walk(cachesDir)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                            // Déjà mort : le vidage continue au mieux.
                        }
                    });
        } catch (IOException unreadable) {
            // Répertoire illisible : la compilation complète n'en dépend pas.
        }
    }

    // ---- Le pont réflexif (kotlin-compiler 2.2.10) ---------------------------

    /**
     * Le résultat d'un passage incrémental : le résultat du compilateur et le
     * nombre de sources RECOMPILÉES (les itérations du runner, dites par son
     * rapporteur — le compteur de trace veut la vérité, pas la taille du
     * module). {@code -1} : le passage a replié à l'intérieur du travailleur
     * (compilation complète servie, caches vidés).
     */
    record Result(KotlinCompiler.CompileResult result, int recompiledFiles) {
    }

    /**
     * Compile par le runner incrémental officiel.
     *
     * @param cachesDir   le répertoire des caches du runner (créé s'il manque).
     * @param argsCli     les arguments CLI SANS sources positionnelles (le
     *                    runner reçoit les sources par sa liste — le motif de
     *                    makeJvmIncrementally).
     * @param sources     toutes les sources {@code .kt} du module.
     * @param sourcesJava toutes les sources {@code .java} (résolution jointe).
     * @param modified    les sources modifiées ou nouvelles (le diff).
     * @param removed     les sources disparues.
     * @param rootProject la racine du projet (chemins relocalisables du runner).
     * @param buildDir    le répertoire de build du module.
     * @param outputDir   le répertoire des classes (le {@code -d} — le runner
     *                    l'exige dans sa collection de sorties).
     * @param sink        le puits des diagnostics.
     * @param texts       la langue des messages.
     * @return le résultat (jamais null).
     * @throws ReflectiveOperationException si le chemin incrémental est
     *                     indisponible — l'appelant décide du repli (vidage
     *                     des caches, compilation complète).
     */
    static Result compile(Path cachesDir, List<String> argsCli,
                          List<Path> sources, List<Path> sourcesJava,
                          List<Path> modified, List<Path> removed,
                          Path rootProject, Path buildDir, Path outputDir,
                          String moduleName, DiagnosticSink sink, Texts texts)
            throws IOException, ReflectiveOperationException {
        Files.createDirectories(cachesDir);
        // Chantier 8.4 (mesuré) : le runner lit le rétrécissement PRÉCÉDENT du
        // classpath (shrunk-classpath-snapshot.bin) SANS garde d'existence —
        // un premier passage sur des caches neufs mourait d'un
        // FileNotFoundException dans performWorkAfterCompilation quand la
        // compilation avait AJOUTÉ des symboles de recherche (le mode
        // incrémental du calculateur). La sémantique d'un premier passage est
        // un rétrécissement VIDE : le fichier est posé comme une liste vide
        // (CollectionExternalizerV2 : la taille puis les éléments — ici 0),
        // le passage le réécrit avec le vrai contenu.
        Path shrunk = cachesDir.resolve("shrunk-classpath-snapshot.bin");
        if (!Files.isRegularFile(shrunk)) {
            try (java.io.DataOutputStream out = new java.io.DataOutputStream(
                    new java.io.BufferedOutputStream(Files.newOutputStream(shrunk)))) {
                out.writeInt(0);
            } catch (IOException unwritable) {
                // Indivisible : le runner en dira plus s'il le faut.
            }
        }
        // Le runner parle java.io.File (contrat public de KGP) — les chemins
        // du moteur convertis à la frontière, jamais au-dedans.
        List<java.io.File> everything = new ArrayList<>();
        for (Path source : sources) {
            everything.add(source.toFile());
        }
        for (Path source : sourcesJava) {
            everything.add(source.toFile());
        }
        List<java.io.File> modifiedFiles = new ArrayList<>();
        for (Path file : modified) {
            modifiedFiles.add(file.toFile());
        }
        List<java.io.File> removedFiles = new ArrayList<>();
        for (Path file : removed) {
            removedFiles.add(file.toFile());
        }

        // Le drapeau global du compilateur (le motif de
        // withIncrementalCompilation de CompilerRunnerUtils — le frontal lit
        // cet état pendant l'IC). Un échec de pose n'est pas fatal : le runner
        // reste maître de la décision.
        try {
            Class<?> ic = Class.forName(
                    "org.jetbrains.kotlin.config.IncrementalCompilation");
            ic.getMethod("setIsEnabledForJvm", boolean.class)
                    .invoke(null, true);
        } catch (ReflectiveOperationException | RuntimeException absent) {
            // Version sans drapeau public.
        }

        // Les arguments parsés par le compilateur lui-même, puis les racines
        // Java de la résolution jointe (le motif de makeJvmIncrementally :
        // javaSourceRoots reçoit les chemins, jamais des positionnels) et le
        // NOM DE MODULE — le runner l'exige (KGP y met le chemin de tâche).
        Object arguments = KotlinCompiler.parseCompilerArguments(argsCli);
        Class.forName(
                "org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments")
                .getMethod("setJavaSourceRoots", String[].class)
                .invoke(arguments, (Object) sourcesJava.stream()
                        .map(Path::toString).toArray(String[]::new));

        // Le rapporteur : les itérations du runner y sont dites — c'est le
        // compteur de fichiers recompilés, la vérité du passage. Le premier
        // build du runner émet DEUX itérations (initialisation puis
        // compilation) : les fichiers sont comptés UN SEUL fois (ensemble).
        java.util.Set<java.io.File> recompiledFiles =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        Object reporter = Proxy.newProxyInstance(
                KotlinIncremental.class.getClassLoader(),
                new Class<?>[] {Class.forName(
                        "org.jetbrains.kotlin.build.report.ICReporter")},
                (proxy, method, args) -> {
                    if ("reportCompileIteration".equals(method.getName())
                            && args != null && args.length == 3) {
                        if (args[1] instanceof Collection<?> collection) {
                            @SuppressWarnings("unchecked")
                            Collection<? extends java.io.File> files =
                                    (Collection<? extends java.io.File>) collection;
                            recompiledFiles.addAll(files);
                        }
                        return null;
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if ("toString".equals(method.getName())) {
                        return "ICReporter";
                    }
                    return null;
                });
        Object metrics = Class.forName(
                "org.jetbrains.kotlin.build.report.metrics.DoNothingBuildMetricsReporter")
                .getField("INSTANCE").get(null);
        Object buildReporter = Class.forName(
                "org.jetbrains.kotlin.build.report.BuildReporter")
                .getConstructor(
                        Class.forName("org.jetbrains.kotlin.build.report.ICReporter"),
                        Class.forName("org.jetbrains.kotlin.build.report.metrics.BuildMetricsReporter"))
                .newInstance(reporter, metrics);
        // Le suivi de classpath du runner : « IncrementalRun sans changement »
        // — le CONTRAT du moteur est exactement ça (l'empreinte de contexte
        // invalide les caches quand le classpath bouge : le runner ne voit
        // JAMAIS un classpath changé en cours d'incrémental). Le fichier
        // « shrunk » du build précédent vit dans le répertoire des caches
        // (le runner y écrit le sien : le cycle se referme tout seul).
        Object snapshotFiles = Class.forName(
                "org.jetbrains.kotlin.incremental.ClasspathSnapshotFiles")
                .getConstructor(List.class, java.io.File.class)
                .newInstance(List.of(), cachesDir.toFile());
        Object classpathChanges = Class.forName(
                "org.jetbrains.kotlin.incremental.ClasspathChanges$ClasspathSnapshotEnabled$IncrementalRun$NoChanges")
                .getConstructor(Class.forName(
                        "org.jetbrains.kotlin.incremental.ClasspathSnapshotFiles"))
                .newInstance(snapshotFiles);
        Object features = Class.forName(
                "org.jetbrains.kotlin.incremental.IncrementalCompilationFeatures")
                .getDeclaredConstructor().newInstance();

        // Le runner FIR (K2) : mêmes paramètres que makeJvmIncrementally en
        // 2.2.10 — le répertoire de TRAVAIL (où le runner pose ses caches
        // « caches-jvm » et son historique), la collection de SORTIES (le
        // runner vérifie qu'elle couvre le -d ET le répertoire de travail —
        // c'est la transaction de retrait des classes sales), le suivi de
        // classpath désactivé, les extensions, les options d'IC par défaut.
        Class<?> runnerClazz = Class.forName(
                "org.jetbrains.kotlin.incremental.IncrementalFirJvmCompilerRunner");
        Object runner = runnerClazz.getConstructor(
                java.io.File.class,
                Class.forName("org.jetbrains.kotlin.build.report.BuildReporter"),
                Collection.class,
                Class.forName("org.jetbrains.kotlin.incremental.ClasspathChanges"),
                Set.class,
                Class.forName("org.jetbrains.kotlin.incremental.IncrementalCompilationFeatures")
        ).newInstance(cachesDir.toFile(), buildReporter,
                List.of(outputDir.toFile(), cachesDir.toFile()),
                classpathChanges, EXTENSIONS, features);

        // ChangedFiles.DeterminableFiles.Known(modifiées, supprimées) : le
        // diff calculé par le moteur — Unknown vaudrait reconstruction
        // complète, ToBeComputed exigerait l'historique de Gradle.
        Object changedFiles = Class.forName(
                "org.jetbrains.kotlin.incremental.ChangedFiles$DeterminableFiles$Known")
                .getConstructor(List.class, List.class, boolean.class)
                .newInstance(modifiedFiles, removedFiles, false);

        Object locations = Class.forName(
                "org.jetbrains.kotlin.incremental.storage.FileLocations")
                .getConstructor(java.io.File.class, java.io.File.class)
                .newInstance(rootProject.toFile(), buildDir.toFile());

        Object collector = Proxy.newProxyInstance(
                KotlinIncremental.class.getClassLoader(),
                new Class<?>[] {Class.forName(
                        "org.jetbrains.kotlin.cli.common.messages.MessageCollector")},
                new KotlinCompiler.Collector(sink, texts, EcjCompiler.onArt()));

        Method compile = Class.forName(
                "org.jetbrains.kotlin.incremental.IncrementalCompilerRunner")
                .getMethod("compile", List.class,
                        Class.forName("org.jetbrains.kotlin.cli.common.arguments.CommonCompilerArguments"),
                        Class.forName("org.jetbrains.kotlin.cli.common.messages.MessageCollector"),
                        Class.forName("org.jetbrains.kotlin.incremental.ChangedFiles"),
                        Class.forName("org.jetbrains.kotlin.incremental.storage.FileLocations"));
        Object exitCode = compile.invoke(runner, everything, arguments,
                collector, changedFiles, locations);
        boolean success = exitCode != null
                && "OK".equals(((Enum<?>) exitCode).name());
        List<String> console = new ArrayList<>();
        console.add(texts.kotlincArguments(argsCli.size(),
                exitCode == null ? "?" : ((Enum<?>) exitCode).name()));
        return new Result(new KotlinCompiler.CompileResult(success, console,
                success ? 0 : 1), recompiledFiles.size());
    }
}

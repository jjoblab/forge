package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.text.Texts;
import jo.forge.engine.diag.DiagnosticSink;
import org.eclipse.jdt.core.compiler.CategorizedProblem;
import org.eclipse.jdt.internal.compiler.CompilationResult;
import org.eclipse.jdt.internal.compiler.ICompilerRequestor;
import org.eclipse.jdt.internal.compiler.batch.Main;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Compilateur Java embarqué : ECJ (Eclipse Compiler for Java, EPL-2.0) appelé en
 * processus, sans passer par la ligne de commande ni par une VM séparée.
 *
 * <p>Les diagnostics sont demandés à l'API du compilateur (le point d'extension du
 * frontal par lots, qui remet chaque {@link CategorizedProblem}) et non parsés depuis
 * sa sortie texte — celle-ci dépend de la locale et perd colonne et code machine. Le
 * texte de console n'est conservé que comme journal de secours.</p>
 *
 * <p><b>Politique d'options</b> (consignée dans {@code docs/REFERENCES.md}) :
 * processeurs d'annotations désactivés ({@code -proc:none}, comme le moteur de
 * référence — le support des processeurs est un écart documenté), avertissements
 * coupés ({@code -nowarn}), informations de débogage émises ({@code -g}).
 * {@code --release N} est utilisé quand la machine hôte fournit {@code ct.sym} (JVM de
 * développement) ; sinon repli {@code -source/-target} (ART).</p>
 *
 * <p><b>Aiguillage plate-forme</b> (correctif v0.2.7) : une compilation peut porter
 * une <em>bibliothèque de plate-forme</em> — {@code android.jar} du composant
 * installé. Sur ART elle est OBLIGATOIRE (le runtime ne expose aucune classe lisible
 * par ECJ : sans elle, « The type java.lang.Object cannot be resolved », constat
 * appareil v0.2.6). À un niveau {@code >= 9}, le frontal par lots ne sait PAS
 * l'employer ({@code -bootclasspath} refusé au-delà de 8, pas de {@code --system}
 * pour un jar non modulaire, pas d'image {@code jrt}) : la compilation passe alors
 * par {@link CompilateurSansImage}, le compilateur interne d'ECJ sur un
 * environnement de noms classique. Sur une JVM de bureau, l'absence de plate-forme
 * garde le comportement historique : ECJ emprunte les classes de l'hôte.</p>
 *
 * <p>Annulation : une compilation lancée n'est pas interrompue au milieu — l'appelant
 * vérifie l'annulation avant et après (D-08, points sûrs).</p>
 */
public final class EcjCompiler {

    /** Outil émetteur des diagnostics. */
    public static final String TOOL = "java-compiler";

    /** Options de compilation fixes (politique documentée ci-dessus). */
    private static final List<String> OPTIONS_FIXES = List.of("-proc:none", "-nowarn", "-g");

    /** Options sans {@code -proc:none} : des processeurs d'annotations sont
     * actifs (v0.4.3) — le frontal exécute lui aussi les processeurs. */
    private static final List<String> OPTIONS_FIXED_PROCESSORS = List.of("-nowarn", "-g");

    /** Niveau à partir duquel le frontal par lots refuse un -bootclasspath. */
    private static final int LEVEL_FRONTEND_CLASSIQUE_MAX = 8;

    private EcjCompiler() {
    }

    /**
     * Indique si le moteur tourne sur l'ART d'un appareil Android : le nom de VM
     * d'ART porte encore « Dalvik » et son éditeur « Android ». C'est le seul
     * cas où ECJ ne peut emprunter les classes de la machine hôte.
     *
     * @return {@code true} sur l'ART d'un appareil.
     */
    public static boolean onArt() {
        return onArt(System.getProperty("java.vm.name"), System.getProperty("java.vendor"));
    }

    /**
     * Forme testable de la détection ART (chaînes injectées).
     */
    static boolean onArt(String nameVm, String editor) {
        return (nameVm != null && nameVm.contains("Dalvik"))
                || (editor != null && editor.contains("Android"));
    }

    /**
     * Version du compilateur embarqué (pour les empreintes : recompiler quand l'outil
     * change).
     *
     * @return la version lue du jar, ou la chaîne VIDE (constat §7 : la
     *         version absente ne s'affiche plus — « ECJ inconnue » ne disait
     *         rien, « ECJ » suffit).
     */
    public static String compilerVersion() {
        String version = EcjCompiler.class.getPackage().getImplementationVersion();
        // Rapport appareil v0.4.13 (« ECJ 0.0 », §2.4.8) : le manifeste ne
        // survit pas au dexage — repli à la CONSTANTE (le geste du correctif
        // kotlinc « 0.0 », v0.4.12 §1.4 : la version ne ment jamais).
        return version == null || version.isBlank() ? "3.40.0" : version;
    }

    /**
     * Compile des sources Java vers un répertoire de classes, sans bibliothèque de
     * plate-forme (JVM de bureau : ECJ emprunte les classes de l'hôte ; sur ART,
     * l'échec est immédiat et actionnable).
     *
     * @param sources   fichiers {@code .java} à compiler (au moins un).
     * @param classpath entrées du classpath de compilation (répertoires ou jars).
     * @param outputDir répertoire de sortie des {@code .class} (créé s'il manque).
     * @param release   niveau Java cible.
     * @param sink      puits des diagnostics structurés (erreurs, avertissements).
     * @return le résultat : succès, lignes de console et nombre d'erreurs.
     * @throws IOException si la préparation du répertoire de sortie échoue.
     */
    public static CompileResult compile(List<Path> sources, List<Path> classpath,
                                        Path outputDir, int release, DiagnosticSink sink)
            throws IOException {
        return compile(sources, classpath, List.of(), outputDir, release, sink);
    }

    /**
     * Compile dans la LANGUE du build (protocole 8 — échecs et lignes de
     * console composés par le catalogue).
     *
     * @param sources   fichiers {@code .java} à compiler (au moins un).
     * @param classpath entrées du classpath de compilation.
     * @param outputDir répertoire de sortie des {@code .class}.
     * @param release   niveau Java cible.
     * @param sink      puits des diagnostics structurés.
     * @param texts     le catalogue de la langue du build.
     * @return le résultat : succès, lignes de console et nombre d'erreurs.
     * @throws IOException si la préparation du répertoire de sortie échoue.
     */
    public static CompileResult compile(List<Path> sources, List<Path> classpath,
                                        Path outputDir, int release, DiagnosticSink sink,
                                        Texts texts)
            throws IOException {
        return compile(sources, classpath, List.of(), outputDir, release, sink, texts);
    }

    /**
     * Compile des sources Java vers un répertoire de classes, avec une bibliothèque
     * de plate-forme.
     *
     * <p>Sur ART, la plate-forme ({@code android.jar} du composant installé) est la
     * seule source des classes {@code java.*} : le pipeline la fournit pour tout
     * module. À un niveau {@code >= 9} elle passe par le compilateur interne (le
     * frontal par lots ne sait pas l'employer) ; au niveau 8, le frontal l'accepte
     * sur {@code -bootclasspath}.</p>
     *
     * @param sources    fichiers {@code .java} à compiler (au moins un).
     * @param classpath  entrées du classpath de compilation (répertoires ou jars).
     * @param plateforme bibliothèque de plate-forme (ex. {@code android.jar}),
     *                   vide sur JVM de bureau.
     * @param outputDir  répertoire de sortie des {@code .class} (créé s'il manque).
     * @param release    niveau Java cible.
     * @param sink       puits des diagnostics structurés (erreurs, avertissements).
     * @return le résultat : succès, lignes de console et nombre d'erreurs.
     * @throws IOException si la préparation du répertoire de sortie échoue.
     */
    public static CompileResult compile(List<Path> sources, List<Path> classpath,
                                        List<Path> platform, Path outputDir,
                                        int release, DiagnosticSink sink)
            throws IOException {
        return compile(sources, classpath, platform, outputDir, release, sink, onArt(),
                Texts.FRENCH);
    }

    /**
     * Compile avec plate-forme, dans la LANGUE du build (protocole 8).
     *
     * @param sources    fichiers {@code .java} à compiler.
     * @param classpath  entrées du classpath de compilation.
     * @param platform   bibliothèque de plate-forme (vide sur JVM de bureau).
     * @param outputDir  répertoire de sortie des {@code .class}.
     * @param release    niveau Java cible.
     * @param sink       puits des diagnostics structurés.
     * @param texts      le catalogue de la langue du build.
     * @return le résultat : succès, lignes de console et nombre d'erreurs.
     * @throws IOException si la préparation du répertoire de sortie échoue.
     */
    public static CompileResult compile(List<Path> sources, List<Path> classpath,
                                        List<Path> platform, Path outputDir,
                                        int release, DiagnosticSink sink, Texts texts)
            throws IOException {
        return compile(sources, classpath, platform, outputDir, release, sink, onArt(),
                texts, List.of(), null);
    }

    /**
     * Compile avec processeurs d'annotations (v0.4.3), dans la langue du build.
     *
     * <p>Deux chemins, un même service : sans plate-forme, le frontal par lots
     * reçoit {@code -processorpath}/{@code -s} ; avec plate-forme (android.jar —
     * appareil ou niveau {@code >= 9}), la compilation passe par le compilateur
     * interne où {@link AnnotationProcessing} pose le gestionnaire
     * d'annotations. Les sources générées vivent sous {@code generatedDir}
     * (informatives : elles sont AUSSI compilées en processus, comme javac).</p>
     *
     * @param sources       fichiers {@code .java} à compiler.
     * @param classpath     entrées du classpath de compilation.
     * @param platform      bibliothèque de plate-forme (vide sur JVM de bureau).
     * @param outputDir     répertoire de sortie des {@code .class}.
     * @param release      niveau Java cible.
     * @param sink          puits des diagnostics structurés.
     * @param texts         le catalogue de la langue du build.
     * @param processorPath jars des processeurs d'annotations
     *                      ({@code -processorpath}).
     * @param generatedDir  répertoire des sources générées ({@code -s}).
     * @return le résultat : succès, lignes de console et nombre d'erreurs.
     * @throws IOException si la préparation du répertoire de sortie échoue.
     */
    public static CompileResult compile(List<Path> sources, List<Path> classpath,
                                        List<Path> platform, Path outputDir,
                                        int release, DiagnosticSink sink, Texts texts,
                                        List<Path> processorPath, Path generatedDir)
            throws IOException {
        return compile(sources, classpath, platform, outputDir, release, sink, onArt(),
                texts, processorPath, generatedDir);
    }

    /**
     * Forme testable de la compilation (détection ART injectée).
     */
    static CompileResult compile(List<Path> sources, List<Path> classpath,
                                 List<Path> platform, Path outputDir, int release,
                                 DiagnosticSink sink, boolean onArt, Texts texts)
            throws IOException {
        return compile(sources, classpath, platform, outputDir, release, sink, onArt,
                texts, List.of(), null);
    }

    /**
     * Forme complète et testable : processeurs d'annotations compris.
     */
    static CompileResult compile(List<Path> sources, List<Path> classpath,
                                 List<Path> platform, Path outputDir, int release,
                                 DiagnosticSink sink, boolean onArt, Texts texts,
                                 List<Path> processorPath, Path generatedDir)
            throws IOException {
        Files.createDirectories(outputDir);
        if (sources.isEmpty()) {
            return new CompileResult(true, List.of(
                    texts.ecjNoSources()), 0);
        }

        if (platform.isEmpty()) {
            if (!onArt) {
                return compilerPerFrontend(sources, classpath, List.of(),
                        outputDir, release, sink, processorPath, generatedDir);
            }
            // Sur ART sans plate-forme, ne laissons pas trente diagnostics
            // « cannot be resolved » noyer la cause : un échec net, actionnable.
            String message = texts.ecjNoPlatformLibrary();
            sink.report(Diagnostic.error(TOOL, message));
            return new CompileResult(false, List.of(
                    texts.ecjError() + message), 1);
        }

        if (release > LEVEL_FRONTEND_CLASSIQUE_MAX) {
            // Le frontal par lots ne sait pas employer android.jar au-delà de
            // Java 8 : compilateur interne, environnement classique — où les
            // processeurs d'annotations s'exécutent aussi (v0.4.3).
            List<Path> libraries = new ArrayList<>(platform);
            libraries.addAll(classpath);
            return HeadlessCompiler.compiler(sources, libraries,
                    outputDir, release, sink, texts, processorPath, generatedDir);
        }
        return compilerPerFrontend(sources, classpath, platform,
                outputDir, release, sink, processorPath, generatedDir);
    }

    /**
     * Passe par le frontal par lots d'ECJ (chemin historique) : {@code --release}
     * quand la machine fournit {@code ct.sym}, sinon {@code -source/-target} ;
     * {@code -bootclasspath} seulement pour une plate-forme au niveau 8.
     */
    private static CompileResult compilerPerFrontend(List<Path> sources,
                                                    List<Path> classpath,
                                                    List<Path> platform,
                                                    Path outputDir, int release,
                                                    DiagnosticSink sink,
                                                    List<Path> processorPath,
                                                    Path generatedDir) throws IOException {
        List<String> args = new ArrayList<>();
        if (platform.isEmpty() && releaseAvailable()) {
            args.add("--release");
            args.add(Integer.toString(release));
        } else {
            args.add("-source");
            args.add(Integer.toString(release));
            args.add("-target");
            args.add(Integer.toString(release));
        }
        // v0.4.3 : avec des processeurs d'annotations, PAS de -proc:none — le
        // frontal découvre et exécute les processeurs du -processorpath, comme
        // javac ; les sources générées vivent sous -s.
        args.addAll(processorPath.isEmpty()
                ? OPTIONS_FIXES : OPTIONS_FIXED_PROCESSORS);
        args.add("-d");
        args.add(outputDir.toString());
        if (!processorPath.isEmpty()) {
            args.add("-processorpath");
            args.add(String.join(File.pathSeparator,
                    processorPath.stream().map(Path::toString).toList()));
            if (generatedDir != null) {
                java.nio.file.Files.createDirectories(generatedDir);
                args.add("-s");
                args.add(generatedDir.toString());
            }
        }
        if (!platform.isEmpty()) {
            args.add("-bootclasspath");
            args.add(String.join(File.pathSeparator,
                    platform.stream().map(Path::toString).toList()));
        }
        if (!classpath.isEmpty()) {
            args.add("-classpath");
            args.add(String.join(File.pathSeparator,
                    classpath.stream().map(Path::toString).toList()));
        }
        sources.forEach(source -> args.add(source.toString()));

        StringWriter exited = new StringWriter();
        StringWriter errors = new StringWriter();
        CapturingMain main = new CapturingMain(new PrintWriter(exited, true),
                new PrintWriter(errors, true), sink);
        boolean success;
        try {
            success = main.compile(args.toArray(new String[0]));
        } catch (RuntimeException e) {
            // Le frontal peut échouer avant toute unité compilée (argument invalide) :
            // le texte d'erreur devient un diagnostic non localisé.
            sink.report(Diagnostic.error(TOOL,
                    "le compilateur a échoué avant de démarrer : " + e.getMessage()));
            success = false;
        }
        List<String> console = new ArrayList<>();
        for (String line : errors.toString().lines().toList()) {
            if (!line.isBlank()) {
                console.add(line);
            }
        }
        for (String line : exited.toString().lines().toList()) {
            if (!line.isBlank()) {
                console.add(line);
            }
        }
        return new CompileResult(success, console, main.errorsCounted(),
                success ? associationParSourceFrontal(sources, outputDir)
                        : java.util.Map.of());
    }

    /**
     * L'association source→classes du chemin du FRONTAL PAR LOTS (chantier 2)
     * : ce frontal ne traverse pas notre requestor, l'attribut
     * {@code SourceFile} des classes produites est la trace du fichier qui
     * les a faites — « Sujet.java » avec le paquet de la classe donne
     * {@code demo/Sujet.java}, cherché par FIN de chemin parmi les sources
     * (la convention de placement de Java). Une classe dont la clé ne
     * correspond à AUCUNE source (fichier hors convention) reste non
     * associée : l'état incrémental ne s'écrira pas (la tâche exige une
     * association COMPLÈTE) — le complet honnête, jamais un résultat faux.
     */
    private static Map<String, List<String>> associationParSourceFrontal(
            List<Path> sources, Path outputDir) {
        Map<String, List<String>> association = new java.util.LinkedHashMap<>();
        List<Path> produites;
        try (var walk = Files.walk(outputDir)) {
            produites = walk.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().endsWith(".class"))
                    .sorted()
                    .toList();
        } catch (IOException unreadable) {
            return java.util.Map.of(); // Sortie illisible : pas d'association.
        }
        for (Path className : produites) {
            try {
                BytecodeAnalysis.Analysis analysis = BytecodeAnalysis.read(className);
                if (analysis.fichierSource() == null
                        || analysis.fichierSource().isEmpty()) {
                    continue;
                }
                String internalName = analysis.className();
                int dollar = internalName.indexOf('$');
                String topLevel = dollar > 0
                        ? internalName.substring(0, dollar) : internalName;
                int slash = topLevel.lastIndexOf('/');
                String pkg = slash > 0 ? topLevel.substring(0, slash)
                        : "";
                String relativeKey = (pkg.isEmpty() ? ""
                        : pkg + "/") + analysis.fichierSource();
                for (Path source : sources) {
                    String path = source.toAbsolutePath().normalize()
                            .toString().replace('\\', '/');
                    if (path.endsWith(relativeKey)) {
                        association.computeIfAbsent(source.toAbsolutePath()
                                .normalize().toString(), key -> new ArrayList<>())
                                .add(internalName);
                        break;
                    }
                }
            } catch (IOException unreadable) {
                // Une classe illisible : elle ne sera pas associée — l'état
                // exigera l'association complète et ne s'écrira pas.
            }
        }
        return association;
    }

    /**
     * Indique si {@code --release} est utilisable : la machine hôte fournit
     * {@code ct.sym} (JVM de développement ; jamais sur ART).
     *
     * @return {@code true} si l'option doit être employée.
     */
    private static boolean releaseAvailable() {
        String javaHome = System.getProperty("java.home");
        return javaHome != null
                && Files.isRegularFile(Path.of(javaHome, "lib", "ct.sym"));
    }

    /**
     * Résultat d'une compilation. Les {@code classesBySource} (chantier 2)
     * disent quelle source a produit quelles classes — l'association vient du
     * COMPILATEUR (le requestor ECJ), pas d'une heuristique de nom : un
     * fichier peut définir plusieurs classes de premier niveau.
     */
    public record CompileResult(boolean success, List<String> consoleLines,
                                int errorCount,
                                java.util.Map<String, java.util.List<String>> classesBySource) {

        /** Le résultat historique (sans association — repli complet). */
        public CompileResult(boolean success, List<String> consoleLines,
                             int errorCount) {
            this(success, consoleLines, errorCount, java.util.Map.of());
        }
    }

    /**
     * Convertit un problème ECJ en diagnostic Forge : sévérité, fichier, ligne,
     * colonne (recalculée des positions de fin de ligne, absentes de l'API du
     * problème), code machine et outil.
     *
     * @param problème  le problème rendu par ECJ.
     * @param résultat  le résultat de compilation porteur (positions de lignes).
     * @return le diagnostic structuré.
     */
    static Diagnostic toDiagnostic(CategorizedProblem problem,
                                     CompilationResult result) {
        jo.forge.api.BuildEvent.Severity severity = problem.isError()
                ? jo.forge.api.BuildEvent.Severity.ERROR
                : problem.isWarning()
                ? jo.forge.api.BuildEvent.Severity.WARNING
                : jo.forge.api.BuildEvent.Severity.INFO;
        String file = new String(problem.getOriginatingFileName());
        int line = Math.max(0, problem.getSourceLineNumber());
        int column = columnOf(problem, result);
        String code = "ecj:" + problem.getID();
        return new Diagnostic(severity, file, line, column, code,
                problem.getMessage(), TOOL);
    }

    /**
     * Colonne 1-based du début du problème, recalculée : l'API ne donne que l'offset
     * absolu du caractère fautif et les positions de fin de chaque ligne.
     */
    private static int columnOf(CategorizedProblem problem, CompilationResult result) {
        int[] endsOfLine = result.getLineSeparatorPositions();
        int line = problem.getSourceLineNumber();
        int start = problem.getSourceStart();
        if (line <= 0 || start < 0) {
            return 0;
        }
        int startOfLine;
        if (endsOfLine == null || endsOfLine.length == 0) {
            startOfLine = 0; // Document sans séparateur : une seule ligne.
        } else if (line == 1) {
            startOfLine = 0;
        } else if (line - 2 < endsOfLine.length) {
            startOfLine = endsOfLine[line - 2] + 1;
        } else {
            return 0;
        }
        return Math.max(1, start - startOfLine + 1);
    }

    /**
     * Frontal par lots d'ECJ, câblé pour observer chaque résultat de compilation : le
     * délégué fait le vrai travail (écriture des {@code .class}, rapport), nous ne
     * faisons que relever les problèmes portés par l'API et compter les erreurs.
     */
    private static final class CapturingMain extends Main {

        private final DiagnosticSink sink;
        private int errors;

        CapturingMain(PrintWriter out, PrintWriter err, DiagnosticSink sink) {
            super(out, err, false);
            this.sink = sink;
        }

        /** Nombre d'erreurs relevées pendant le passage. */
        int errorsCounted() {
            return errors;
        }

        /**
         * v0.4.3 : les problèmes des processeurs d'annotations (messager) passent
         * par ici, pas par le requêteur — chaque message devient un diagnostic
         * structuré ET reste dans la console du frontal.
         */
        @Override
        public void addExtraProblems(CategorizedProblem problem) {
            if (problem != null) {
                if (problem.isError()) {
                    errors++;
                }
                sink.report(toDiagnosticWithoutResult(problem));
            }
            super.addExtraProblems(problem);
        }

        /**
         * Un diagnostic sans résultat porteur : le messager d'apt ne fournit ni
         * positions de fins de lignes ni contexte — la colonne reste 0, la
         * sévérité et la localisation sont exactes. Un message SANS élément
         * (global) n'a pas de fichier : la forme sans fichier du diagnostic.
         */
        private static Diagnostic toDiagnosticWithoutResult(CategorizedProblem problem) {
            jo.forge.api.BuildEvent.Severity severity = problem.isError()
                    ? jo.forge.api.BuildEvent.Severity.ERROR
                    : problem.isWarning()
                    ? jo.forge.api.BuildEvent.Severity.WARNING
                    : jo.forge.api.BuildEvent.Severity.INFO;
            if (problem.getOriginatingFileName() == null) {
                return new Diagnostic(severity, "", 0, 0,
                        "ecj:" + problem.getID(), problem.getMessage(), TOOL);
            }
            String file = new String(problem.getOriginatingFileName());
            return new Diagnostic(severity, file,
                    Math.max(0, problem.getSourceLineNumber()), 0,
                    "ecj:" + problem.getID(), problem.getMessage(), TOOL);
        }

        @Override
        public ICompilerRequestor getBatchRequestor() {
            ICompilerRequestor delegate = super.getBatchRequestor();
            return result -> {
                if (result != null) {
                    // getAllProblems() rend null quand tout est propre.
                    CategorizedProblem[] problems = result.getAllProblems();
                    if (problems != null) {
                        for (CategorizedProblem problem : problems) {
                            if (problem != null) {
                                if (problem.isError()) {
                                    errors++;
                                }
                                sink.report(toDiagnostic(problem, result));
                            }
                        }
                    }
                }
                delegate.acceptResult(result);
            };
        }
    }
}

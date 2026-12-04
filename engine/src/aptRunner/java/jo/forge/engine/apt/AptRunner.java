package jo.forge.engine.apt;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import org.eclipse.jdt.internal.compiler.Compiler;
import org.eclipse.jdt.internal.compiler.apt.dispatch.AptProblem;
import org.eclipse.jdt.internal.compiler.apt.dispatch.BaseAnnotationProcessorManager;
import org.eclipse.jdt.internal.compiler.apt.dispatch.BaseMessagerImpl;
import org.eclipse.jdt.internal.compiler.apt.dispatch.BatchProcessingEnvImpl;
import org.eclipse.jdt.internal.compiler.apt.dispatch.ProcessorInfo;
import org.eclipse.jdt.internal.compiler.batch.Main;
import org.eclipse.jdt.internal.compiler.problem.AbortCompilation;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.ServiceLoader;

/**
 * LE passeur d'apt : l'exécution des processeurs d'annotations sur le
 * compilateur INTERNE d'ECJ (v0.4.3) — {@code annotationProcessor}.
 *
 * <p><b>Pourquoi ce code vit dans un jar-ressource</b> ({@code /apt-runner.jar},
 * le motif du composant compilateur Kotlin) : il référence
 * {@code javax.annotation.processing}, {@code javax.lang.model} et
 * {@code javax.tools} — l'API {@code java.compiler} du JDK, ABSENTE du runtime
 * Android (l'audit de surface ART le refuse dans les classes du moteur, à
 * juste titre : un build appareil mourrait de « Failed resolution of:
 * Ljavax/annotation/processing/Processor; »). Le moteur n'y touche que PAR
 * RÉFLEXION, après un précontrôle honnête : sur l'appareil, le build échoue
 * d'un message qui dit la limite, jamais d'une classe introuvable ; sur la
 * JVM de développement, ce jar se charge et l'apt s'exécute pour de vrai.</p>
 *
 * <p>Le reste de la conception vit dans
 * {@code jo.forge.engine.pipeline.java.AnnotationProcessing} (côté moteur).</p>
 */
public final class AptRunner {

    private AptRunner() {
    }

    /** L'outil émetteur des diagnostics des processeurs. */
    public static final String TOOL = "annotation-processor";

    /**
     * Pose le gestionnaire d'annotations sur le compilateur interne : à
     * appeler AVANT {@code compile()}, quand le module déclare des
     * processeurs.
     *
     * @param compiler      le compilateur interne (celui qui va compiler).
     * @param processorPath jars du chemin de processeurs (résolus par Maven).
     * @param generatedDir  répertoire des sources générées ({@code -s}).
     * @param classesDir    répertoire des classes ({@code -d} — certains
     *                      processeurs y écrivent des ressources).
     * @param console       lignes de console du build (découvertes, messages).
     * @param sink          puits des diagnostics structurés.
     */
    public static void run(Compiler compiler, List<Path> processorPath,
                           Path generatedDir, Path classesDir, List<String> console,
                           DiagnosticSink sink) {
        Manager manager = new Manager(processorPath, compiler, console, sink);
        StringWriter quiet = new StringWriter();
        manager.setOut(new PrintWriter(quiet, true));
        manager.setErr(new PrintWriter(quiet, true));
        manager.configure(null, new String[]{
                "-s", generatedDir.toString(),
                "-d", classesDir.toString(),
                "-encoding", "UTF-8"});
        compiler.annotationProcessorManager = manager;
    }

    /**
     * Le gestionnaire : découverte par {@link ServiceLoader}, tours délégués à
     * la plomberie d'ECJ ({@code BaseAnnotationProcessorManager} orchestre le
     * {@code RoundDispatcher}).
     */
    private static final class Manager extends BaseAnnotationProcessorManager {

        private final List<Path> processorPath;
        private final Compiler compiler;
        private final List<String> console;
        private final DiagnosticSink sink;
        private ServiceLoader<javax.annotation.processing.Processor> loader;
        private Iterator<javax.annotation.processing.Processor> pending;

        Manager(List<Path> processorPath, Compiler compiler, List<String> console,
                DiagnosticSink sink) {
            this.processorPath = List.copyOf(processorPath);
            this.compiler = compiler;
            this.console = console;
            this.sink = sink;
        }

        @Override
        public void configure(Object unused, String[] args) {
            // Le Main n'est qu'un porte-valeurs : la version 3.36 de
            // BatchProcessingEnvImpl n'y lit que la locale et l'encodage — il
            // n'est JAMAIS compilé avec (son batchCompiler reste null, et
            // l'environnement se relie aussitôt au VRAI compilateur).
            Main holder = new Main(new PrintWriter(new StringWriter(), true),
                    new PrintWriter(new StringWriter(), true), false);
            Environment environment = new Environment(this, holder, args,
                    compiler, console, sink);
            this._processingEnv = environment;
        }

        @Override
        public ProcessorInfo discoverNextProcessor() {
            if (loader == null) {
                // Isolement DÉLIBÉRÉ : le chargeur ne voit QUE les jars des
                // processeurs et la plate-forme (où vit l'API
                // javax.annotation.processing) — JAMAIS le classpath du moteur
                // ni celui de l'hôte. Le compilateur Kotlin embarqué porte
                // lui-même un service (javaslang.match.PatternsProcessor, un
                // tisseur de bytecode) : avec le classpath hôte pour parent,
                // la découverte l'exécutait sur les unités générées et
                // échouait (« SANITY CHECK: Invalid opcode », mesuré en
                // construisant l'exemple application-moderne).
                loader = ServiceLoader.load(
                        javax.annotation.processing.Processor.class,
                        new URLClassLoader(urlsOf(processorPath),
                                ClassLoader.getPlatformClassLoader()));
                pending = loader.iterator();
            }
            while (pending.hasNext()) {
                javax.annotation.processing.Processor processor = pending.next();
                processor.init(_processingEnv);
                ProcessorInfo info = new ProcessorInfo(processor);
                _processors.add(info);
                console.add(processor.getClass().getName());
                return info;
            }
            return null;
        }

        @Override
        public void reportProcessorException(
                javax.annotation.processing.Processor processor, Exception e) {
            // Un processeur qui échoue arrête la compilation avec sa cause —
            // jamais un échec silencieux.
            throw new AbortCompilation(null, e);
        }

        @Override
        public void setProcessors(Object[] processors) {
            throw new UnsupportedOperationException(
                    "setProcessors hors frontal n'est pas livré");
        }

        /** Les URLs du chemin de processeurs (l'échec d'URL est un bug du code). */
        private static URL[] urlsOf(List<Path> processorPath) {
            List<URL> urls = new ArrayList<>();
            for (Path jar : processorPath) {
                try {
                    urls.add(jar.toUri().toURL());
                } catch (MalformedURLException invalid) {
                    throw new IllegalStateException("URL de processeur invalide : "
                            + jar, invalid);
                }
            }
            return urls.toArray(new URL[0]);
        }
    }

    /**
     * L'environnement : {@link BatchProcessingEnvImpl} — son gestionnaire de
     * fichiers reçoit {@code -s}/{@code -d} des arguments — RÉLIÉ au
     * compilateur interne ({@code _compiler}) : le modèle d'éléments
     * (getTypeElement, liaisons des annotations générées) doit lire LES
     * liaisons du vrai compilateur, pas celles d'un frontal jamais exécuté.
     */
    private static final class Environment extends BatchProcessingEnvImpl {

        Environment(Manager manager, Main holder, String[] args, Compiler compiler,
                    List<String> console, DiagnosticSink sink) {
            super(manager, holder, args);
            this._compiler = compiler;
            this._messager = new Reporter(this, console, sink);
        }
    }

    /**
     * Le messager : chaque message de processeur devient une ligne de console
     * et un diagnostic structuré ({@code annotation-processor:fichier:ligne:colonne}).
     * Une erreur pose le drapeau d'erreur de l'environnement — le build
     * échoue, exactement comme javac.
     */
    private static final class Reporter extends BaseMessagerImpl
            implements javax.annotation.processing.Messager {

        private final BatchProcessingEnvImpl environment;
        private final List<String> console;
        private final DiagnosticSink sink;

        Reporter(BatchProcessingEnvImpl environment, List<String> console,
                 DiagnosticSink sink) {
            this.environment = environment;
            this.console = console;
            this.sink = sink;
        }

        @Override
        public void printMessage(javax.tools.Diagnostic.Kind kind, CharSequence msg) {
            printMessage(kind, msg, null, null, null);
        }

        @Override
        public void printMessage(javax.tools.Diagnostic.Kind kind, CharSequence msg,
                                 javax.lang.model.element.Element e) {
            printMessage(kind, msg, e, null, null);
        }

        @Override
        public void printMessage(javax.tools.Diagnostic.Kind kind, CharSequence msg,
                                 javax.lang.model.element.Element e,
                                 javax.lang.model.element.AnnotationMirror a) {
            printMessage(kind, msg, e, a, null);
        }

        @Override
        public void printMessage(javax.tools.Diagnostic.Kind kind, CharSequence msg,
                                 javax.lang.model.element.Element e,
                                 javax.lang.model.element.AnnotationMirror a,
                                 javax.lang.model.element.AnnotationValue v) {
            if (kind == javax.tools.Diagnostic.Kind.ERROR) {
                environment.setErrorRaised(true);
            }
            AptProblem problem = BaseMessagerImpl.createProblem(kind, msg, e, a, v);
            String location = "";
            String file = "";
            int line = 0;
            int column = 0;
            if (problem != null && problem.getOriginatingFileName() != null) {
                file = new String(problem.getOriginatingFileName());
                line = Math.max(0, problem.getSourceLineNumber());
                column = Math.max(0, problem.getSourceColumnNumber());
                location = Path.of(file).getFileName() + ":" + line + ":" + column
                        + " — ";
            }
            console.add(kind + ": " + location + msg);
            jo.forge.api.BuildEvent.Severity severity =
                    kind == javax.tools.Diagnostic.Kind.ERROR
                            ? jo.forge.api.BuildEvent.Severity.ERROR
                            : jo.forge.api.BuildEvent.Severity.WARNING;
            sink.report(new Diagnostic(severity, file, line, column, TOOL + ":"
                    + kind, String.valueOf(msg), TOOL));
        }
    }

    /**
     * Compte les sources générées d'un répertoire (le journal du build le
     * dit — « ce que la tâche a fait »). Le répertoire peut être absent :
     * aucun processeur n'a rien généré.
     */
    public static int countGenerated(Path generatedDir) throws IOException {
        if (!Files.isDirectory(generatedDir)) {
            return 0;
        }
        try (var walk = Files.walk(generatedDir)) {
            return (int) walk.filter(Files::isRegularFile).count();
        }
    }
}

package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * La compilation interne d'ECJ dans un PROCESSUS ENFANT {@code app_process} à
 * tas dédié (v0.4.7, rapport appareil v0.4.6 : OOM au parsing dans un tas de
 * 256 Mo, 47 sources et 62 bibliothèques).
 *
 * <p><b>Pourquoi un enfant</b> : le compilateur interne retient chaque
 * {@code ClassFileReader} consulté dans son {@code LookupEnvironment} — un
 * module réel ne tient pas dans le tas réduit du mode basse mémoire (256 Mo),
 * et le moteur NE PEUT PAS agrandir son propre tas après son lancement. La
 * compilation part donc dans un {@code app_process} frais, même CLASSPATH, tas
 * entier qui meurt avec elle : le motif du composant aapt2 (processus dédié,
 * mémoire isolée), appliqué au compilateur hôte. L'atelier garde son tas pour
 * le reste (résolution, dexage borné par bibliothèque).</p>
 *
 * <p><b>Le protocole est un fichier, pas des arguments</b> : un module réel
 * dépasse la ligne de commande (47 sources + 62 bibliothèques). Le parent
 * écrit un fichier d'arguments à côté des classes, lance l'enfant, l'enfant
 * écrit un fichier de résultat (succès, erreurs, console, diagnostics) et
 * meurt. Repli honnête : hors ART (JVM de bureau, CI) ou lancement impossible,
 * {@link #compiler} rend {@code null} et l'appelant compile dans SON
 * processus. Un enfant qui a TOURNÉ puis planté par manque de mémoire n'a pas
 * droit au repli — il avait un tas au moins aussi grand, recompiler en
 * interne ne ferait que brûler des minutes pour échouer pareil : l'échec est
 * rapporté tel quel, avec la queue de sa sortie d'erreurs.</p>
 *
 * <p><b>Sûr sur ART (API 28)</b> : lecture par {@code BufferedReader} (jamais
 * {@code Files.readString}, API 33+) ; le parent draine les sorties de
 * l'enfant en arrière-plan (un tampon plein bloquerait l'enfant — motif
 * aapt2) ; l'annulation du build détruit l'orphelin.</p>
 */
public final class HeadlessCompilerFork {

    private static final String APP_PROCESS = "/system/bin/app_process";
    private static final String MARKER_ARGS = "forge-ecj-args 1";
    private static final String MARKER_RESULT = "forge-ecj-result 1";
    private static final String FILE_ARGS = "forge-ecj-fork-args.txt";
    private static final String FILE_RESULT = "forge-ecj-fork-result.txt";

    /**
     * La marque de l'enfant : posée par {@link #main}, lue par
     * {@link #compiler} — l'enfant ne REfourche JAMAIS (sinon la chaîne
     * de processus ne finirait pas).
     */
    static final String MARK_CHILD = "forge.ecj.fork.child";

    private HeadlessCompilerFork() {
    }

    /**
     * Compile dans un processus enfant si possible.
     *
     * @return le résultat de l'enfant, ou {@code null} pour dire à l'appelant
     *         de compiler dans son propre processus (repli).
     */
    static EcjCompiler.CompileResult compiler(List<Path> sources, List<Path> libraries,
                                               Path exited, int release,
                                               DiagnosticSink sink, Texts texts,
                                               List<Path> processorPath,
                                               Path generatedDir) throws IOException {
        if (!EcjCompiler.onArt()) {
            // JVM de bureau ou CI : le passage interne suffit (et reste
            // testable).
            return null;
        }
        if (System.getProperty(MARK_CHILD) != null) {
            // L'enfant lui-même : il compile en interne, jamais de chaîne.
            return null;
        }
        String classpath = System.getProperty("java.class.path");
        if (classpath == null || classpath.isBlank()) {
            // CLASSPATH inconnu : impossible de relancer les mêmes classes.
            return null;
        }
        Path fileArgs = exited.resolve(FILE_ARGS);
        Path fileResult = exited.resolve(FILE_RESULT);
        Files.deleteIfExists(fileArgs);
        Files.deleteIfExists(fileResult);
        writeArgs(fileArgs, sources, libraries, exited, release, texts,
                processorPath, generatedDir);

        Process child;
        try {
            ProcessBuilder builder = new ProcessBuilder(APP_PROCESS,
                    "-Xmx" + heapMbChild(Runtime.getRuntime().maxMemory()) + "m", "/",
                    HeadlessCompilerFork.class.getName(), fileArgs.toString());
            // Le CLASSPATH explicite (miroir du lancement de la coquille) :
            // l'enfant doit voir EXACTEMENT les classes du parent.
            builder.environment().put("CLASSPATH", classpath);
            builder.redirectErrorStream(false);
            child = builder.start();
        } catch (IOException impossibleToLaunch) {
            return null;
        }
        List<String> errors = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        // Lecteurs en arrière-plan : sans eux, un tampon plein bloquerait
        // l'enfant (motif aapt2). La sortie standard est ignorée mais drainée.
        Thread readErrors = read(child.getErrorStream(), errors);
        Thread readExited = read(child.getInputStream(), ignored);
        readErrors.start();
        readExited.start();
        int exit;
        try {
            exit = child.waitFor();
        } catch (InterruptedException cancellation) {
            // Pas d'orphelin (D-08) : l'enfant meurt avec le build ; le
            // fanion restauré, le passage interne verra l'annulation comme
            // il la voit aujourd'hui.
            child.destroyForcibly();
            Thread.currentThread().interrupt();
            return null;
        }
        waitQuietly(readErrors);
        waitQuietly(readExited);
        Files.deleteIfExists(fileArgs);
        if (exit == 0 && Files.isRegularFile(fileResult)) {
            ForkResult result = readResult(fileResult);
            if (result != null) {
                for (Diagnostic diagnostic : result.diagnostics) {
                    sink.report(diagnostic);
                }
                return new EcjCompiler.CompileResult(result.success,
                        result.consoleLines, result.errors);
            }
        }
        Files.deleteIfExists(fileResult);
        if (exit != 0 && saysOutOfMemory(errors)) {
            // L'enfant avait au moins le tas du parent : recompiler en interne
            // échouerait pareil pour le double du temps. Rapport franc.
            String detail = tail(errors, 4);
            String message = texts.ecjForkCrashed(detail);
            sink.report(Diagnostic.error(EcjCompiler.TOOL, message));
            return new EcjCompiler.CompileResult(false,
                    List.of(texts.ecjError() + message), 1);
        }
        // Lancement ou exécution impossible (pas un manque de mémoire) :
        // avertissement franc, puis repli dans le processus du moteur.
        sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0, null,
                texts.ecjForkFallback(exit == 0 ? "no result" : "exit " + exit),
                EcjCompiler.TOOL));
        return null;
    }

    /**
     * Le tas de l'enfant : au moins 512 Mo, sinon le tas du parent — le
     * compilateur reçoit un tas ENTIER qui meurt avec lui.
     */
    static int heapMbChild(long maxMemoryBytes) {
        long mb = maxMemoryBytes / (1024 * 1024);
        return (int) Math.max(512, mb);
    }

    /**
     * L'enfant : lit le fichier d'arguments, compile par le passage interne,
     * écrit le fichier de résultat, meurt. Toute sortie non nulle est une
     * panne franche (la pile part sur la sortie d'erreurs, le parent la
     * rapporte).
     */
    public static void main(String[] args) {
        // La marque d'enfant AVANT tout : ce processus compile en interne,
        // il ne re-fourche pas.
        System.setProperty(MARK_CHILD, "1");
        try {
            ForkArgs parsed = readArgs(Path.of(args[0]));
            List<Diagnostic> diagnostics = new ArrayList<>();
            EcjCompiler.CompileResult result = HeadlessCompiler.compiler(
                    parsed.sources, parsed.libraries, parsed.exited, parsed.release,
                    diagnostics::add, parsed.texts,
                    parsed.processorPath, parsed.generatedDir);
            writeResult(Path.of(args[0]).resolveSibling(FILE_RESULT),
                    result.success(), result.consoleLines(), result.errorCount(),
                    diagnostics);
            System.exit(0);
        } catch (Throwable severe) {
            severe.printStackTrace(System.err);
            System.exit(2);
        }
    }

    // ---- Le fichier d'arguments --------------------------------------------

    /** Les arguments sérialisés pour l'enfant. */
    record ForkArgs(List<Path> sources, List<Path> libraries, Path exited,
                    int release, Texts texts, List<Path> processorPath,
                    Path generatedDir) {
    }

    static void writeArgs(Path file, List<Path> sources, List<Path> libraries,
                                  Path exited, int release, Texts texts,
                                  List<Path> processorPath, Path generatedDir)
            throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(file,
                StandardCharsets.UTF_8)) {
            writer.write(MARKER_ARGS);
            writer.newLine();
            writer.write("release " + release);
            writer.newLine();
            writer.write("texts " + texts.name());
            writer.newLine();
            writer.write("out " + absolute(exited));
            writer.newLine();
            writer.write("generated " + (generatedDir == null ? "-" : absolute(generatedDir)));
            writer.newLine();
            for (Path source : sources) {
                writer.write("src " + absolute(source));
                writer.newLine();
            }
            for (Path library : libraries) {
                writer.write("lib " + absolute(library));
                writer.newLine();
            }
            for (Path processor : processorPath) {
                writer.write("processor " + absolute(processor));
                writer.newLine();
            }
        }
    }

    static ForkArgs readArgs(Path file) throws IOException {
        List<Path> sources = new ArrayList<>();
        List<Path> libraries = new ArrayList<>();
        List<Path> processorPath = new ArrayList<>();
        int release = 17;
        Texts texts = Texts.FRENCH;
        Path exited = null;
        Path generatedDir = null;
        try (BufferedReader reader = Files.newBufferedReader(file,
                StandardCharsets.UTF_8)) {
            String marker = reader.readLine();
            if (!MARKER_ARGS.equals(marker)) {
                throw new IOException("marqueur inattendu : " + marker);
            }
            String line;
            while ((line = reader.readLine()) != null) {
                int space = line.indexOf(' ');
                if (space < 0) {
                    continue;
                }
                String key = line.substring(0, space);
                String value = unescape(line.substring(space + 1));
                switch (key) {
                    case "release" -> release = Integer.parseInt(value);
                    case "texts" -> texts = Texts.valueOf(value);
                    case "out" -> exited = Path.of(value);
                    case "generated" -> generatedDir =
                            "-".equals(value) ? null : Path.of(value);
                    case "src" -> sources.add(Path.of(value));
                    case "lib" -> libraries.add(Path.of(value));
                    case "processor" -> processorPath.add(Path.of(value));
                    default -> {
                        // Clé inconnue : ignorée (l'enfant d'aujourd'hui lit
                        // les fichiers d'un parent de demain).
                    }
                }
            }
        }
        if (exited == null || sources.isEmpty()) {
            throw new IOException("arguments incomplets : exited=" + exited
                    + ", sources=" + sources.size());
        }
        return new ForkArgs(sources, libraries, exited, release, texts,
                processorPath, generatedDir);
    }

    // ---- Le fichier de résultat --------------------------------------------

    /** Le résultat sérialisé de l'enfant. */
    record ForkResult(boolean success, List<String> consoleLines, int errors,
                      List<Diagnostic> diagnostics) {
    }

    static void writeResult(Path file, boolean success, List<String> consoleLines,
                                    int errors, List<Diagnostic> diagnostics)
            throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(file,
                StandardCharsets.UTF_8)) {
            writer.write(MARKER_RESULT);
            writer.newLine();
            writer.write("success " + success);
            writer.newLine();
            writer.write("errors " + errors);
            writer.newLine();
            for (String line : consoleLines) {
                writer.write("C " + escape(line));
                writer.newLine();
            }
            for (Diagnostic diagnostic : diagnostics) {
                writer.write("D " + escape(diagnostic.severity().name()) + "\t"
                        + diagnostic.line() + "\t" + diagnostic.column() + "\t"
                        + escape(diagnostic.file()) + "\t"
                        + escape(diagnostic.code() == null ? "-" : diagnostic.code())
                        + "\t" + escape(diagnostic.message()) + "\t"
                        + escape(diagnostic.tool()));
                writer.newLine();
            }
        }
    }

    static ForkResult readResult(Path file) throws IOException {
        boolean success = false;
        int errors = 0;
        List<String> consoleLines = new ArrayList<>();
        List<Diagnostic> diagnostics = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file,
                StandardCharsets.UTF_8)) {
            String marker = reader.readLine();
            if (!MARKER_RESULT.equals(marker)) {
                return null;
            }
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("C ")) {
                    consoleLines.add(unescape(line.substring(2)));
                } else if (line.startsWith("D ")) {
                    String[] parts = line.substring(2).split("\t", -1);
                    if (parts.length != 7) {
                        return null;
                    }
                    diagnostics.add(new Diagnostic(
                            BuildEvent.Severity.valueOf(unescape(parts[0])),
                            unescape(parts[3]), Integer.parseInt(parts[1]),
                            Integer.parseInt(parts[2]),
                            "-".equals(unescape(parts[4])) ? null : unescape(parts[4]),
                            unescape(parts[5]), unescape(parts[6])));
                } else if (line.startsWith("success ")) {
                    success = Boolean.parseBoolean(line.substring(8));
                } else if (line.startsWith("errors ")) {
                    errors = Integer.parseInt(line.substring(7));
                }
            }
        }
        return new ForkResult(success, consoleLines, errors, diagnostics);
    }

    // ---- Petites aides ------------------------------------------------------

    private static String absolute(Path path) {
        return escape(path.toAbsolutePath().normalize().toString());
    }

    /** Échappe tabulations et sauts de ligne : une valeur par ligne, toujours. */
    static String escape(String value) {
        return value.replace("\\", "\\\\")
                .replace("\t", "\\t")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    /** L'inverse exact d'{@link #escape}. */
    static String unescape(String value) {
        StringBuilder text = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char character = value.charAt(i);
            if (character != '\\' || i + 1 >= value.length()) {
                text.append(character);
                continue;
            }
            char next = value.charAt(++i);
            switch (next) {
                case '\\' -> text.append('\\');
                case 't' -> text.append('\t');
                case 'r' -> text.append('\r');
                case 'n' -> text.append('\n');
                default -> text.append(next);
            }
        }
        return text.toString();
    }

    private static boolean saysOutOfMemory(List<String> errors) {
        for (String line : errors) {
            if (line.contains("OutOfMemoryError") || line.contains("out of memory")) {
                return true;
            }
        }
        return false;
    }

    private static String tail(List<String> lines, int count) {
        StringBuilder text = new StringBuilder();
        for (int i = Math.max(0, lines.size() - count); i < lines.size(); i++) {
            if (text.length() > 0) {
                text.append(" | ");
            }
            text.append(lines.get(i).trim());
        }
        return text.toString();
    }

    private static Thread read(InputStream stream, List<String> target) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    target.add(line);
                }
            } catch (IOException ignored) {
                // Le processus est mort : la lecture s'arrête.
            }
        });
        thread.setDaemon(true);
        return thread;
    }

    private static void waitQuietly(Thread thread) {
        try {
            thread.join(10_000);
        } catch (InterruptedException ignored) {
            // Le lecteur est démon : le build n'attend pas ses restes.
        }
    }
}

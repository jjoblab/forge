package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.text.Texts;
import jo.forge.engine.diag.DiagnosticSink;
import org.eclipse.jdt.core.compiler.CategorizedProblem;
import org.eclipse.jdt.internal.compiler.ClassFile;
import org.eclipse.jdt.internal.compiler.CompilationResult;
import org.eclipse.jdt.internal.compiler.Compiler;
import org.eclipse.jdt.internal.compiler.DefaultErrorHandlingPolicies;
import org.eclipse.jdt.internal.compiler.ICompilerRequestor;
import org.eclipse.jdt.internal.compiler.batch.CompilationUnit;
import org.eclipse.jdt.internal.compiler.classfmt.ClassFileConstants;
import org.eclipse.jdt.internal.compiler.classfmt.ClassFileReader;
import org.eclipse.jdt.internal.compiler.env.INameEnvironment;
import org.eclipse.jdt.internal.compiler.env.NameEnvironmentAnswer;
import org.eclipse.jdt.internal.compiler.impl.CompilerOptions;
import org.eclipse.jdt.internal.compiler.problem.DefaultProblemFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Compilation Java SANS image JVM : le compilateur interne d'ECJ piloté sur un
 * environnement de noms CLASSIQUE (non modulaire), la plate-forme Android
 * ({@code android.jar}) posée comme simple bibliothèque.
 *
 * <p><b>Pourquoi ce chemin existe</b> (constat du build appareil v0.2.6,
 * {@code multi-modules-java} — 11 erreurs « The type java.lang.Object cannot
 * be resolved ») : sur ART, le frontal par lots d'ECJ ne trouve aucune classe
 * de plate-forme — la plate-forme vit dans les images {@code .oat}/dex que le
 * compilateur ne sait pas lire, là où une JVM de bureau lui prête
 * {@code rt.jar} ou l'image {@code jrt}. Pire, {@code android.jar} ne peut pas
 * réparer ça par les options habituelles : à un niveau de conformité
 * {@code >= 9} le frontal le refuse sur {@code -bootclasspath}, et un jar non
 * modulaire n'est pas un {@code --system} valable (ART n'a pas d'image
 * {@code jrt}). La seule sortie est de contourner le frontal : le compilateur
 * interne accepte n'importe quel environnement de noms, et un environnement
 * CLASSIQUE garde ECJ en mode non modulaire à tout niveau —
 * {@code java.lang.Object} et ses frères se lient alors directement aux octets
 * d'{@code android.jar}, sans image et sans plafond de niveau.</p>
 *
 * <p><b>Bibliothèques</b> : répertoires (sorties des modules frères, classes R
 * générées) AVANT jars (android.jar, jars Maven) — une classe fraîchement
 * compilée gagne sur une copie périmée d'un jar. Les tranches lambda
 * embarquées ({@link StubsLambda}) servent en tout dernier recours : elles
 * comblent les {@code java.lang.invoke} qu'{@code android.jar} omet et qu'un
 * compilateur 9+ exige pour la concaténation et les lambdas ; D8 désucre
 * l'invokedynamic au dexage, la fabrique réelle vit dans le runtime.</p>
 *
 * <p><b>Sûr sur ART (API 28)</b> : aucune API récente — {@code readAllBytes}
 * (26+) et jamais {@code Files.readString} (33+). Les diagnostics partent par
 * l'API du compilateur ({@link CategorizedProblem}), comme le frontal par
 * lots ; la console texte n'est qu'un journal de secours.</p>
 */
final class HeadlessCompiler {

    private HeadlessCompiler() {
    }

    /**
     * Compile des sources vers un répertoire de classes, sans frontal par lots.
     *
     * @param sources      fichiers {@code .java} (au moins un).
     * @param bibliothèques jars et répertoires de classes (plate-forme et
     *                      classpath confondus — les répertoires gagnent).
     * @param sortie       répertoire des {@code .class}.
     * @param release      niveau Java cible.
     * @param sink         puits des diagnostics structurés.
     * @return le résultat (succès, lignes de console, nombre d'erreurs).
     * @throws IOException si la lecture d'une source ou d'une bibliothèque échoue.
     */
    static EcjCompiler.CompileResult compiler(List<Path> sources, List<Path> libraries,
                                              Path exited, int release,
                                              DiagnosticSink sink) throws IOException {
        return compiler(sources, libraries, exited, release, sink, Texts.FRENCH);
    }

    /**
     * Compile dans la LANGUE du build (protocole 8 — les lignes de console et
     * les échecs d'écriture suivent le catalogue).
     */
    static EcjCompiler.CompileResult compiler(List<Path> sources, List<Path> libraries,
                                              Path exited, int release,
                                              DiagnosticSink sink, Texts texts)
            throws IOException {
        return compiler(sources, libraries, exited, release, sink, texts,
                List.of(), null);
    }

    /**
     * Compile avec processeurs d'annotations (v0.4.3) : le compilateur interne
     * d'ECJ exécute les processeurs {@code javax.annotation.processing} du
     * chemin de processeurs — découverte {@code ServiceLoader}, tours, sources
     * générées recompilées, messages en diagnostics (voir
     * {@link AnnotationProcessing}).
     *
     * @param sources        fichiers {@code .java} (au moins un).
     * @param libraries      jars et répertoires (plate-forme et classpath).
     * @param exited         répertoire des {@code .class}.
     * @param release        niveau Java cible.
     * @param sink           puits des diagnostics structurés.
     * @param texts          le catalogue de la langue du build.
     * @param processorPath  jars des processeurs (vide : aucun, -proc:none
     *                       historique).
     * @param generatedDir   répertoire des sources générées ({@code -s}).
     */
    static EcjCompiler.CompileResult compiler(List<Path> sources, List<Path> libraries,
                                              Path exited, int release,
                                              DiagnosticSink sink, Texts texts,
                                              List<Path> processorPath,
                                              Path generatedDir) throws IOException {
        Files.createDirectories(exited);

        // Chantier 1 (travailleur chaud) : le processus persistant d'ABORD —
        // compilateurs chargés, cache des lecteurs de classes des jars
        // immuables, pas de VM à relancer par compilation. Le travailleur
        // rend null (repli ci-dessous) s'il est coupé
        // (forge.worker=off), refroidi après une double panne, ou
        // simplement indisponible : le chemin historique suit, DIT en
        // avertissement.
        EcjCompiler.CompileResult warm = CompilerWorker.compilerJava(sources,
                libraries, exited, release, sink, texts, processorPath,
                generatedDir);
        if (warm != null) {
            return warm;
        }

        // v0.4.7 (rapport appareil v0.4.6 : OOM au parsing dans un tas de 256
        // Mo, 47 sources et 62 bibliothèques) : sur ART, le passage se joue
        // d'abord dans un processus enfant app_process à tas dédié — le
        // compilateur interne retient chaque ClassFileReader consulté dans son
        // LookupEnvironment, ce qu'un tas réduit ne porte pas, et le moteur ne
        // peut pas agrandir son propre tas après son lancement. Le fourche
        // rend null (repli ici, dans le processus du moteur) hors ART ou au
        // lancement impossible.
        EcjCompiler.CompileResult forked = HeadlessCompilerFork.compiler(sources,
                libraries, exited, release, sink, texts, processorPath, generatedDir);
        if (forked != null) {
            return forked;
        }

        // v0.4.8 : le repli interne peut lui aussi manquer de mémoire (un
        // enfant mort à CHAQUE tas de l'échelle, un moteur à l'étroit) — la
        // panne part en diagnostic propre, le moteur SURVIT et le build
        // s'arrête honnêtement (un OutOfMemoryError non attrapé tuerait le
        // fil du graphe et laisserait le build pendu).
        try {
            return compileInProcess(sources, libraries, exited, release, sink,
                    texts, processorPath, generatedDir);
        } catch (OutOfMemoryError memory) {
            String message = texts.ecjInProcessCrashed();
            sink.report(Diagnostic.error(EcjCompiler.TOOL, message));
            return new EcjCompiler.CompileResult(false,
                    List.of(texts.ecjError() + message), 1);
        }
    }

    /**
     * La compilation dans LE processus de l'appelant (le passage historique,
     * devenu le repli de v0.4.7/v0.4.8).
     *
     * <p><b>Sans garde OutOfMemoryError</b> (v0.4.9, rapport appareil) : la
     * garde vit dans {@link #compiler} pour protéger le MOTEUR ; l'enfant du
     * fourche appelle CE passage directement — jetable, il doit laisser une
     * exhaustion de mémoire MONTER (stderr + processus mort) pour que le
     * parent la reconnaisse comme une mort de mémoire à cette marche de
     * l'échelle et descende, au lieu d'un échec de compilation franc.</p>
     */
    static EcjCompiler.CompileResult compileInProcess(List<Path> sources,
                                                       List<Path> libraries,
                                                       Path exited, int release,
                                                       DiagnosticSink sink,
                                                       Texts texts,
                                                       List<Path> processorPath,
                                                       Path generatedDir)
            throws IOException {
        java.util.Map<String, java.util.List<String>> classesBySource =
                new java.util.LinkedHashMap<>();
        List<Path> directories = new ArrayList<>();
        List<ZipFile> jars = new ArrayList<>();
        for (Path library : libraries) {
            if (Files.isDirectory(library)) {
                directories.add(library);
            } else if (Files.isRegularFile(library)) {
                try {
                    jars.add(new ZipFile(library.toFile()));
                } catch (IOException unreadable) {
                    sink.report(Diagnostic.error(EcjCompiler.TOOL,
                            texts.ecjUnreadableLibrary(library.toString(),
                                    unreadable.getMessage())));
                }
            }
        }
        try {
            Set<String> packages = new HashSet<>();
            for (ZipFile jar : jars) {
                // v0.4.7 : plus de liste matérialisée d'entrées ZipEntry —
                // seuls les NOMS de paquets comptent, chaque entrée tenue ne
                // faisait que charger le tas.
                jar.stream()
                        .filter(e -> !e.isDirectory())
                        .forEach(e -> notePkg(packages, e.getName()));
            }
            for (Path directory : directories) {
                try (Stream<Path> walk = Files.walk(directory)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".class"))
                            .forEach(p -> notePkg(packages,
                                    directory.relativize(p).toString()
                                            .replace('\\', '/')));
                }
            }
            packages.addAll(LambdaStubs.packages());

            EnvironmentNames environment = new EnvironmentNames(directories,
                    jars, packages);
            List<String> console = new ArrayList<>();
            int errors = compilerInternal(sources, environment, levelJdk(release),
                    exited, sink, console, texts, processorPath, generatedDir,
                    classesBySource);
            return new EcjCompiler.CompileResult(errors == 0, console, errors,
                    classesBySource);
        } finally {
            for (ZipFile jar : jars) {
                try {
                    jar.close();
                } catch (IOException ignored) {
                    // Fermeture au mieux : le jar est déjà consommé.
                }
            }
        }
    }

    /**
     * Le passage du compilateur interne EXPOSÉ au travailleur chaud (chantier
     * 1) : le travailleur construit son environnement de noms
     * ({@link WarmEnvironment}, jars servis par le cache) et appelle CE
     * pont — le passage historique et le passage chaud partagent tout le
     * reste (options, processeurs, écriture des classes).
     *
     * @return le nombre d'erreurs rencontrées.
     */
    static int compileInternal(List<Path> sources, INameEnvironment environment,
                               int release, Path exited, DiagnosticSink sink,
                               List<String> console, Texts texts,
                               List<Path> processorPath, Path generatedDir)
            throws IOException {
        return compilerInternal(sources, environment, levelJdk(release), exited,
                sink, console, texts, processorPath, generatedDir, null);
    }

    /**
     * Le passage interne qui OBSERVE les classes produites par source (le
     * chantier 2) : l'association vient du requestor ECJ — chaque résultat
     * de compilation sait quelle unité l'a produit, c'est la seule voie
     * juste (une heuristique de nom raterait les classes de premier niveau
     * supplémentaires d'un fichier).
     *
     * @param classesBySource la table remplie par le compilateur (peut être
     *                         null : personne n'observe).
     */
    static int compileInternal(List<Path> sources, INameEnvironment environment,
                               int release, Path exited, DiagnosticSink sink,
                               List<String> console, Texts texts,
                               List<Path> processorPath, Path generatedDir,
                               java.util.Map<String, java.util.List<String>> classesBySource)
            throws IOException {
        return compilerInternal(sources, environment, levelJdk(release), exited,
                sink, console, texts, processorPath, generatedDir,
                classesBySource);
    }

    /**
     * Le passage du compilateur interne : chaque résultat de compilation est
     * observé (problèmes vers le puits, {@code .class} écrits pour les unités
     * sans erreur).
     *
     * @return le nombre d'erreurs rencontrées.
     */
    private static int compilerInternal(List<Path> sources,
                                       INameEnvironment environment, long level,
                                       Path exited, DiagnosticSink sink,
                                       List<String> console, Texts texts,
                                       List<Path> processorPath,
                                       Path generatedDir,
                                       java.util.Map<String, java.util.List<String>> classesBySource)
            throws IOException {
        CompilerOptions options = new CompilerOptions();
        options.complianceLevel = level;
        options.sourceLevel = level;
        options.targetJDK = level;
        // Correctif décisif (varargs des liaisons BINAIRES) : en 3.36, les
        // options brutes laissaient originalSourceLevel à JDK1_3 —
        // BinaryTypeBinding.createMethod le lisait et dépouillait TOUTE
        // méthode binaire de son drapeau varargs (« not applicable for the
        // arguments » sur la moindre expansion String.format/join). ECJ 3.40
        // (chantier 8.3, un seul ECJ pour les deux dépôts) a RETIRÉ les champs
        // originalComplianceLevel et originalSourceLevel — la refonte amont
        // lit sourceLevel directement, poser les trois niveaux ci-dessus
        // suffit.
        //
        // Correctif décisif (v0.4.3, try/finally) : en 3.36, les options
        // brutes laissaient inlineJsrBytecode désactivé — ECJ émettait du
        // jsr/ret pour les blocs finally et le scanner de tables de pile
        // avortait (« SANITY CHECK: Invalid opcode -88 », 0xA8 = jsr). ECJ
        // 3.40 a RETIRÉ le drapeau : l'inlining des sous-routines est devenu
        // inconditionnel côté amont, le champ n'existe plus.
        // v0.4.3, processeurs d'annotations : storeAnnotations bascule
        // LookupEnvironment sur AnnotatableTypeSystem — sans lui les tours
        // voient des racines VIDES et aucun processeur n'est invoqué (mesuré —
        // c'est le drapeau que le frontal pose avec
        // OPTION_Process_Annotations).
        if (!processorPath.isEmpty()) {
            options.processAnnotations = true;
            options.storeAnnotations = true;
        }
        // Miroir du {@code -g} du frontal : attributs de débogage complets.
        options.produceDebugAttributes = ClassFileConstants.ATTR_SOURCE
                | ClassFileConstants.ATTR_LINES | ClassFileConstants.ATTR_VARS;

        int[] errors = {0};
        ICompilerRequestor requester = result -> {
            if (result == null) {
                return;
            }
            CategorizedProblem[] problems = result.getAllProblems();
            if (problems != null) {
                for (CategorizedProblem problem : problems) {
                    if (problem == null || !problem.isError()) {
                        // Seules les erreurs remontent, miroir du -nowarn du
                        // frontal par lots.
                        continue;
                    }
                    errors[0]++;
                    sink.report(EcjCompiler.toDiagnostic(problem, result));
                    console.add(Path.of(new String(problem.getOriginatingFileName()))
                            .getFileName() + ":" + problem.getSourceLineNumber()
                            + ": " + texts.ecjError() + problem.getMessage());
                }
            }
            if (!result.hasErrors()) {
                for (ClassFile clazz : result.getClassFiles()) {
                    try {
                        Path destination = exited.resolve(
                                new String(clazz.fileName()) + ".class");
                        Files.createDirectories(destination.getParent());
                        Files.write(destination, clazz.getBytes());
                        if (classesBySource != null) {
                            classesBySource.computeIfAbsent(
                                    new String(result.getFileName()),
                                    key -> new ArrayList<>())
                                    .add(new String(clazz.fileName()));
                        }
                    } catch (IOException failureWriting) {
                        errors[0]++;
                        sink.report(Diagnostic.error(EcjCompiler.TOOL,
                                texts.ecjWriteImpossible()
                                + failureWriting));
                        console.add(texts.ecjError() + texts.ecjWriteImpossible()
                                + failureWriting);
                    }
                }
            }
        };

        List<CompilationUnit> units = new ArrayList<>();
        for (Path source : sources) {
            // readAllBytes (API 26+), jamais readString (API 33+) : le moteur
            // tourne sur l'ART d'un appareil API 28+.
            String text = new String(Files.readAllBytes(source),
                    StandardCharsets.UTF_8);
            units.add(new CompilationUnit(text.toCharArray(),
                    source.toString(), "UTF-8"));
        }
        Compiler compiler = new Compiler(environment,
                DefaultErrorHandlingPolicies.proceedWithAllProblems(),
                options, requester, new DefaultProblemFactory(Locale.getDefault()));
        if (!processorPath.isEmpty()) {
            // LE raccord : le gestionnaire d'annotations est posé AVANT
            // compile() — le compilateur interne pilote alors lui-même les
            // tours et recompile les unités générées.
            AnnotationProcessing.mount(compiler, processorPath, generatedDir,
                    exited, console, sink);
        }
        compiler.compile(units.toArray(new CompilationUnit[0]));
        return errors[0];
    }

    /**
     * Niveau ECJ d'un numéro de release Java ({@code 17} → {@code JDK17}).
     * Niveau inconnu (entre deux jalons) : le jalon supérieur connu le plus
     * proche — le modèle est validé en amont, ce repli ne concerne que les
     * valeurs futures.
     */
    private static long levelJdk(int release) {
        return switch (release) {
            case 8 -> ClassFileConstants.JDK1_8;
            case 9, 10 -> ClassFileConstants.JDK9;
            case 11, 12, 13, 14, 15, 16 -> ClassFileConstants.JDK11;
            case 17, 18, 19, 20 -> ClassFileConstants.JDK17;
            default -> ClassFileConstants.JDK21;
        };
    }

    /**
     * La réponse d'un environnement de noms pour des octets de classe : le
     * lecteur ECJ parsé, ou {@code null} si illisible. Partagé par
     * l'environnement historique et l'environnement chaud du travailleur
     * (chantier 1).
     */
    static NameEnvironmentAnswer response(byte[] bytes, String entry) {
        try {
            return new NameEnvironmentAnswer(ClassFileReader.read(
                    new ByteArrayInputStream(bytes), entry), null);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * Note un paquet et tous ses préfixes : ECJ interroge {@code isPackage}
     * hiérarchiquement ({@code java} puis {@code java/lang} puis
     * {@code java/lang/invoke}) — chaque préfixe doit être présent.
     * Package-privé depuis le chantier 1 : le cache du travailleur chaud
     * ({@link JarCache}) note les paquets pareil.
     */
    static void notePkg(Set<String> packages, String nameEntered) {
        if (!nameEntered.endsWith(".class")) {
            return;
        }
        int bar = nameEntered.lastIndexOf('/');
        if (bar <= 0) {
            return;
        }
        String pkg = nameEntered.substring(0, bar);
        packages.add(pkg);
        int position = pkg.indexOf('/');
        while (position >= 0) {
            packages.add(pkg.substring(0, position));
            position = pkg.indexOf('/', position + 1);
        }
    }

    /**
     * Environnement de noms CLASSIQUE : recherche par nom binaire dans les
     * répertoires (d'abord), les jars (ensuite), les tranches lambda embarquées
     * (en dernier). Aucune notion de module — c'est ce qui garde ECJ en mode
     * non modulaire à tout niveau de conformité.
     */
    private static final class EnvironmentNames implements INameEnvironment {

        private final List<Path> directories;
        private final List<ZipFile> jars;
        private final Set<String> packages;
        private final Map<String, byte[]> slices;

        EnvironmentNames(List<Path> directories, List<ZipFile> jars,
                          Set<String> packages) {
            this.directories = List.copyOf(directories);
            this.jars = List.copyOf(jars);
            this.packages = packages;
            this.slices = LambdaStubs.classes();
        }

        @Override
        public NameEnvironmentAnswer findType(char[][] compoundTypeName) {
            return find(join(compoundTypeName));
        }

        @Override
        public NameEnvironmentAnswer findType(char[] typeName, char[][] packageName) {
            String binary = packageName.length == 0
                    ? new String(typeName)
                    : join(packageName) + "/" + new String(typeName);
            return find(binary);
        }

        @Override
        public boolean isPackage(char[][] parentPackageName, char[] packageName) {
            String pkg = parentPackageName == null || parentPackageName.length == 0
                    ? new String(packageName)
                    : join(parentPackageName) + "/" + new String(packageName);
            return packages.contains(pkg);
        }

        @Override
        public void cleanup() {
            // Les jars sont fermés par l'appelant (le passage du compilateur
            // interne peut en demander davantage qu'un nettoyage prudent).
        }

        private NameEnvironmentAnswer find(String binarySlash) {
            String entered = binarySlash + ".class";
            for (Path directory : directories) {
                Path clazz = directory.resolve(entered);
                if (!Files.isRegularFile(clazz)) {
                    continue;
                }
                try {
                    byte[] bytes = Files.readAllBytes(clazz);
                    return response(bytes, entered);
                } catch (IOException ignored) {
                    // Entrée illisible : la recherche continue.
                }
            }
            for (ZipFile jar : jars) {
                ZipEntry found = jar.getEntry(entered);
                if (found == null) {
                    continue;
                }
                try {
                    byte[] bytes = jar.getInputStream(found).readAllBytes();
                    return response(bytes, entered);
                } catch (IOException ignored) {
                    // Entrée illisible : la recherche continue.
                }
            }
            byte[] slice = slices.get(entered);
            return slice == null ? null : response(slice, entered);
        }

        private static NameEnvironmentAnswer response(byte[] bytes, String entered) {
            return HeadlessCompiler.response(bytes, entered);
        }

        private static String join(char[][] parts) {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) {
                    text.append('/');
                }
                text.append(parts[i]);
            }
            return text.toString();
        }
    }
}

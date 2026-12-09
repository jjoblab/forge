package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.text.Texts;
import jo.forge.engine.diag.DiagnosticSink;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Compilateur Kotlin embarqué : kotlin-compiler-embeddable (Apache-2.0) appelé EN
 * PROCESSUS par réflexion — la feuille de route langages, v0.2.9.
 *
 * <p><b>Pourquoi la réflexion</b> : le moteur ne peut pas dépendre du compilateur
 * Kotlin à la compilation (jar de ~55 Mo) alors qu'il l'utilise à l'exécution —
 * sur l'appareil, le composant installé {@code kotlin-compiler} le porte en
 * {@code lib/kotlin-compiler.jar} (dexé, multi-dex) et le chargeur de classes le
 * sert ; sur la JVM de développement, il vient du classpath de test. Le pont ne
 * touche que des éléments PUBLICS et stables du compilateur : la classe
 * {@code K2JVMCompiler}, la méthode {@code exec(MessageCollector, Services,
 * String...)} de son parent CLICompiler, un collecteur de messages proxyfié et
 * l'énumération {@code ExitCode}. Si le composant est absent, la tâche échoue
 * avec un message actionnable (et NON un NoClassDefFoundError au milieu d'un
 * build).</p>
 *
 * <p><b>Audit ART (v0.2.11, corrigé réellement en v0.2.12)</b> : le premier
 * {@code compileKotlin} sur l'appareil (rapport v0.2.10, projet kotlin-simple)
 * mourait par {@code IllegalStateException: Resource not found: …/PathUtil.class}
 * — le compilateur s'auto-localise par {@code ClassLoader.getResource("…class")},
 * or le jar dexé ne porte PLUS d'entrées {@code .class} (remplacées par les
 * dex). Le bytecode 2.0.21 lu montre DEUX appels distincts de cette
 * auto-localisation, tous deux évitables par arguments publics, SANS la
 * moindre passe bytecode (divergence assumée d'avec le moteur de référence,
 * REF-133, qui recompile le compilateur : notre jar dexé — vérifié sur
 * l'assemblage — CONSERVE {@code META-INF/extensions/compiler.xml}, les
 * {@code .kotlin_builtins} et les {@code .kotlin_module}, lus par
 * {@code java.util.zip.ZipFile}, disponible sur ART) :</p>
 * <ol>
 *   <li>{@code computeKotlinPaths} : {@code -kotlin-home <répertoire existant>}
 *       court-circuite la recherche par ressource (le répertoire doit exister —
 *       sinon « Kotlin home does not exist or is not a directory »). Le
 *       rapport appareil v0.2.11 a montré que l'argument n'était JAMAIS posé :
 *       le jar du composant était cherché sous {@code components/} alors que
 *       l'installateur l'extrait à plat dans {@code lib/} (v0.2.12) ;</li>
 *   <li>le démarrage de l'environnement ({@code KotlinCoreEnvironment}) :
 *       {@code -Xintellij-plugin-root <kotlin-compiler.jar>} désigne le jar réel
 *       qui porte la configuration des points d'extension.</li>
 * </ol>
 *
 * <p><b>Et le mur d'après</b> (rapport v0.2.13, corrigé en v0.2.14 par le
 * PACKAGING, pas ici) : la lecture du descripteur désigné ci-dessus meurt sur ART
 * par {@code NoClassDefFoundError javax/xml/stream/XMLStreamException} — le cœur
 * IntelliJ embarqué le lit avec l'API StAX, absente d'Android. Le composant
 * kotlin-compiler porte désormais l'API JSR-173 standalone, son implémentation
 * aalto et la surface javax de chargement (Icon, Notification*) avec ses shims
 * headless : rien à faire dans ce pont, l'environnement est servi par le
 * classpath du moteur comme tout le reste (garde-fou et test dédiés côté
 * assemblage — {@code PackagerComposants}, {@code StaxSurArtSimuléTest}).</p>
 *
 * <p><b>Politique d'options</b> : avertissements coupés ({@code -nowarn}), cible
 * JVM alignée sur {@code javaRelease} du module, {@code -no-reflect} (le module
 * qui veut kotlin-reflect le déclare en dépendance Maven), {@code -no-stdlib}
 * TOUJOURS — la bibliothèque standard vient du classpath (jar de la stdlib
 * localisé sur le classpath du moteur en JVM de test, dépendance Maven du
 * module sur l'appareil : le chargeur d'ART ne sert pas les entrées
 * {@code .class} d'un jar dexé) ; son absence est un AVERTISSEMENT actionnable
 * (le Kotlin builtins-only compile, l'exécution exigera la stdlib) — et
 * {@code -no-jdk} quand la bibliothèque de plate-forme est fournie
 * ({@code android.jar} au classpath, ART compris : il n'y a pas de JDK hôte à
 * emprunter).</p>
 *
 * <p><b>Compilation jointe</b> (v0.2.11) : les sources {@code .java} du module
 * accompagnent les {@code .kt} en arguments libres — kotlinc les PARSE pour la
 * résolution de symboles (le Kotlin peut référencer le Java du même module, le
 * {@code R.java} d'une application Android compris) mais n'émets DES classes
 * que pour le Kotlin ; ECJ compile ensuite le Java CONTRE ces classes. Motif du
 * moteur de référence (KotlinJvmCompiler.compile).</p>
 *
 * <p><b>Plugins compilateur</b> (v0.2.15, Compose) : des jars passés à kotlinc
 * par {@code -Xplugin}. Le compilateur lit leur descripteur de services
 * ({@code META-INF/services}) DANS LE FICHIER, puis résout les classes du
 * registrar par DÉLÉGATION PARENTE — sur ART, où les octets {@code .class}
 * d'un jar ne peuvent pas être définis, le plugin doit donc AUSSI vivre dexé
 * dans le classpath du moteur (composant installé {@code lib/compose-compiler.jar},
 * servi par la session comme tout compagnon de {@code lib/}) ; sur la JVM de
 * développement, le jar du classpath de test sert tel quel. L'activation est
 * une SONDE DE CLASSPATH (motif du moteur de référence : la présence de
 * {@code androidx/compose/runtime/Composable.class} au classpath de compilation
 * du module signifie que le plugin est requis) — aucune configuration à exiger
 * de l'utilisateur.</p>
 */
public final class KotlinCompiler {

    /** L'info « système de fichiers JAR de l'appareil » dite une seule
     *  fois par processus (rapport v0.4.13, §2.4.5 : elle se répétait à
     *  chaque compileKotlin). */
    private static final java.util.concurrent.atomic.AtomicBoolean
            JAR_FS_ON_DEVICE_SAID =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Outil émetteur des diagnostics. */
    public static final String TOOL = "kotlin-compiler";

    /** Classe du compilateur JVM (kotlin-compiler-embeddable). */
    private static final String CLAZZ_COMPILER =
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler";

    /** Interface du collecteur de messages du compilateur. */
    private static final String CLAZZ_COLLECTOR =
            "org.jetbrains.kotlin.cli.common.messages.MessageCollector";

    /** Conteneur de services (l'instance vide suffit à une compilation par lots). */
    private static final String CLAZZ_SERVICES = "org.jetbrains.kotlin.config.Services";

    /** Classe marquant une dépendance Compose au classpath (l'activation du plugin). */
    private static final String ENTERED_COMPOSABLE =
            "androidx/compose/runtime/Composable.class";

    /** Suffixe des sources Kotlin. */
    private static final String SUFFIXED_KOTLIN = ".kt";

    /** Suffixe des sources Java (compilation jointe : parsées, non émises). */
    private static final String SUFFIXED_JAVA = ".java";

    /** Propriété publique du compilateur : garder l'environnement entre builds. */
    private static final String PROPERTY_KEEPALIVE = "kotlin.environment.keepalive";

    private KotlinCompiler() {
    }

    /**
     * Indique si le compilateur Kotlin est présent sur le classpath du moteur
     * (composant {@code kotlin-compiler} installé, ou classpath de test).
     *
     * @return {@code true} si une compilation Kotlin est possible.
     */
    public static boolean available() {
        return clazzCompiler() != null;
    }

    /**
     * Version du compilateur embarqué (pour les empreintes : recompiler quand
     * l'outil change). Lu du manifeste du jar, repli honnête si absent.
     *
     * @return la version, ou {@code "inconnue"}.
     */
    public static String compilerVersion() {
        try {
            Class<?> compiler = Class.forName(CLAZZ_COMPILER);
            String version = compiler.getPackage().getImplementationVersion();
            if (version != null && !version.isBlank() && !"0.0".equals(version)) {
                return version;
            }
        } catch (ClassNotFoundException absent) {
            return "absent";
        }
        // Correctif rapport appareil v0.4.12 : sur ART, le jar du compilateur
        // est DEXÉ — son manifeste ne voyage pas et Package.getImplementation-
        // Version() y répond « 0.0 » (la console disait « Compiling Kotlin with
        // kotlinc 0.0 », rapport du 2026-12-09). La version VIVANTE est la
        // constante compilée du stdlib embarqué dans le compilateur :
        // kotlin.KotlinVersion.CURRENT.
        try {
            Class<?> version = Class.forName("kotlin.KotlinVersion");
            Object current = version.getField("CURRENT").get(null);
            return String.valueOf(current);
        } catch (ReflectiveOperationException absent) {
            return "inconnue";
        }
    }

    /**
     * Localise le jar du composant kotlin-compiler installé dans le moteur :
     * {@code lib/kotlin-compiler.jar} — la convention RÉELLE d'installation
     * (l'installateur extrait les composants applicatifs à plat dans
     * {@code lib/}, comme java-compiler, dexeur et signeur ; seuls les outils
     * par ABI vont dans {@code components/}). Le correctif v0.2.11 cherchait
     * {@code components/kotlin-compiler/lib/…}, un chemin que le packaging ne
     * produit JAMAIS : le rapport appareil v0.2.11 (moto g06, Android 15)
     * montrait {@code -kotlin-home} jamais posé et le crash {@code PathUtil}
     * intact. Retourne {@code null} s'il n'y est pas (JVM de développement :
     * le compilateur vient du classpath de test et n'a besoin ni de maison ni
     * de racine).
     *
     * @param engineHome racine du moteur installé (peut être null).
     * @return le chemin du jar dexé, ou null.
     */
    public static Path jarComponent(Path engineHome) {
        if (engineHome == null) {
            return null;
        }
        Path jar = engineHome.resolve("lib").resolve("kotlin-compiler.jar");
        return Files.isRegularFile(jar) ? jar : null;
    }

    /**
     * Localise le jar du plugin compilateur Compose : le registre des plugins
     * compilateur livrés (chantier 10) porte la localisation — cette méthode
     * reste le point d'entrée historique des appelants d'avant le chantier 10.
     *
     * @param engineHome racine du moteur installé (peut être null).
     * @return le chemin du jar, ou null si le plugin est absent.
     * @see KotlinCompilerPlugins#jar(Path)
     */
    public static Path jarComposedPlugin(Path engineHome) {
        return KotlinCompilerPlugins.COMPOSE.jar(engineHome);
    }

    /**
     * Sonde Compose du classpath de compilation d'un module : la présence de
     * {@code androidx/compose/runtime/Composable.class} dans un jar (ou un
     * répertoire de classes) signifie que le module écrit des composables — le
     * plugin compilateur Compose est requis (sans lui, le bytecode émis est
     * inutilisable à l'exécution : le plugin tisse les groupes de redémarrage
     * et le {@code Composer} synthétique). S'arrête à la première trouvaille.
     *
     * @param classpath entrées du classpath de compilation (jars, répertoires).
     * @return {@code true} si le runtime Compose y est.
     */
    public static boolean moduleComposed(List<Path> classpath) {
        for (Path entered : classpath) {
            if (entered == null || !Files.exists(entered)) {
                continue;
            }
            if (Files.isDirectory(entered)) {
                if (Files.exists(entered.resolve(ENTERED_COMPOSABLE))) {
                    return true;
                }
            } else if (entered.toString().endsWith(".jar")) {
                try (java.util.zip.ZipFile zip =
                        new java.util.zip.ZipFile(entered.toFile())) {
                    if (zip.getEntry(ENTERED_COMPOSABLE) != null) {
                        return true;
                    }
                } catch (IOException unreadable) {
                    // Jar illisible : la compilation le dira nommément.
                }
            }
        }
        return false;
    }

    /**
     * Compile des sources Kotlin vers un répertoire de classes.
     *
     * @param sources        fichiers {@code .kt} à compiler (au moins un).
     * @param sourcesJava    fichiers {@code .java} du module (compilation jointe :
     *                       parsés pour la résolution de symboles, jamais émis).
     * @param classpath      entrées du classpath de compilation (jars et
     *                       répertoires, dépendances de projet comprises).
     * @param plateforme     bibliothèque de plate-forme ({@code android.jar}) :
     *                       ajoutée au classpath, signalée par {@code -no-jdk}.
     * @param jarCompilateur jar du composant kotlin-compiler (maison Kotlin et
     *                       racine de configuration IntelliJ sur l'appareil), ou
     *                       null sur la JVM de développement.
     * @param plugins        jars de plugins compilateur ({@code -Xplugin} —
     *                       Compose ; vide si aucun), les fichiers inexistants
     *                       sont écartés.
     * @param outputDir      répertoire de sortie des {@code .class} (créé s'il manque).
     * @param jvmCible       cible JVM ({@code -jvm-target}, ex. 17).
     * @param sink           puits des diagnostics structurés.
     * @return le résultat : succès, lignes de console, nombre d'erreurs.
     * @throws IOException si la préparation du répertoire de sortie échoue ou que
     *                     le compilateur est absent (message actionnable).
     */
    public static CompileResult compiler(List<Path> sources, List<Path> sourcesJava,
                                         List<Path> classpath, List<Path> platform,
                                         Path jarCompiler, List<Path> plugins,
                                         Path outputDir,
                                         int jvmTarget, DiagnosticSink sink)
            throws IOException {
        return compiler(sources, sourcesJava, classpath, platform, jarCompiler,
                plugins, outputDir, jvmTarget, sink, Texts.FRENCH);
    }

    /**
     * Compile dans la LANGUE du build (protocole 8 — échecs et lignes de
     * console composés par le catalogue).
     */
    public static CompileResult compiler(List<Path> sources, List<Path> sourcesJava,
                                         List<Path> classpath, List<Path> platform,
                                         Path jarCompiler, List<Path> plugins,
                                         Path outputDir,
                                         int jvmTarget, DiagnosticSink sink, Texts texts)
            throws IOException {
        return compiler(sources, sourcesJava, classpath, platform, jarCompiler,
                plugins, outputDir, jvmTarget, null, sink, texts);
    }

    /**
     * La compilation complète, avec le NOM DE MODULE (le motif du plugin
     * Gradle : toute compilation porte le nom de sa tâche — le bytecode
     * l'encode dans {@code @Metadata}, le chemin incrémental l'exige ; le
     * passer ici garde les DEUX chemins équivalents octet par octet).
     */
    public static CompileResult compiler(List<Path> sources, List<Path> sourcesJava,
                                         List<Path> classpath, List<Path> platform,
                                         Path jarCompiler, List<Path> plugins,
                                         Path outputDir, int jvmTarget,
                                         String moduleName, DiagnosticSink sink,
                                         Texts texts)
            throws IOException {
        Files.createDirectories(outputDir);
        if (sources.isEmpty()) {
            return new CompileResult(true, List.of(texts.noKotlinSources()), 0);
        }
        keepEnvironmentAlive();
        Prepared prepared = prepare(sources, sourcesJava, classpath, platform,
                jarCompiler, plugins, outputDir, jvmTarget, sink, texts, true,
                moduleName);
        if (prepared.failure() != null) {
            return prepared.failure();
        }
        Collector collector = new Collector(sink, texts, EcjCompiler.onArt());
        try {
            Class<?> collectorClazz = Class.forName(CLAZZ_COLLECTOR);
            Class<?> services = Class.forName(CLAZZ_SERVICES);
            Object instance = compilerInstance();
            Object servicesEmpty = services.getField("EMPTY").get(null);
            Object collectorProxy = Proxy.newProxyInstance(
                    instance.getClass().getClassLoader(),
                    new Class<?>[] {collectorClazz},
                    collector);

            // Chaîne publique de CLITool (stable depuis 1.x) : createArguments(),
            // parseArguments(String[], arguments), exec(collecteur, services,
            // arguments) — tout est public, aucune API interne. Les paramètres
            // génériques sont EFFACÉS (CommonToolArguments) : les méthodes se
            // cherchent par forme, jamais par type exact de la sous-classe.
            Object argumentsCompiler = instance.getClass()
                    .getMethod("createArguments").invoke(instance);
            Method analysis = methodPerShape(instance.getClass(), "parseArguments", 2,
                    parameters -> parameters[0] == String[].class);
            analysis.invoke(instance, prepared.argsCli().toArray(new String[0]),
                    argumentsCompiler);
            Method exec = methodPerShape(instance.getClass(), "exec", 3, parameters ->
                    parameters[0] == collectorClazz && parameters[1] == services);
            Object code = exec.invoke(instance, collectorProxy, servicesEmpty,
                    argumentsCompiler);
            boolean success = code != null && "OK".equals(((Enum<?>) code).name());
            List<String> console = new ArrayList<>();
            if (prepared.homeKotlin() != null) {
                console.add(texts.kotlinHome(prepared.homeKotlin().toString(),
                        jarCompiler.getFileName().toString()));
            }
            for (Path plugin : prepared.pluginsPresent()) {
                console.add(texts.kotlinCompilerPlugin(
                        plugin.getFileName().toString()));
            }
            console.add(texts.kotlincArguments(prepared.argsCli().size(),
                    ((Enum<?>) code).name()));
            return new CompileResult(success, console, collector.errors);
        } catch (Exception failure) {
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            String message = "le compilateur Kotlin a échoué : " + cause.getMessage();
            sink.report(Diagnostic.error(TOOL, message));
            return new CompileResult(false, List.of("erreur : " + message), 1);
        }
    }

    /** Ce que le prologue partagé produit : arguments CLI et ses annexes. */
    private record Prepared(List<String> argsCli, Path homeKotlin,
                            List<Path> pluginsPresent, CompileResult failure) {
    }

    /**
     * Le PROLOGUE partagé des deux chemins (complet et incrémental) : gardes
     * (compilateur présent, maison Kotlin sur ART, ombre Unsafe active),
     * avertissements (stdlib absente) et arguments CLI. Un échec dit au puits
     * rend {@code failure != null} — l'appelant le rend tel quel.
     */
    private static Prepared prepare(List<Path> sources, List<Path> sourcesJava,
                                    List<Path> classpath, List<Path> platform,
                                    Path jarCompiler, List<Path> plugins,
                                    Path outputDir, int jvmTarget,
                                    DiagnosticSink sink, Texts texts,
                                    boolean positionalSources,
                                    String moduleName) {
        Class<?> compiler = clazzCompiler();
        if (compiler == null) {
            String message = texts.kotlinCompilerMissing();
            sink.report(Diagnostic.error(TOOL, message));
            return new Prepared(null, null, List.of(),
                    new CompileResult(false, List.of(texts.ecjError() + message), 1));
        }
        List<String> argsCli = new ArrayList<>(List.of(
                "-nowarn", "-no-reflect", "-no-stdlib",
                "-jvm-target", Integer.toString(jvmTarget),
                "-d", outputDir.toString()));
        if (moduleName != null) {
            // Le nom de module : toute compilation Gradle le porte (le
            // bytecode l'encode dans @Metadata) — le chemin incrémental
            // l'EXIGE ; le prologue partagé le pose pour les deux chemins.
            argsCli.add("-module-name");
            argsCli.add(moduleName);
        }
        List<Path> pathComplete = new ArrayList<>(classpath);
        pathComplete.addAll(platform);
        // Bibliothèque standard : elle vient TOUJOURS du classpath, jamais d'un
        // « Kotlin home » à deviner (c'est la recherche automatique qui tue le
        // compilateur sur ART). Le jar qui la porte (classpath de test, JVM) est
        // posé explicitement ; sur l'appareil, le module porte sa stdlib en
        // dépendance Maven — le chargeur d'ART ne sert pas les entrées .class
        // d'un jar dexé.
        Path stdlib = jarOfClazz("kotlin.jvm.internal.Intrinsics");
        if (stdlib != null) {
            pathComplete.add(stdlib);
        }
        String stdlibAbsent = problemStdlib(stdlib, pathComplete);
        if (stdlibAbsent != null) {
            // AVERTISSEMENT, pas un échec : du Kotlin qui n'utilise que les
            // builtins (Int, String, Any…) compile sans stdlib — mais TOUTE
            // classe Kotlin référencera kotlin.jvm.internal.Intrinsics à
            // l'EXÉCUTION : le module doit porter sa stdlib pour tourner.
            sink.report(new Diagnostic(
                    jo.forge.api.BuildEvent.Severity.WARNING, "", 0, 0, null,
                    stdlibAbsent, TOOL));
        }
        // Plate-forme : fournie (android.jar, ART compris) → le compilateur ne
        // cherchera pas de JDK hôte qui n'existe pas (motif du moteur de
        // référence : -no-jdk sur ART, la plate-forme est déjà au classpath).
        if (EcjCompiler.onArt() || !platform.isEmpty()) {
            argsCli.add("-no-jdk");
        }
        // Maison Kotlin et racine de configuration IntelliJ (correctifs v0.2.11
        // puis v0.2.12) : avec le jar réel (lib/kotlin-compiler.jar), la maison
        // est le répertoire moteur lui-même. L'option AVANCÉE prend la forme
        // « = » (rapport appareil v0.2.12 : « Advanced option value is passed
        // in an obsolete form »).
        Path homeKotlin = null;
        if (jarCompiler != null && jarCompiler.getParent() != null
                && jarCompiler.getParent().getParent() != null
                && Files.isDirectory(jarCompiler.getParent().getParent())) {
            homeKotlin = jarCompiler.getParent().getParent();
            argsCli.add("-kotlin-home");
            argsCli.add(homeKotlin.toString());
            argsCli.add("-Xintellij-plugin-root=" + jarCompiler);
        }
        if (EcjCompiler.onArt() && homeKotlin == null) {
            // Franchise du diagnostic (politique du projet) : sans maison
            // explicite sur ART, le compilateur mourra par l'auto-localisation.
            String message = texts.kotlinCompilerComponentMissing();
            sink.report(Diagnostic.error(TOOL, message));
            return new Prepared(null, null, List.of(),
                    new CompileResult(false, List.of(texts.ecjError() + message), 1));
        }
        if (EcjCompiler.onArt() && !shadowUnsafeActive()) {
            // Garde franche v0.2.13 : l'ombre tolérante d'Unsafe vit dans
            // engine.jar, PREMIER du classpath moteur.
            String message = texts.kotlinUnsafeShadowInactive();
            sink.report(Diagnostic.error(TOOL, message));
            return new Prepared(null, null, List.of(),
                    new CompileResult(false, List.of(texts.ecjError() + message), 1));
        }
        if (!pathComplete.isEmpty()) {
            argsCli.add("-classpath");
            argsCli.add(String.join(java.io.File.pathSeparator,
                    pathComplete.stream().map(Path::toString).toList()));
        }
        // Plugins compilateur (-Xplugin=jar) : le jar doit exister sur disque,
        // c'est de lui que kotlinc lit le descripteur de services. La forme « = »
        // est exigée (la forme à deux arguments crie « obsolete form »).
        List<Path> pluginsPresent = new ArrayList<>();
        for (Path plugin : plugins) {
            if (plugin != null && Files.isRegularFile(plugin)) {
                pluginsPresent.add(plugin);
            }
        }
        for (Path plugin : pluginsPresent) {
            argsCli.add("-Xplugin=" + plugin);
        }
        // Les sources positionnelles n'ont pas leur place sur le chemin
        // incrémental : le runner reçoit les sources par SA liste (le motif de
        // makeJvmIncrementally) et le Java par javaSourceRoots — des
        // positionnels doublonneraient la sélection.
        if (positionalSources) {
            sources.forEach(source -> argsCli.add(source.toString()));
            sourcesJava.forEach(source -> argsCli.add(source.toString()));
        }
        return new Prepared(argsCli, homeKotlin, pluginsPresent, null);
    }

    /**
     * Les arguments CLI PARSÉS par le compilateur lui-même : instance
     * K2JVMCompiler, createArguments(), parseArguments(). Partagé par le chemin
     * complet et par le pont incrémental ({@link KotlinIncremental}) — les
     * arguments y passent par le MÊME parseur, jamais une reconstitution.
     *
     * @throws IllegalStateException si le compilateur est absent (l'appelant
     *                               a déjà gardé ce cas — un double filet).
     */
    static Object parseCompilerArguments(List<String> argsCli) {
        try {
            Object instance = compilerInstance();
            Object argumentsCompiler = compilerInstance().getClass()
                    .getMethod("createArguments").invoke(instance);
            Method analysis = methodPerShape(instance.getClass(), "parseArguments", 2,
                    parameters -> parameters[0] == String[].class);
            analysis.invoke(instance, argsCli.toArray(new String[0]),
                    argumentsCompiler);
            return argumentsCompiler;
        } catch (Exception failure) {
            throw new IllegalStateException("arguments Kotlin illisibles : "
                    + failure.getMessage(), failure);
        }
    }

    /** L'instance du compilateur (réflexion — jamais de liaison dure). */
    private static Object compilerInstance() throws Exception {
        return clazzCompiler().getDeclaredConstructor().newInstance();
    }

    /**
     * L'incrémental Kotlin est-il possible dans CE processus ? Le runner
     * officiel ({@code IncrementalFirJvmCompilerRunner}) localise les
     * RESSOURCES du compilateur ({@code PathUtil.getResourcePathForClass})
     * pour construire son environnement — sur ART le compilateur vit DEXÉ
     * dans le moteur : aucune ressource {@code .class} n'est localisable,
     * la sonde meurt à CHAQUE exécution (rapport appareil v0.4.9 :
     * {@code Resource not found: …/CompilerSystemProperties.class} sur
     * l'exemple kotlin-simple, exception EXCEPTION en console puis repli
     * complet). Sur la JVM (tests, CI, bureau) le compilateur vit en jar :
     * l'incrémental y est la voie normale.
     *
     * @return {@code true} hors ART, {@code false} sur appareil.
     */
    public static boolean incrementalAvailable() {
        return incrementalAvailable(System.getProperty("java.vm.name"),
                System.getProperty("java.vendor"));
    }

    /**
     * Forme testable de {@link #incrementalAvailable()} (chaînes injectées).
     */
    static boolean incrementalAvailable(String nameVm, String editor) {
        return !EcjCompiler.onArt(nameVm, editor);
    }

    /**
     * Compile par le runner INCRÉMENTAL officiel (chantier 2.B) : mêmes gardes
     * et mêmes arguments que la compilation complète (le prologue partagé),
     * exécution par {@link KotlinIncremental} — le pont vers
     * {@code IncrementalFirJvmCompilerRunner} du compilateur embarqué.
     *
     * @param cachesDir   le répertoire des caches du runner (créé s'il manque).
     * @param modified    les sources modifiées ou nouvelles (le diff du moteur).
     * @param removed     les sources disparues.
     * @param rootProject la racine du projet (chemins relocalisables).
     * @param buildDir    le répertoire de build du module.
     * @return le résultat et le nombre de fichiers recompilés.
     * @throws ReflectiveOperationException si le chemin incrémental est
     *                                      indisponible (ART compris — le
     *                                      compilateur y vit dexé, ses
     *                                      ressources sont introuvables) —
     *                                      l'appelant décide du repli (vidage
     *                                      des caches, complet).
     */
    public static KotlinIncremental.Result compileIncremental(
            List<Path> sources, List<Path> sourcesJava, List<Path> classpath,
            List<Path> platform, Path jarCompiler, List<Path> plugins,
            Path outputDir, int jvmTarget, Path cachesDir,
            List<Path> modified, List<Path> removed,
            Path rootProject, Path buildDir, String moduleName,
            DiagnosticSink sink, Texts texts)
            throws IOException, ReflectiveOperationException {
        Files.createDirectories(outputDir);
        if (sources.isEmpty()) {
            return new KotlinIncremental.Result(
                    new CompileResult(true, List.of(texts.noKotlinSources()), 0), 0);
        }
        if (!incrementalAvailable()) {
            // Le filet de sécurité (v0.4.9) : les appelants sérieux ne passent
            // JAMAIS par ici sur ART (cachesDir nul au travailleur, compilateur
            // complet en local) — un appelant oublieux reçoit l'indisponibilité
            // FRANCHE du chemin, pas l'exception du runner en pleine figure.
            throw new ReflectiveOperationException(
                    "ART — le compilateur vit dexé, le runner incrémental ne"
                            + " peut pas localiser ses ressources");
        }
        keepEnvironmentAlive();
        Prepared prepared = prepare(sources, sourcesJava, classpath, platform,
                jarCompiler, plugins, outputDir, jvmTarget, sink, texts, false,
                moduleName);
        if (prepared.failure() != null) {
            return new KotlinIncremental.Result(prepared.failure(), 0);
        }
        return KotlinIncremental.compile(cachesDir, prepared.argsCli(),
                sources, sourcesJava, modified, removed, rootProject, buildDir,
                outputDir, moduleName, sink, texts);
    }

    /**
     * Cherche une méthode publique par NOM et par forme (nombre de paramètres +
     * prédicat) — les signatures génériques de CLITool sont effacées, un getMethod
     * par type exact échouerait selon la version du compilateur.
     */
    private static Method methodPerShape(Class<?> clazz, String name, int parameters,
                                          java.util.function.Predicate<Class<?>[]> shape)
            throws NoSuchMethodException {
        for (Method method : clazz.getMethods()) {
            if (!name.equals(method.getName())
                    || method.getParameterCount() != parameters) {
                continue;
            }
            if (shape.test(method.getParameterTypes())) {
                return method;
            }
        }
        throw new NoSuchMethodException(name + "(" + parameters
                + " paramètres, forme attendue) introuvable sur " + clazz.getName()
                + " — version de kotlin-compiler inattendue");
    }

    /**
     * Indique si un fichier est une source Kotlin.
     *
     * @param chemin fichier à tester.
     * @return {@code true} pour un {@code .kt}.
     */
    public static boolean isSourceKotlin(Path path) {
        return path.getFileName().toString().endsWith(SUFFIXED_KOTLIN);
    }

    /**
     * Indique si un fichier est une source Java (compilation jointe).
     *
     * @param chemin fichier à tester.
     * @return {@code true} pour un {@code .java}.
     */
    public static boolean isSourceJava(Path path) {
        return path.getFileName().toString().endsWith(SUFFIXED_JAVA);
    }

    /**
     * Message d'absence de la bibliothèque standard Kotlin au classpath, ou
     * {@code null} si elle y est : soit le jar du moteur la porte (JVM de test,
     * localisé par {@link #jarDeLaClasse}), soit le classpath de compilation
     * contient un jar {@code kotlin-stdlib*.jar} (dépendance Maven du module,
     * seul chemin sur l'appareil). Testable indépendamment du classloader.
     *
     * @param stdlibMoteur jar de la stdlib localisé sur le classpath du moteur.
     * @param classpath    classpath de compilation complet (plate-forme comprise).
     * @return le message d'erreur, ou null si la stdlib est présente.
     */
    static String problemStdlib(Path stdlibEngine, List<Path> classpath) {
        if (stdlibEngine != null) {
            return null;
        }
        for (Path entered : classpath) {
            String name = entered.getFileName().toString();
            if (name.endsWith(".jar") && name.startsWith("kotlin-stdlib")) {
                return null;
            }
        }
        return "bibliothèque standard Kotlin absente du classpath — déclarez la "
                + "dépendance Maven org.jetbrains.kotlin:kotlin-stdlib pour ce "
                + "module dans forge.json (le compilateur du moteur ne fournit "
                + "pas la stdlib)";
    }

    /**
     * Demande au compilateur de garder son environnement applicatif entre les
     * compilations : {@code kotlin.environment.keepalive}, propriété publique
     * lue à la PREMIÈRE création de l'environnement — sans elle, chaque build
     * re-dresse l'environnement et relit tous les jars du classpath (motif du
     * moteur de référence, KotlinEnvironmentKeepAlive). Idempotente, ne remplace
     * jamais un choix explicite de l'hôte.
     */
    private static void keepEnvironmentAlive() {
        if (System.getProperty(PROPERTY_KEEPALIVE) == null) {
            System.setProperty(PROPERTY_KEEPALIVE, "true");
        }
    }

    /**
     * Localise le jar qui porte une classe, sur le classpath du moteur (réflexion
     * inverse : la ressource sert son archive). Utilisé pour poser la bibliothèque
     * standard Kotlin au classpath de compilation.
     *
     * @param nomCanonique classe à chercher (ex. {@code kotlin.jvm.internal.Intrinsics}).
     * @return le chemin du jar, ou {@code null} si le chargeur ne l'expose pas.
     */
    static Path jarOfClazz(String nameCanonical) {
        try {
            java.net.URL resource = KotlinCompiler.class.getClassLoader().getResource(
                    nameCanonical.replace('.', '/') + ".class");
            if (resource == null || !"jar".equals(resource.getProtocol())) {
                return null;
            }
            String path = resource.getPath();
            int separator = path.indexOf("!/");
            if (separator <= 0) {
                return null;
            }
            String raw = path.substring(0, separator);
            // Le chemin d'une URL jar EMBARQUE le schéma interne (« file:/… ») :
            // le retirer, sinon Path.of fabrique un chemin inexistant. Le bug —
            // concret, trouvé par la sonde du worker de test v0.2.11 — faisait
            // renvoyer null PARTOUT, même sur la JVM : la stdlib n'était jamais
            // posée au classpath de compilation, seuls les builtins (chargés du
            // chargeur, pas d'un « home ») permettaient de compiler.
            if (raw.startsWith("file:")) {
                raw = raw.substring("file:".length());
            }
            Path jar = Path.of(java.net.URLDecoder.decode(
                    raw, java.nio.charset.StandardCharsets.UTF_8));
            return java.nio.file.Files.isRegularFile(jar) ? jar : null;
        } catch (Exception notFound) {
            return null;
        }
    }

    /** Classe du compilateur, ou {@code null} si absente. */
    private static Class<?> clazzCompiler() {
        try {
            return Class.forName(CLAZZ_COMPILER);
        } catch (ClassNotFoundException absent) {
            return null;
        }
    }

    /**
     * Vérifie que l'ombre Forge du conteneur Unsafe du compilateur (tolérante aux
     * API cachées d'ART — {@code copyMemory} notamment, rapport v0.2.12) est bien
     * la classe que le chargeur retient : elle porte le champ marqueur
     * {@code SHADOW_FORGE}, absent de l'originale. Ne s'exécute que sur ART (sur
     * JVM, l'originale fonctionne et l'ombre n'a rien à sauver… mais elle est
     * quand même première, et les tests la traversent).
     */
    private static boolean shadowUnsafeActive() {
        try {
            Class<?> shadow = Class.forName(
                    "org.jetbrains.kotlin.com.intellij.util.containers.Unsafe");
            shadow.getField("SHADOW_FORGE");
            return true;
        } catch (Throwable stepShadow) {
            return false;
        }
    }

    // ---- Le document du travailleur chaud (chantier 1) -----------------------

    /** Le marqueur du document d'arguments Kotlin du travailleur. */
    static final String MARKER_KOTLIN_ARGS = "forge-ktl-args 1";

    /** Les arguments Kotlin sérialisés pour le travailleur chaud. */
    record KotlinArgs(List<Path> sources, List<Path> sourcesJava,
                      List<Path> classpath, List<Path> platform,
                      Path jarCompiler, List<Path> plugins, Path outputDir,
                      int jvmTarget, Texts texts, Path cachesDir,
                      List<Path> modified, List<Path> removed,
                      Path rootProject, Path buildDir, String moduleName) {
    }

    /**
     * Le document d'arguments Kotlin EN TEXTE (chantier 1) : le travailleur
     * chaud reçoit SES arguments dans ce format sur le canal privé — le motif
     * du document du fourche ECJ ({@link HeadlessCompilerFork}), une valeur
     * par ligne, chemins absolus échappés. Les deux bouts vivent dans le même
     * paquet : pas de numéro de version au-delà du marqueur.
     */
    static String documentArgsKotlin(List<Path> sources, List<Path> sourcesJava,
                                     List<Path> classpath, List<Path> platform,
                                     Path jarCompiler, List<Path> plugins,
                                     Path outputDir, int jvmTarget, Texts texts) {
        return documentArgsKotlin(sources, sourcesJava, classpath, platform,
                jarCompiler, plugins, outputDir, jvmTarget, texts, null,
                List.of(), List.of(), null, null, null);
    }

    /**
     * Le document d'arguments Kotlin, forme INCRÉMENTALE (chantier 2.B) : les
     * champs du runner (répertoire des caches, diff des sources, racines des
     * chemins relocalisables) suivent les champs historiques — un travailleur
     * ancien les ignore et sert la compilation complète, jamais un résultat
     * faux.
     */
    static String documentArgsKotlin(List<Path> sources, List<Path> sourcesJava,
                                     List<Path> classpath, List<Path> platform,
                                     Path jarCompiler, List<Path> plugins,
                                     Path outputDir, int jvmTarget, Texts texts,
                                     Path cachesDir, List<Path> modified,
                                     List<Path> removed, Path rootProject,
                                     Path buildDir, String moduleName) {
        StringBuilder writer = new StringBuilder();
        writer.append(MARKER_KOTLIN_ARGS).append('\n');
        writer.append("jvm ").append(jvmTarget).append('\n');
        writer.append("texts ").append(texts.name()).append('\n');
        writer.append("out ").append(absolu(outputDir)).append('\n');
        writer.append("kotlinhome ")
                .append(jarCompiler == null ? "-" : absolu(jarCompiler)).append('\n');
        writer.append("module ").append(moduleName == null ? "-" : moduleName)
                .append('\n');
        if (cachesDir != null) {
            writer.append("ic ").append(absolu(cachesDir)).append('\n');
            writer.append("rootprj ")
                    .append(rootProject == null ? "-" : absolu(rootProject))
                    .append('\n');
            writer.append("builddir ")
                    .append(buildDir == null ? "-" : absolu(buildDir))
                    .append('\n');
            for (Path path : modified) {
                writer.append("mod ").append(absolu(path)).append('\n');
            }
            for (Path path : removed) {
                writer.append("rem ").append(absolu(path)).append('\n');
            }
        }
        for (Path source : sources) {
            writer.append("srcK ").append(absolu(source)).append('\n');
        }
        for (Path source : sourcesJava) {
            writer.append("srcJ ").append(absolu(source)).append('\n');
        }
        for (Path library : classpath) {
            writer.append("lib ").append(absolu(library)).append('\n');
        }
        for (Path plateforme : platform) {
            writer.append("platform ").append(absolu(plateforme)).append('\n');
        }
        for (Path plugin : plugins) {
            if (plugin != null) {
                writer.append("plugin ").append(absolu(plugin)).append('\n');
            }
        }
        return writer.toString();
    }

    /**
     * Le document d'arguments Kotlin DEPUIS un texte — l'inverse exact de
     * {@link #documentArgsKotlin}. Les clés inconnues sont ignorées (un
     * travailleur d'aujourd'hui lit les documents d'un moteur de demain).
     */
    static KotlinArgs parseArgsKotlin(String document) throws IOException {
        List<Path> sources = new ArrayList<>();
        List<Path> sourcesJava = new ArrayList<>();
        List<Path> classpath = new ArrayList<>();
        List<Path> platform = new ArrayList<>();
        List<Path> plugins = new ArrayList<>();
        List<Path> modified = new ArrayList<>();
        List<Path> removed = new ArrayList<>();
        int jvmTarget = 17;
        Texts texts = Texts.FRENCH;
        Path outputDir = null;
        Path jarCompiler = null;
        Path cachesDir = null;
        Path rootProject = null;
        Path buildDir = null;
        String moduleName = null;
        String[] lines = document.split("\n", -1);
        if (lines.length == 0 || !MARKER_KOTLIN_ARGS.equals(lines[0])) {
            throw new IOException("marqueur Kotlin inattendu : "
                    + (lines.length == 0 ? "(vide)" : lines[0]));
        }
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int espace = line.indexOf(' ');
            if (espace < 0) {
                continue;
            }
            String key = line.substring(0, espace);
            String value = HeadlessCompilerFork.unescape(
                    line.substring(espace + 1));
            switch (key) {
                case "jvm" -> jvmTarget = Integer.parseInt(value);
                case "texts" -> texts = Texts.valueOf(value);
                case "out" -> outputDir = Path.of(value);
                case "kotlinhome" -> jarCompiler =
                        "-".equals(value) ? null : Path.of(value);
                case "ic" -> cachesDir = Path.of(value);
                case "module" -> moduleName = "-".equals(value) ? null : value;
                case "rootprj" -> rootProject =
                        "-".equals(value) ? null : Path.of(value);
                case "builddir" -> buildDir =
                        "-".equals(value) ? null : Path.of(value);
                case "mod" -> modified.add(Path.of(value));
                case "rem" -> removed.add(Path.of(value));
                case "srcK" -> sources.add(Path.of(value));
                case "srcJ" -> sourcesJava.add(Path.of(value));
                case "lib" -> classpath.add(Path.of(value));
                case "platform" -> platform.add(Path.of(value));
                case "plugin" -> plugins.add(Path.of(value));
                default -> {
                    // Clé inconnue : ignorée.
                }
            }
        }
        if (outputDir == null || sources.isEmpty()) {
            throw new IOException("arguments Kotlin incomplets : sortie="
                    + outputDir + ", sources=" + sources.size());
        }
        return new KotlinArgs(sources, sourcesJava, classpath, platform,
                jarCompiler, plugins, outputDir, jvmTarget, texts, cachesDir,
                modified, removed, rootProject, buildDir, moduleName);
    }

    /** Le chemin absolu échappé d'une ligne de document. */
    private static String absolu(Path path) {
        return HeadlessCompilerFork.escape(
                path.toAbsolutePath().normalize().toString());
    }

    /**
     * Collecteur de messages proxyfié : chaque rapport devient un diagnostic Forge
     * (sévérité, fichier, ligne, colonne — lus par réflexion sur l'emplacement
     * réel du compilateur), la console texte reste en secours.
     *
     * <p><b>Sur APPAREIL (v0.4.9, rapport appareil)</b> : deux messages du
     * compilateur y sont STRUCTURELS et sans conséquence — le moteur vit
     * dexé, aucun JDK n'y a de disposition de classes. Ils étaient servis en
     * ERREUR/AVERTISSEMENT dans la console de builds pourtant RÉUSSIS ; ils
     * sont rétrogradés en INFO avec l'explication (jamais muets, règle 0.3).
     */
    static final class Collector implements InvocationHandler {

        private final DiagnosticSink sink;
        private final Texts texts;
        private final boolean onDevice;
        private int errors;

        Collector(DiagnosticSink sink, Texts texts, boolean onDevice) {
            this.sink = sink;
            this.texts = texts;
            this.onDevice = onDevice;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] arguments) {
            if (!"report".equals(method.getName()) || arguments == null
                    || arguments.length < 2) {
                if ("hasErrors".equals(method.getName())) {
                    return errors > 0;
                }
                return null; // clearErrors et défauts : rien à faire.
            }
            String severity = String.valueOf(arguments[0]);
            String text = String.valueOf(arguments[1]);
            Position position = position(
                    arguments.length > 2 ? arguments[2] : null);
            if (severity.startsWith("ERROR")) {
                if (onDevice
                        && text.startsWith("No class roots are found in the JDK path")) {
                    // Attendu sur appareil (v0.4.9) : la plate-forme
                    // (android.jar) porte java.*, la compilation suit son
                    // cours — ce n'est pas une erreur du projet.
                    sink.report(new Diagnostic(
                            jo.forge.api.BuildEvent.Severity.INFO,
                            position.file(), position.line(), position.column(),
                            "kotlinc", texts.kotlincNoJdkRootsOnDevice(text),
                            TOOL));
                    return null;
                }
                errors++;
                sink.report(new Diagnostic(jo.forge.api.BuildEvent.Severity.ERROR,
                        position.file(), position.line(), position.column(),
                        "kotlinc", text, TOOL));
            } else if (severity.startsWith("WARNING")
                    || severity.startsWith("STRONG_WARNING")) {
                if (onDevice && text.startsWith(
                        "Your JDK doesn't seem to support mapped buffer unmapping")
                        && JAR_FS_ON_DEVICE_SAID.compareAndSet(false, true)) {
                    // Rapport appareil v0.4.13 (§2.4.5) : l'info se dit UNE
                    // fois par processus — un projet multi-modules la répétait
                    // à CHAQUE compileKotlin, une fois suffit (l'état est
                    // stable : la version ancienne du système de fichiers JAR
                    // y sert, sans effet sur le résultat).
                    // Attendu sur appareil (v0.4.9) : la version ancienne du
                    // système de fichiers JAR y sert, sans effet sur le
                    // résultat.
                    sink.report(new Diagnostic(
                            jo.forge.api.BuildEvent.Severity.INFO,
                            position.file(), position.line(), position.column(),
                            "kotlinc", texts.kotlincJarFsOnDevice(), TOOL));
                    return null;
                }
                sink.report(new Diagnostic(jo.forge.api.BuildEvent.Severity.WARNING,
                        position.file(), position.line(), position.column(),
                        "kotlinc", text, TOOL));
            } else if (severity.startsWith("EXCEPTION")) {
                // R6 (constat L-8) : une EXCEPTION du compilateur est une
                // erreur INTERNE — jamais rétrogradée en info invisible au
                // niveau par défaut.
                errors++;
                sink.report(new Diagnostic(jo.forge.api.BuildEvent.Severity.ERROR,
                        position.file(), position.line(), position.column(),
                        "kotlinc", "exception du compilateur : " + text, TOOL));
            } else if (!"INFO".equals(severity) && !"LOGGING".equals(severity)) {
                sink.report(new Diagnostic(jo.forge.api.BuildEvent.Severity.INFO,
                        position.file(), position.line(), position.column(),
                        "kotlinc", text, TOOL));
            }
            return null;
        }

        /** Position d'un diagnostic (fichier vide et zéros si non localisé). */
        private record Position(String file, int line, int column) {

            Position {
                file = file == null ? "" : file;
            }
        }

        /**
         * Position (fichier, ligne, colonne) d'un emplacement de compilateur, lue
         * par réflexion — {@code CompilerMessageLocation.getPath()/getLine()/getColumn()}.
         */
        private static Position position(Object location) {
            if (location == null) {
                return new Position("", 0, 0);
            }
            try {
                String file = (String) location.getClass()
                        .getMethod("getPath").invoke(location);
                int line = (int) location.getClass()
                        .getMethod("getLine").invoke(location);
                int column = (int) location.getClass()
                        .getMethod("getColumn").invoke(location);
                return new Position(file, Math.max(0, line), Math.max(0, column));
            } catch (Exception unreadable) {
                return new Position("", 0, 0); // Emplacement non localisé.
            }
        }
    }

    /** Résultat d'une compilation. */
    public record CompileResult(boolean success, List<String> consoleLines,
                                int errorCount) {
    }
}

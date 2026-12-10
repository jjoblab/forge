package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipFile;

/**
 * Passeur KSP2 : le frontal autonome de Kotlin Symbol Processing, chargé par
 * RÉFLEXION dans un chargeur ISOLÉ — le motif du composant compilateur Kotlin
 * (D-24). C'est le mur de la v0.4.3 qui tombe : les processeurs Kotlin
 * ({@code ksp 'g:a:v'}) S'EXÉCUTENT, avant les compilations, et leurs sources
 * générées rejoignent la compilation jointe du module.
 *
 * <p><b>Pourquoi le frontal AUTONOME et pas kapt</b> (décision D-28, l'architecture
 * du moteur de référence — REF-167 et suivants) : kapt exige le frontal javac et
 * sa génération de stubs — invivable
 * sous un moteur qui compile par ECJ et kotlinc embarqués, et lent partout
 * ailleurs. KSP2, lui, expose une entrée autonome de BIBLIOTHÈQUE —
 * {@code KotlinSymbolProcessing(KSPConfig, providers, logger).execute()} — qui
 * analyse Kotlin et Java par sa propre copie RELOCALISÉE de l'API d'analyse
 * (préfixe {@code ksp/} : aucune collision avec le compilateur embarqué du
 * moteur). Une seule mécanique, tout l'écosystème moderne : Room, Moshi,
 * kotlin-inject…</p>
 *
 * <p><b>Le chargeur isolé</b> : le passeur ne connaît AUCUNE classe KSP à la
 * compilation — ni l'API fine ({@code symbol-processing-api}),
 * {@code KSPConfig} ({@code symbol-processing-common-deps}), ni le frontal
 * ({@code symbol-processing-aa-embeddable}, ~61 Mo) ne sont des dépendances du
 * moteur. Les trois jars sont localisés sur le classpath du moteur
 * ({@link KotlinCompiler#jarOfClazz} — même sonde que le plugin Compilateur
 * Compose), le chargeur enfant les porte AVEC les jars de processeurs du
 * module, et tout passe par la réflexion : la découverte des fournisseurs,
 * la construction du {@code KSPJvmConfig}, le journal proxyfié, l'appel
 * d'{@code execute()}. Sur l'appareil, où le composant n'est pas encore
 * distribué, la tâche échoue du PREMIER message honnête (jamais d'un
 * {@code NoClassDefFoundError} nu) — voir {@link #jarsRunner()}.</p>
 *
 * <p><b>Trois leçons mesurées</b> (sondage v0.4.4 sur Room 2.7.0 + KSP
 * 2.0.21-1.0.28, confirmées par l'architecture observée) :
 * <ul>
 *   <li>la découverte des fournisseurs lit {@code META-INF/services} des jars
 *       ORIGINAUX (jamais {@code ServiceLoader} : le dexage des ressources
 *       d8 abandonne les descripteurs — la lecture directe y survivra) ;</li>
 *   <li>le {@code KSPLogger} COMPTE les erreurs : KSP2 peut rendre un code de
 *       sortie OK alors qu'un processeur a journalisé une erreur (et donc
 *       avorté sa génération) — une erreur comptée échoue la tâche même si
 *       le code dit OK ;</li>
 *   <li>la locale FORMAT est épinglée sur {@code Locale.ROOT} le temps du
 *       passage : KotlinPoet formate les littéraux numériques avec la locale
 *       par défaut — une locale à chiffres non latins produit du code que
 *       kotlinc refuse ligne par ligne.</li>
 * </ul></p>
 *
 * <p><b>La sortie</b> : les sources générées vivent sous
 * {@code <module>/build/generated/sources/ksp/{kotlin,java,resources}} — la
 * racine des sources du module s'agrandit, les compilations aval la
 * collectent. Le répertoire des classes générées et les caches vivent HORS
 * de cette racine ({@code generated/ksp-state/}) : jamais collectés comme
 * sources, jamais dans l'empreinte des compilations.</p>
 */
final class KspRunner {

    private KspRunner() {
    }

    /** L'outil émetteur des diagnostics des processeurs. */
    static final String TOOL = "ksp";

    /** La version du language analysée par le frontal (celle du compilateur embarqué). */
    static final String LANGUAGE_VERSION = "2.0";

    /** La classe d'entrée du frontal autonome (jamais référencée en dur). */
    private static final String CLAZZ_RUNNER =
            "com.google.devtools.ksp.impl.KotlinSymbolProcessing";

    /** La classe fine du SPI, portée par symbol-processing-api. */
    private static final String CLAZZ_PROVIDER =
            "com.google.devtools.ksp.processing.SymbolProcessorProvider";

    /** La classe de configuration, portée par symbol-processing-common-deps. */
    private static final String CLAZZ_CONFIG =
            "com.google.devtools.ksp.processing.KSPConfig";

    /** Le plafond de lignes de pile rendues à un écrasement du frontal. */
    private static final int MAX_LINES_CRASH = 40;

    /**
     * Le résultat d'un passage KSP. {@code incrementalUsed} : le passage a
     * tourné par le chemin incrémental du frontal ({@code setIncremental}) —
     * un passage COMPLET l'emprunte AUSSI (toutes les sources y passent pour
     * modifiées : le motif du plugin Gradle, les caches d'ORIGINES se
     * bâtissent dès le complet, sans quoi une suppression qui suit un
     * complet ne saurait jamais délier un généré de sa source disparue).
     * {@code fallbackDetail} : le plan incrémental a replié (frontal sans
     * {@code setIncremental}) — la raison, dite en avertissement par la
     * tâche.
     */
    record Result(boolean success, int errors, int warnings,
                  int generatedKotlin, int generatedJava, int generatedResources,
                  List<String> consoleLines, boolean incrementalUsed,
                  String fallbackDetail) {

        /** Le nombre total de fichiers générés (Kotlin, Java, ressources). */
        int generatedTotal() {
            return generatedKotlin + generatedJava + generatedResources;
        }

        /** Le résultat historique (passage complet, sans repli dit). */
        Result(boolean success, int errors, int warnings,
               int generatedKotlin, int generatedJava, int generatedResources,
               List<String> consoleLines) {
            this(success, errors, warnings, generatedKotlin, generatedJava,
                    generatedResources, consoleLines, false, null);
        }
    }

    /**
     * Le plan incrémental d'un passage (chantier 2.C) : les sources
     * modifiées ou nouvelles et les disparues, calculées par le MOTEUR (l'état
     * {@code ksp-incr.bin}) — le frontal les reçoit par
     * {@code setModifiedSources}/{@code setRemovedSources} et sa mécanique
     * interne (caches d'origines, processeurs non isolants) fait le reste.
     */
    record Increment(boolean enabled, List<Path> modified, List<Path> removed) {

        /** Le plan COMPLET : sorties et caches purgés, toutes les sources
         * passent pour modifiées — le moteur reste maître du repli. */
        static final Increment FULL = new Increment(false, List.of(), List.of());
    }

    /**
     * Exécute KSP2 sur les sources d'un module.
     *
     * @param module        nom du module (le {@code moduleName} de KSP, les messages).
     * @param texts         le catalogue de messages de la langue du build.
     * @param sourcesKotlin fichiers {@code .kt} du module.
     * @param sourcesJava   fichiers {@code .java} du module.
     * @param sourcesRoots  répertoires sources RACINES du module (KSP analyse des
     *                      RACINES, pas des listes de fichiers — inférence de
     *                      paquet et parcours de répertoires).
     * @param libraries     le classpath d'analyse (classes des frères + jars
     *                      Maven résolus + bibliothèque de plate-forme :
     *                      {@code android.jar} d'un module Android change la
     *                      plateforme cible perçue par les processeurs — mesuré
     *                      sur Room, les DAO non suspendus n'y passent QUE
     *                      sur une plateforme Android).
     * @param jarsProcessors jars du chemin de processeurs (résolus par Maven).
     * @param outputDir     la racine des sources générées
     *                      ({@code generated/sources/ksp}).
     * @param stateDir      répertoire des états hors sources (classes générées,
     *                      caches).
     * @param sink          puits des diagnostics structurés.
     * @param projectDir    répertoire du projet (base des chemins relatifs de KSP).
     * @param options       options passées aux processeurs (v0.4.5 : la promesse
     *                      Hilt {@code disableAndroidSuperclassValidation} quand
     *                      la réécriture post-compilation est active, D-29).
     * @param engineHome    répertoire du moteur installé (composant
     *                      {@code ksp} de l'appareil), ou null.
     * @return le résultat du passage.
     * @throws IOException si la préparation des répertoires échoue.
     * @throws IllegalStateException si le frontal est absent (mur honnête),
     *                               si aucun fournisseur n'est découvert, ou si
     *                               le passage échoue.
     */
    static Result run(String module, Texts texts,
                       List<Path> sourcesKotlin, List<Path> sourcesJava,
                       List<Path> sourcesRoots, List<Path> libraries,
                       List<Path> jarsProcessors, Path outputDir, Path stateDir,
                       DiagnosticSink sink, Path projectDir,
                       Map<String, String> options, Path engineHome)
            throws IOException {
        return run(module, texts, sourcesKotlin, sourcesJava, sourcesRoots,
                libraries, jarsProcessors, outputDir, stateDir, sink,
                projectDir, options, engineHome, Increment.FULL);
    }

    /**
     * Exécute KSP2 sur les sources d'un module, selon le PLAN incrémental
     * (chantier 2.C).
     *
     * @param increment le plan : {@link Increment#FULL} pour le passage
     *                  complet historique (sorties et caches purgés, toutes
     *                  les sources passent pour modifiées), ou le diff du
     *                  moteur ({@code enabled} à vrai) — les caches du
     *                  frontal sont ALORS conservés : c'est le gain.
     * @see #run(String, Texts, List, List, List, List, List, Path, Path, DiagnosticSink, Path, Map, Path)
     */
    static Result run(String module, Texts texts,
                       List<Path> sourcesKotlin, List<Path> sourcesJava,
                       List<Path> sourcesRoots, List<Path> libraries,
                       List<Path> jarsProcessors, Path outputDir, Path stateDir,
                       DiagnosticSink sink, Path projectDir,
                       Map<String, String> options, Path engineHome,
                       Increment increment)
            throws IOException {
        List<Path> jarsRunner = jarsRunner(engineHome);
        if (jarsRunner.isEmpty()) {
            // Le mur honnête : sans frontal sur le classpath du moteur NI en
            // composant installé (lib/ksp.jar), la génération ne peut pas
            // avoir lieu — le message dit la limite, pas un
            // NoClassDefFoundError nu trois tâches plus tard.
            throw new IllegalStateException(texts.kspRunnerMissing(module));
        }
        if (sourcesKotlin.isEmpty() && sourcesJava.isEmpty()) {
            return new Result(true, 0, 0, 0, 0, 0, List.of());
        }

        List<Path> jarsChargeur = new ArrayList<>(jarsRunner);
        for (Path jar : jarsProcessors) {
            if (Files.isRegularFile(jar)) {
                jarsChargeur.add(jar);
            }
        }
        // Le parent porte la stdlib et les classes du moteur ; sur l'appareil il
        // porte AUSSI le frontal — le composant ksp (lib/ksp.jar, DEXÉ) y est
        // posé au classpath par la session, et la délégation parente charge ses
        // classes (jamais les octets .class du jar, qui n'y sont pas définis).
        // Sur la JVM de développement, le frontal vient du classpath de test.
        // Côté enfant, le frontal porte sa propre API d'analyse RELOCALISÉE
        // (ksp/…) : aucune collision parent/enfant, les types du SPI
        // (KSPConfig, fournisseurs, journal) vivent TOUS côté enfant — la
        // réflexion n'exige aucune identité de types à travers la frontière.
        //
        // Rapport du 2026-12-09, deuxième session (kotlin-hilt) : SUR
        // L'APPAREIL, les jars des processeurs ne se chargent pas (octets
        // .class indéfinissables — le mur documenté depuis v0.2.14) :
        // ChargeurProcesseurs les DEXE par le d8 du moteur (fusion
        // dédoublonnée, cache par somme, jar read-only W^X) et les sert par
        // DexClassLoader — la génération KSP y devient POSSIBLE ; la JVM de
        // développement garde son chargeur d'URLs historique.
        List<String> console = new ArrayList<>();
        ClassLoader chargeur = ChargeurProcesseurs.chargeur(module, jarsChargeur,
                KspRunner.class.getClassLoader(),
                outputDir.resolveSibling("ksp-processeurs-dexes"), console, texts);
        if (EcjCompiler.onArt() && !shadowFrontalActive()) {
            // Garde franche v0.4.15 : la SECONDE ombre d'Unsafe — le paquet
            // RELOCALISÉ du frontal (ksp.com.intellij..., rapport appareil du
            // 2026-12-09 : l'initialiseur avide de l'original meurt sur
            // copyMemory, API cachée d'ART, et emporte tout le frontal). Elle
            // vit dans engine.jar, PREMIER du classpath moteur.
            throw new IllegalStateException(texts.kspUnsafeShadowInactive());
        }
        try (var ignored = fermeture(chargeur)) {

            // Le plan et la SONDE : le frontal suit l'incrémental chaque fois
            // qu'il l'expose (setIncremental) — un frontal plus ancien replie
            // FRANCHEMENT (caches vidés, toutes les sources pour modifiées, la
            // raison DITE par la tâche).
            //
            // Les SORITES sont purgées À CHAQUE passage — le geste exact du
            // plugin Gradle (KspAATask : « outputBaseDir.deleteRecursively() »
            // avant chaque exécution, TODO assumé du frontal) : le frontal y
            // répond lui-même — il RÉTABLIT depuis ses SAUVEGARDES
            // (caches/backups, copiées avec horodatage) les générés des
            // sources INTACTES et n'y remet que les sales. Purger les sorties
            // sans garder les caches casserait le cycle ; garder les sorties
            // sans purger y laisse les orphelins (le supprimé n'y serait jamais
            // délié) : le moteur fait COMME Gradle, ni plus ni moins.
            //
            // Les CACHES (état d'incrémental du frontal : origines des générés,
            // sauvegardes, marqueur de fraîcheur) ne survivent qu'aux passages
            // INCRÉMENTAUX — un plan complet (premier build, contexte changé,
            // moitié du module) les vide : le frontal repart en traitement
            // complet interne, DIT par la tâche.
            boolean planIncremental = increment != null && increment.enabled();
            boolean supports = supportsIncremental(chargeur);
            String fallbackDetail = null;
            if (planIncremental && !supports) {
                fallbackDetail = "frontal sans setIncremental";
            }
            Path kotlinOut = outputDir.resolve("kotlin");
            Path javaOut = outputDir.resolve("java");
            Path resourcesOut = outputDir.resolve("resources");
            effacer(outputDir);
            if (!planIncremental || !supports) {
                // Le monde neuf des caches : un état que le contexte ne
                // couvre plus est un état qui ment.
                effacer(stateDir);
            }
            Files.createDirectories(kotlinOut);
            Files.createDirectories(javaOut);
            Files.createDirectories(resourcesOut);
            Files.createDirectories(stateDir);

            List<Object> providers = fournisseurs(module, jarsProcessors,
                    chargeur, console, texts);
            if (providers.isEmpty()) {
                throw new IllegalStateException(texts.kspNoProviders(module,
                        (int) jarsProcessors.stream().filter(Files::isRegularFile).count()));
            }

            List<Path> sourcesModified;
            List<Path> sourcesRemoved;
            if (planIncremental && supports) {
                sourcesModified = increment.modified();
                sourcesRemoved = increment.removed();
            } else {
                // Un passage complet prépare les caches du frontal (le motif
                // du plugin Gradle : caches vides, TOUT est sale au premier
                // build) — le marqueur de fraîcheur et les origines s'y
                // bâtissent, le passage INCRÉMENTAL suivant en vit.
                List<Path> everything = new ArrayList<>(sourcesKotlin);
                everything.addAll(sourcesJava);
                sourcesModified = everything;
                sourcesRemoved = List.of();
            }
            Object config = configuration(module, sourcesRoots, libraries,
                    outputDir, stateDir, projectDir, chargeur, options,
                    supports, sourcesModified, sourcesRemoved);
            Counter counter = new Counter(console, sink);
            Object logger = Proxy.newProxyInstance(chargeur,
                    new Class<?>[]{chargeur.loadClass(
                            "com.google.devtools.ksp.processing.KSPLogger")},
                    counter);

            // L'invocation du frontal — sous l'épinglage de locale FORMAT : les
            // générateurs formulent des littéraux avec la locale par défaut, une
            // locale à chiffres non latins produit du code incompilable.
            Locale saved = Locale.getDefault(Locale.Category.FORMAT);
            Locale.setDefault(Locale.Category.FORMAT, Locale.ROOT);
            Object exit;
            try {
                Class<?> runnerClass = chargeur.loadClass(CLAZZ_RUNNER);
                Object runner = runnerClass.getConstructors()[0]
                        .newInstance(config, providers, logger);
                exit = runnerClass.getMethod("execute").invoke(runner);
            } finally {
                Locale.setDefault(Locale.Category.FORMAT, saved);
            }

            boolean exitOk = exit instanceof Enum<?> code
                    && "OK".equals(code.name());
            int generatedKotlin = count(kotlinOut);
            int generatedJava = count(javaOut);
            int generatedResources = count(resourcesOut);
            boolean success = exitOk && counter.errors == 0;
            if (!exitOk) {
                console.add("ksp: exit=" + (exit == null ? "null"
                        : ((Enum<?>) exit).name()));
            }
            return new Result(success, counter.errors, counter.warnings,
                    generatedKotlin, generatedJava, generatedResources,
                    List.copyOf(console), supports, fallbackDetail);
        } catch (java.lang.reflect.InvocationTargetException failure) {
            // L'écrasement DU frontal traverse : la cause réelle (dépouillée de
            // son habillage réflexif, dont le message est nul). Rapport appareil
            // v0.4.13, §2.4.6 (réforme D-44) : UN SEUL diagnostic d'erreur —
            // la première ligne de la cause. La pile ENTIÈRE part au journal
            // DEBUG (l'exécuteur la rend via failureStack, une ligne par
            // entrée, et la trace JSON la garde) : « 33 errors » pour une pile
            // de 33 lignes, c'était un compteur faux — la cause se compte
            // UNE fois.
            Throwable cause = causeOf(failure);
            String detail = cause.getMessage() == null
                    || cause.getMessage().isBlank()
                    ? "(" + cause.getClass().getName() + ")"
                    : cause.getMessage();
            // Rapport appareil du 2026-12-09 (19:01, kotlin-hilt) : sur ART,
            // le frontal relocalisé cherche ses ressources .class dans le jar
            // dexé — elles n'y sont plus. Les marqueurs posés par le packager
            // (ComponentsPackager.MARQUEURS_RESSOURCES_KSP) les rendent
            // localisables ; un composant installé SANS eux (moteur plus
            // ancien, réparation incomplète) mérite le message qui dit la
            // réparation, pas l'effet.
            if (detail.startsWith("Resource not found: /ksp/")) {
                String message = texts.kspResourceMarkersMissing(module);
                sink.report(Diagnostic.error(TOOL, message));
                throw new IllegalStateException(message, cause);
            }
            sink.report(Diagnostic.error(TOOL, detail));
            throw new IllegalStateException(texts.kspCrashed(module, detail),
                    cause);
        } catch (IllegalStateException | IOException failure) {
            throw failure;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(texts.kspCrashed(module,
                    failure.getMessage()), failure);
        }
    }

    /**
     * Les jars du frontal : sur le classpath du moteur d'abord (la JVM de
     * développement et les tests) — l'embarquable de l'API d'analyse (le
     * frontal), l'API fine, la configuration, trois sondes
     * {@link KotlinCompiler#jarOfClazz} — puis, à défaut, le COMPOSANT
     * installé de l'appareil ({@code lib/ksp.jar}, v0.4.5 : le jar dexé n'a
     * plus d'entrées {@code .class}, la sonde par classe y rend vide — c'est
     * le FICHIER qui localise, motif du compilateur Kotlin ; ses classes sont
     * servies par la délégation parente, le chargeur de la VM moteur porte le
     * composant). Les DEUX absents : liste vide, la tâche échoue du message
     * honnête.
     *
     * @param engineHome répertoire du moteur installé (peut être null).
     * @return les jars (runner, API, configuration), vide si le frontal est
     *         introuvable.
     * @throws IOException jamais (la sonde avale ses propres échecs).
     */
    public static List<Path> jarsRunner(Path engineHome) {
        List<Path> jars = new ArrayList<>();
        for (String className : List.of(CLAZZ_RUNNER, CLAZZ_PROVIDER, CLAZZ_CONFIG)) {
            Path jar = KotlinCompiler.jarOfClazz(className);
            if (jar != null && !jars.contains(jar)) {
                jars.add(jar);
            }
        }
        if (jars.size() == 3) {
            return jars;
        }
        // L'appareil : le composant ksp du moteur installé — le jar unique
        // DEXÉ (classes.dex + ressources conservées) que la session pose au
        // classpath de la VM moteur.
        if (engineHome != null) {
            Path jar = engineHome.resolve("lib").resolve("ksp.jar");
            if (Files.isRegularFile(jar)) {
                return List.of(jar);
            }
        }
        return List.of();
    }

    /**
     * Vérifie que l'ombre Forge du conteneur Unsafe du FRONTAL (le paquet
     * RELOCALISÉ {@code ksp.com.intellij.util.containers.Unsafe} de
     * l'embarquable — tolérante aux API cachées d'ART, {@code copyMemory}
     * notamment, rapport appareil du 2026-12-09) est bien la classe que le
     * chargeur retient : elle porte le champ marqueur {@code SHADOW_FORGE},
     * absent de l'originale. Même geste que la garde du compilateur
     * ({@code KotlinCompiler.shadowUnsafeActive}, v0.2.13) ; ne s'exécute que
     * sur ART — sur JVM l'originale fonctionne (et l'ombre est quand même
     * première : les bancs la traversent).
     */
    private static boolean shadowFrontalActive() {
        try {
            Class<?> shadow = Class.forName(
                    "ksp.com.intellij.util.containers.Unsafe");
            shadow.getField("SHADOW_FORGE");
            return true;
        } catch (Throwable stepShadow) {
            return false;
        }
    }

    /**
     * Les jars du frontal sur le classpath du moteur seul (sans moteur
     * installé) — la sonde historique, utilisée par l'oracle d'up-to-date des
     * tâches qui ne connaissent pas le répertoire installé.
     *
     * @return les jars (runner, API, configuration), vide si le frontal est
     *         absent du classpath.
     */
    public static List<Path> jarsRunner() {
        return jarsRunner(null);
    }

    // ---- Le document du travailleur chaud (chantier 1) -----------------------

    /** Le marqueur du document d'arguments KSP du travailleur. */
    static final String MARKER_KSP_ARGS = "forge-ksp-args 1";

    /** Les arguments KSP sérialisés pour le travailleur chaud. */
    record KspArgs(String module, Texts texts, List<Path> sourcesKotlin,
                   List<Path> sourcesJava, List<Path> sourcesRoots,
                   List<Path> libraries, List<Path> jarsProcessors,
                   Path outputDir, Path stateDir, Path projectDir,
                   Map<String, String> options, Path engineHome,
                   Increment increment) {
    }

    /**
     * Le document d'arguments KSP EN TEXTE (chantier 1) : le travailleur chaud
     * exécute le passage KSP dans son processus — tas dédié, JIT chaud, hors du
     * moteur. Le motif du document du fourche ECJ : une valeur par ligne,
     * chemins absolus échappés, clés inconnues ignorées par le bout qui lit.
     * Chantier 2.C : le plan incrémental y voyage ({@code ic},
     * {@code modified}, {@code removed}) — absent, le passage est complet
     * (un vieux travailleur reste honnête).
     */
    static String documentArgsKsp(String module, Texts texts,
                                  List<Path> sourcesKotlin, List<Path> sourcesJava,
                                  List<Path> sourcesRoots, List<Path> libraries,
                                  List<Path> jarsProcessors, Path outputDir,
                                  Path stateDir, Path projectDir,
                                  Map<String, String> options, Path engineHome,
                                  Increment increment) {
        Increment plan = increment == null ? Increment.FULL : increment;
        StringBuilder writer = new StringBuilder();
        writer.append(MARKER_KSP_ARGS).append('\n');
        writer.append("module ").append(HeadlessCompilerFork.escape(module)).append('\n');
        writer.append("texts ").append(texts.name()).append('\n');
        writer.append("out ").append(absolu(outputDir)).append('\n');
        writer.append("state ").append(absolu(stateDir)).append('\n');
        writer.append("project ").append(absolu(projectDir)).append('\n');
        writer.append("enginehome ")
                .append(engineHome == null ? "-" : absolu(engineHome)).append('\n');
        writer.append("ic ").append(plan.enabled() ? 1 : 0).append('\n');
        for (Path root : sourcesRoots) {
            writer.append("root ").append(absolu(root)).append('\n');
        }
        for (Path source : sourcesKotlin) {
            writer.append("srcK ").append(absolu(source)).append('\n');
        }
        for (Path source : sourcesJava) {
            writer.append("srcJ ").append(absolu(source)).append('\n');
        }
        for (Path library : libraries) {
            writer.append("lib ").append(absolu(library)).append('\n');
        }
        for (Path jar : jarsProcessors) {
            writer.append("processor ").append(absolu(jar)).append('\n');
        }
        for (Map.Entry<String, String> option : new TreeMap<>(options).entrySet()) {
            writer.append("option ").append(HeadlessCompilerFork.escape(
                    option.getKey() + "=" + option.getValue())).append('\n');
        }
        if (plan.enabled()) {
            for (Path source : plan.modified()) {
                writer.append("modified ").append(absolu(source)).append('\n');
            }
            for (Path source : plan.removed()) {
                writer.append("removed ").append(absolu(source)).append('\n');
            }
        }
        return writer.toString();
    }

    /**
     * Le document d'arguments KSP DEPUIS un texte — l'inverse exact de
     * {@link #documentArgsKsp}.
     */
    static KspArgs parseArgsKsp(String document) throws IOException {
        String module = "";
        Texts texts = Texts.FRENCH;
        List<Path> sourcesKotlin = new ArrayList<>();
        List<Path> sourcesJava = new ArrayList<>();
        List<Path> sourcesRoots = new ArrayList<>();
        List<Path> libraries = new ArrayList<>();
        List<Path> jarsProcessors = new ArrayList<>();
        Map<String, String> options = new LinkedHashMap<>();
        Path outputDir = null;
        Path stateDir = null;
        Path projectDir = null;
        Path engineHome = null;
        boolean ic = false;
        List<Path> modified = new ArrayList<>();
        List<Path> removed = new ArrayList<>();
        String[] lines = document.split("\n", -1);
        if (lines.length == 0 || !MARKER_KSP_ARGS.equals(lines[0])) {
            throw new IOException("marqueur KSP inattendu : "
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
                case "module" -> module = value;
                case "texts" -> texts = Texts.valueOf(value);
                case "out" -> outputDir = Path.of(value);
                case "state" -> stateDir = Path.of(value);
                case "project" -> projectDir = Path.of(value);
                case "enginehome" -> engineHome =
                        "-".equals(value) ? null : Path.of(value);
                case "ic" -> ic = "1".equals(value.trim());
                case "modified" -> modified.add(Path.of(value));
                case "removed" -> removed.add(Path.of(value));
                case "root" -> sourcesRoots.add(Path.of(value));
                case "srcK" -> sourcesKotlin.add(Path.of(value));
                case "srcJ" -> sourcesJava.add(Path.of(value));
                case "lib" -> libraries.add(Path.of(value));
                case "processor" -> jarsProcessors.add(Path.of(value));
                case "option" -> {
                    int egal = value.indexOf('=');
                    if (egal > 0) {
                        options.put(value.substring(0, egal),
                                value.substring(egal + 1));
                    }
                }
                default -> {
                    // Clé inconnue : ignorée.
                }
            }
        }
        if (outputDir == null || stateDir == null || projectDir == null) {
            throw new IOException("arguments KSP incomplets : sortie=" + outputDir
                    + ", état=" + stateDir + ", projet=" + projectDir);
        }
        return new KspArgs(module, texts, sourcesKotlin, sourcesJava,
                sourcesRoots, libraries, jarsProcessors, outputDir, stateDir,
                projectDir, options, engineHome,
                new Increment(ic, List.copyOf(modified), List.copyOf(removed)));
    }

    /**
     * Le document de résultat KSP : le document de résultat du fourche
     * (diagnostics, console, succès) PLUS la ligne {@code K} des compteurs
     * propres au passage (erreurs, avertissements, générés Kotlin/Java/
     * ressources) et la ligne {@code I} du chemin incrémental (0/1, la raison
     * du repli ou {@code -}) — les lignes inconnues sont ignorées par le
     * parse du fourche.
     */
    static String documentResultKsp(Result result,
                                    List<Diagnostic> diagnostics) {
        return HeadlessCompilerFork.documentResult(result.success(),
                result.consoleLines(), result.errors(), diagnostics)
                + "K\t" + result.errors() + "\t" + result.warnings() + "\t"
                + result.generatedKotlin() + "\t" + result.generatedJava()
                + "\t" + result.generatedResources() + "\n"
                + "I\t" + (result.incrementalUsed() ? 1 : 0) + "\t"
                + HeadlessCompilerFork.escape(result.fallbackDetail() == null
                        ? "-" : result.fallbackDetail()) + "\n";
    }

    /** Le résultat KSP d'un document : la base du fourche + les compteurs K
     * + le chemin incrémental I. */
    record KspPass(HeadlessCompilerFork.ForkResult base, int warnings,
                    int generatedKotlin, int generatedJava,
                    int generatedResources, boolean incrementalUsed,
                    String fallbackDetail) {
    }

    /**
     * Le document de résultat KSP DEPUIS un texte : le parse du fourche pour
     * la base (succès, console, diagnostics), la ligne {@code K} pour les
     * compteurs, la ligne {@code I} pour le chemin incrémental —
     * {@code null} si la base est illisible (une panne de protocole, pas un
     * résultat).
     */
    static KspPass parseResultKsp(String document) {
        HeadlessCompilerFork.ForkResult base =
                HeadlessCompilerFork.parseResultDocument(document);
        if (base == null) {
            return null;
        }
        int warnings = 0;
        int generatedKotlin = 0;
        int generatedJava = 0;
        int generatedResources = 0;
        boolean incrementalUsed = false;
        String fallbackDetail = null;
        for (String line : document.split("\n", -1)) {
            if (line.startsWith("K\t")) {
                String[] parts = line.split("\t");
                if (parts.length == 6) {
                    try {
                        warnings = Integer.parseInt(parts[2].trim());
                        generatedKotlin = Integer.parseInt(parts[3].trim());
                        generatedJava = Integer.parseInt(parts[4].trim());
                        generatedResources = Integer.parseInt(parts[5].trim());
                    } catch (NumberFormatException ignored) {
                        // Compteurs illisibles : zéros, la base reste la vérité.
                    }
                }
            }
            if (line.startsWith("I\t")) {
                String[] parts = line.split("\t", 3);
                if (parts.length == 3) {
                    incrementalUsed = "1".equals(parts[1].trim());
                    String detail = HeadlessCompilerFork.unescape(parts[2]);
                    fallbackDetail = "-".equals(detail) ? null : detail;
                }
            }
        }
        return new KspPass(base, warnings, generatedKotlin, generatedJava,
                generatedResources, incrementalUsed, fallbackDetail);
    }

    /** Le chemin absolu échappé d'une ligne de document. */
    private static String absolu(Path path) {
        return HeadlessCompilerFork.escape(
                path.toAbsolutePath().normalize().toString());
    }

    /**
     * Ferme ce qui se ferme : le chargeur d'URLs de la JVM rend ses poignées
     * de jars ; le {@code DexClassLoader} de l'appareil n'a rien à rendre.
     *
     * @param chargeur le chargeur du passage.
     * @return la fermeture différée (try-with-resources).
     */
    private static Fermeture fermeture(ClassLoader chargeur) {
        return new Fermeture(chargeur);
    }

    /** La fermeture différée d'un chargeur (celles qui se ferment, seulement). */
    private static final class Fermeture implements AutoCloseable {
        private final ClassLoader chargeur;

        private Fermeture(ClassLoader chargeur) {
            this.chargeur = chargeur;
        }

        @Override
        public void close() {
            if (chargeur instanceof URLClassLoader fermable) {
                try {
                    fermable.close();
                } catch (IOException rendu) {
                    // Les poignées se rendront avec le processus : rien à dire.
                }
            }
        }
    }

    /**
     * Découverte des fournisseurs : {@code META-INF/services} lu sur les jars
     * ORIGINAUX de processeurs — jamais {@code ServiceLoader} sur le chargeur
     * (les descripteurs de services ne survivent pas au dexage des
     * ressources : la lecture directe des jars est le chemin qui marchera
     * partout). Chaque classe est ensuite chargée et instanciée dans le
     * chargeur isolé.
     */
    private static List<Object> fournisseurs(String module, List<Path> jarsProcessors,
                                              ClassLoader chargeur,
                                              List<String> console, Texts texts) {
        String service = "META-INF/services/" + CLAZZ_PROVIDER;
        Set<String> names = new LinkedHashSet<>();
        for (Path jar : jarsProcessors) {
            if (!Files.isRegularFile(jar)) {
                continue;
            }
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                var entry = zip.getEntry(service);
                if (entry == null) {
                    continue;
                }
                try (var in = zip.getInputStream(entry)) {
                    for (String line : new String(in.readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8).split("\\R")) {
                        String name = line.split("#", 2)[0].trim();
                        if (!name.isEmpty()) {
                            names.add(name);
                        }
                    }
                }
            } catch (IOException unreadable) {
                console.add("ksp: jar de processeur illisible : " + jar);
            }
        }
        List<Object> providers = new ArrayList<>();
        for (String name : names) {
            try {
                providers.add(chargeur.loadClass(name)
                        .getDeclaredConstructor().newInstance());
            } catch (ReflectiveOperationException | RuntimeException | Error failure) {
                // Sur l'appareil, les octets .class d'un jar ne se définissent
                // PAS (le compilateur Kotlin le dit depuis v0.2.14 : le plugin
                // Compose est servi par délégation parente pour ça) : un
                // processeur téléchargé échoue TOUJOURS — le message honnête
                // remplace le NoClassDefFoundError nu (mur des processeurs
                // bénis, docs/limites-et-suite.md).
                //
                // Correctif rapport appareil v0.4.12 (kotlin-hilt) : sur ART,
                // URLClassLoader.findClass meurt d'un échec de PLATE-FORME —
                // ClassCastException interne (« UnsupportedOperationException
                // cannot be cast to ClassNotFoundException ») — et non du
                // ReflectiveOperationException documenté : l'ancien catch
                // laissait fuir l'échec BRUT dans la pile de la tâche
                // (di:kspKotlin échouait d'un message illisible). Le mur honnête
                // doit parler dans TOUS les cas où la classe ne se charge pas ;
                // sur la JVM de développement, l'avertissement historique reste
                // (le banc le couvre).
                if (jo.forge.engine.pipeline.java.EcjCompiler.onArt()) {
                    throw new IllegalStateException(
                            texts.kspProcessorsOnArt(module));
                }
                console.add(texts.kspProviderFailed(name,
                        causeOf(failure).getClass().getSimpleName()));
            }
        }
        return providers;
    }

    /**
     * La sonde incrémentale du frontal (chantier 2.C) : le constructeur de
     * configuration expose-t-il {@code setIncremental} ? Un frontal plus
     * ancien ne l'expose pas — le passage replie FRANCHEMENT, la tâche le
     * DIT. La sonde est faite sur le constructeur JVM (la classe que
     * {@link #configuration} instancie), les méthodes héritées de
     * {@code KSPConfig.Builder} comprises.
     */
    private static boolean supportsIncremental(ClassLoader chargeur) {
        try {
            Class<?> builderClass = chargeur.loadClass(
                    "com.google.devtools.ksp.processing.KSPJvmConfig$Builder");
            for (Method method : builderClass.getMethods()) {
                if ("setIncremental".equals(method.getName())
                        && method.getParameterCount() == 1) {
                    return true;
                }
            }
            return false;
        } catch (ClassNotFoundException absent) {
            // Le constructeur manquerait de toute façon : le mur honnête de
            // configuration() suivra — la sonde ne fait pas obstacle.
            return true;
        }
    }

    /**
     * Construit le {@code KSPJvmConfig} par réflexion — les répertoires
     * racines du module, le classpath d'analyse (le {@code android.jar} d'un
     * module Android compris : la plateforme perçue par les processeurs en
     * DÉPEND), les sorties Kotlin/Java/ressources sous la racine des sources
     * générées, les classes et caches HORS de cette racine.
     *
     * <p>Chantier 2.C : quand le frontal expose l'incrémental, la
     * configuration le lui DIT ({@code setIncremental}) avec le diff du
     * moteur ({@code setModifiedSources}/{@code setRemovedSources}) — la
     * mécanique interne du frontal (caches d'origines, processeurs non
     * isolants) fait le reste.</p>
     */
    private static Object configuration(String module, List<Path> sourcesRoots,
                                          List<Path> libraries, Path outputDir,
                                          Path stateDir, Path projectDir,
                                          ClassLoader chargeur,
                                          Map<String, String> options,
                                          boolean incremental,
                                          List<Path> sourcesModified,
                                          List<Path> sourcesRemoved)
            throws ReflectiveOperationException {
        Class<?> builderClass = chargeur.loadClass(
                "com.google.devtools.ksp.processing.KSPJvmConfig$Builder");
        Object builder = builderClass.getDeclaredConstructor().newInstance();
        poser(builder, "setModuleName", module.replace(':', '_'));
        List<java.io.File> roots = new ArrayList<>();
        for (Path root : sourcesRoots) {
            roots.add(root.toFile());
        }
        List<java.io.File> filesLibraries = new ArrayList<>();
        for (Path library : libraries) {
            if (Files.exists(library)) {
                filesLibraries.add(library.toFile());
            }
        }
        poser(builder, "setSourceRoots", roots);
        poser(builder, "setJavaSourceRoots", roots);
        poser(builder, "setLibraries", filesLibraries);
        poser(builder, "setProjectBaseDir", projectDir.toFile());
        poser(builder, "setOutputBaseDir", outputDir.toFile());
        poser(builder, "setCachesDir", stateDir.resolve("caches").toFile());
        poser(builder, "setKotlinOutputDir", outputDir.resolve("kotlin").toFile());
        poser(builder, "setJavaOutputDir", outputDir.resolve("java").toFile());
        poser(builder, "setClassOutputDir", stateDir.resolve("classes").toFile());
        poser(builder, "setResourceOutputDir",
                outputDir.resolve("resources").toFile());
        poser(builder, "setLanguageVersion", LANGUAGE_VERSION);
        poser(builder, "setApiVersion", LANGUAGE_VERSION);
        poser(builder, "setJvmTarget", "17");
        poser(builder, "setJdkHome", Path.of(System.getProperty("java.home")).toFile());
        // Les options de processeurs (v0.4.5, D-29) : la promesse Hilt est
        // tenue PAR LE MOTEUR — la réécriture post-compilation suit le
        // passage, la validation du processeur verrait une superclasse que
        // rien ne permute jamais.
        poser(builder, "setProcessorOptions", new java.util.LinkedHashMap<>(options));
        if (incremental) {
            // Chantier 2.C : le plan incrémental — le diff calculé par le
            // moteur, exécuté par le frontal.
            List<java.io.File> filesModified = new ArrayList<>();
            for (Path source : sourcesModified) {
                filesModified.add(source.toFile());
            }
            List<java.io.File> filesRemoved = new ArrayList<>();
            for (Path source : sourcesRemoved) {
                filesRemoved.add(source.toFile());
            }
            poser(builder, "setIncremental", Boolean.TRUE);
            poser(builder, "setModifiedSources", filesModified);
            poser(builder, "setRemovedSources", filesRemoved);
        }
        return builderClass.getMethod("build").invoke(builder);
    }

    /** Invoque un poseur une valeur du constructeur de configuration. */
    private static void poser(Object builder, String method, Object value)
            throws ReflectiveOperationException {
        for (Method candidate : builder.getClass().getMethods()) {
            if (candidate.getName().equals(method)
                    && candidate.getParameterCount() == 1) {
                candidate.invoke(builder, value);
                return;
            }
        }
        throw new IllegalStateException("ksp: poseur introuvable : " + method);
    }

    /**
     * Le journal proxyfié : chaque message du frontal et des processeurs
     * devient une ligne de console ET, pour les erreurs, un diagnostic
     * structuré. Le COMPTE des erreurs est le cœur du contrat : une erreur
     * journalisée échoue la tâche même quand le code de sortie dit OK —
     * KSP2 peut rendre OK d'un passage qu'un processeur a avorté (mesuré).
     */
    private static final class Counter implements InvocationHandler {

        private final List<String> console;
        private final DiagnosticSink sink;
        int errors;
        int warnings;

        Counter(List<String> console, DiagnosticSink sink) {
            this.console = console;
            this.sink = sink;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] arguments) {
            String name = method.getName();
            String message = arguments == null || arguments.length == 0
                    ? "" : String.valueOf(arguments[0]);
            switch (name) {
                case "error" -> {
                    errors++;
                    console.add("ksp error: " + message);
                    sink.report(Diagnostic.error(TOOL, message));
                }
                case "exception" -> {
                    errors++;
                    String detail = arguments != null && arguments.length > 0
                            && arguments[0] instanceof Throwable thrown
                            ? thrown.toString() : message;
                    console.add("ksp error: " + detail);
                    sink.report(Diagnostic.error(TOOL, detail));
                }
                case "warn" -> {
                    warnings++;
                    console.add("ksp warning: " + message);
                    sink.report(new Diagnostic(BuildEvent.Severity.WARNING,
                            "", 0, 0, null, message, TOOL));
                }
                case "info" -> console.add("ksp: " + message);
                default -> { /* logging : verbeux, silencieux */ }
            }
            return null;
        }
    }

    /**
     * Dépouille un écrasement de ses habillages réflexifs —
     * {@code InvocationTargetException}, {@code UndeclaredThrowableException},
     * {@code ExceptionInInitializerError} — dont le message propre est nul :
     * la cause réelle porte la vérité.
     */
    private static Throwable causeOf(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause
                && (cause instanceof java.lang.reflect.InvocationTargetException
                || cause instanceof java.lang.reflect.UndeclaredThrowableException
                || cause instanceof ExceptionInInitializerError)) {
            cause = cause.getCause();
        }
        return cause;
    }

    /**
     * La chaîne de causes entière, une entrée par ligne, plafonnée : la
     * console du moteur n'affiche que la première ligne d'une entrée
     * multi-lignes — chaque cadre de pile DOIT être sa propre ligne.
     */
    private static List<String> linesOf(Throwable failure) {
        List<String> lines = new ArrayList<>();
        Set<Throwable> seen = Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        Throwable current = failure;
        boolean first = true;
        while (current != null && seen.add(current)
                && lines.size() < MAX_LINES_CRASH) {
            lines.add((first ? "" : "Caused by: ") + current.getClass().getName()
                    + ": " + current.getMessage());
            first = false;
            var frames = current.getStackTrace();
            for (int i = 0; i < frames.length && lines.size() < MAX_LINES_CRASH
                    && i < 15; i++) {
                lines.add("    at " + frames[i]);
            }
            current = current.getCause();
        }
        return lines;
    }

    /** Compte les fichiers réguliers d'un répertoire (0 si absent). */
    private static int count(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (var walk = Files.walk(dir)) {
            return (int) walk.filter(Files::isRegularFile).count();
        }
    }

    /** Vide un répertoire s'il existe (un processeur retiré ne laisse pas d'orphelin). */
    private static void effacer(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException impossible) {
                            throw new IllegalStateException(p.toString(), impossible);
                        }
                    });
        }
    }
}

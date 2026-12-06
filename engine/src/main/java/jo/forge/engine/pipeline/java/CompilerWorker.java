package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Le client du TRAVAILLEUR CHAUD côté moteur (chantier 1 de la feuille de
 * route) : un processus persistant qui héberge les compilateurs et leurs
 * caches, lancé paresseusement à la première compilation.
 *
 * <p><b>Ce que le travailleur garde entre les builds</b> : ses compilateurs
 * chargés (JIT chaud) et le cache des lecteurs de classes des jars
 * IMMUABLES ({@link CacheBibliotheques}, empreinte par chemin, taille et
 * date). Les répertoires de classes des modules frères — qui changent à
 * chaque build — ne sont JAMAIS cachés.</p>
 *
 * <p><b>Cycle de vie</b> : démarrage paresseux ; arrêt volontaire du
 * travailleur après le délai d'inactivité convenu (le travailleur se
 * surveille lui-même — un travailleur oublié ne squatte pas la mémoire de
 * l'appareil) ; le canal qui se ferme (moteur mort) le tue aussi ; une
 * PANNE en pleine requête donne UNE reprise dans un travailleur neuf —
 * puis repli franc sur le chemin historique (fourche jetable sur ART,
 * passage interne sinon), DIT en avertissement : jamais un résultat faux,
 * jamais un échec silencieux (règle 0.3 de la feuille de route).</p>
 *
 * <p><b>L'échelle des tas</b> reprend celle du fourche (v0.4.8) : le tas
 * souhaité plafonné, chaque marche sondée par la poignée PING/PONG du
 * démarrage, les tas que la mémoire vive disponible ne peut pas porter
 * écartés d'avance, la marche descendante prise si le travailleur meurt de
 * mémoire.</p>
 *
 * <p><b>Une seule voie</b> : les requêtes se sérialisent — deux modules qui
 * compilent en parallèle passent l'un après l'autre (l'attente est mesurée
 * et dite). C'est la sémantique d'un appareil : la mémoire est le goulot,
 * pas la parallélisation des compilateurs.</p>
 *
 * <p><b>Échappatoire de diagnostic</b> : la propriété système
 * {@code forge.travailleur=off} coupe le travailleur — le chemin historique
 * sert tout (règle de l'annexe B : l'optimisation reste désactivable).</p>
 */
final class CompilerWorker {

    /** La propriété qui COUPE le travailleur (diagnostic) : {@code off}. */
    static final String PROPRIETE_OFF = "forge.travailleur";

    /** La propriété du délai d'inactivité du travailleur (secondes). */
    static final String PROPRIETE_INACTIVITE_S = "forge.travailleur.inactivite-s";

    /**
     * Le refroidissement après une double panne : le travailleur est laissé
     * tranquille cinq minutes — le chemin historique sert tout, sans spam
     * d'avertissement à chaque requête.
     */
    static final long REFROIDISSEMENT_MS = 5 * 60_000L;

    /** L'inactivité par défaut (secondes) — la feuille de route : 10 min. */
    static final long INACTIVITE_DEFAUT_S = 600;

    /** Le chemin du rapport : servi par le travailleur chaud. */
    static final String CHEMIN_CHAUD = "chaud";

    /** Le chemin du rapport : le chemin historique a servi (repli). */
    static final String CHEMIN_FROID = "froid";

    /** Le plafond des lignes de stderr du travailleur gardées pour preuve. */
    private static final int MAX_LIGNES_STDERR = 50;

    /**
     * Le rapport du DERNIER passage sur CE fil (opération TOOL de la trace,
     * chantier 1) : le chemin pris (chaud ou froid), l'attente dans la voie
     * unique, la compilation côté travailleur, la taille des caches. Les
     * tâches s'exécutent chacune sur SON fil de l'exécuteur et leurs appels
     * de compilateur sont synchrones : ce que le passage écrit ici, la tâche
     * le lit juste après sur le même fil — jamais de bavure entre tâches.
     */
    record Rapport(String chemin, long attenteMs, long compilationMs,
                   int jars, int lecteurs) {
    }

    private static final ThreadLocal<Rapport> DERNIER_RAPPORT =
            new ThreadLocal<>();

    /**
     * Le rapport du dernier passage du travailleur sur le fil APPELANT — la
     * tâche le lit après sa compilation pour l'opération TOOL de la trace
     * ({@code worker=chaud|froid}, attente, compilation, caches).
     *
     * @return le rapport, ou {@code null} si aucun passage n'a eu lieu sur ce
     *         fil (compilations sans travailleur du tout).
     */
    static Rapport dernierRapport() {
        return DERNIER_RAPPORT.get();
    }

    /** Oublie le rapport du fil appelant (les tests repartent propres). */
    static void oublierRapport() {
        DERNIER_RAPPORT.remove();
    }

    private static final Object VERROU = new Object();
    private static volatile CompilerWorker instance;
    private static volatile long refroidiJusque;
    private static volatile boolean chaudDejaDit;

    private final int rungDepart;
    private volatile Process processus;
    private CanalTravailleur canal;
    private final List<String> stderr = new ArrayList<>();
    private volatile int rung;

    private CompilerWorker() {
        this.rungDepart = HeadlessCompilerFork.heapMbChild(
                Runtime.getRuntime().maxMemory());
        this.rung = rungDepart;
    }

    // ---- L'entrée du chemin de compilation Java -----------------------------

    /**
     * Compile par le travailleur chaud si possible.
     *
     * @return le résultat du travailleur, ou {@code null} pour dire à
     *         l'appelant ({@link HeadlessCompiler}) de suivre son chemin
     *         historique (fourche sur ART, passage interne sinon).
     */
    static EcjCompiler.CompileResult compilerJava(List<Path> sources,
                                                  List<Path> libraries,
                                                  Path exited, int release,
                                                  DiagnosticSink sink,
                                                  Texts texts,
                                                  List<Path> processorPath,
                                                  Path generatedDir) {
        if (coupe()) {
            // Échappatoire explicite, enfant, ou refroidissement après une
            // double panne : repli silencieux sur le chemin historique.
            return null;
        }
        return worker().compilerJavaPasse(sources, libraries, exited, release,
                sink, texts, processorPath, generatedDir);
    }

    /** L'instance unique du moteur (création paresseuse, jamais avant besoin). */
    private static CompilerWorker worker() {
        CompilerWorker actuel = instance;
        if (actuel == null) {
            synchronized (VERROU) {
                if (instance == null) {
                    instance = new CompilerWorker();
                }
                actuel = instance;
            }
        }
        return actuel;
    }

    // ---- Une requête, une voie ----------------------------------------------

    /**
     * La requête de compilation : UNE reprise en cas de panne, puis le repli
     * franc. La voie est unique (méthode synchronisée) — l'attente des
     * requêtes qui font la queue se mesure et se dit.
     */
    private synchronized EcjCompiler.CompileResult compilerJavaPasse(
            List<Path> sources, List<Path> libraries, Path exited, int release,
            DiagnosticSink sink, Texts texts, List<Path> processorPath,
            Path generatedDir) {
        String document = HeadlessCompilerFork.documentArgs(sources, libraries,
                exited, release, texts, processorPath, generatedDir);
        String charge = passer(CanalTravailleur.JAVA_REQ,
                CanalTravailleur.JAVA_RES, document, sink, texts);
        if (charge == null) {
            return null;
        }
        Rapport rapport = DERNIER_RAPPORT.get();
        return consommer(charge, sink, texts,
                rapport == null ? 0 : rapport.attenteMs());
    }

    // ---- Kotlin et KSP dans le travailleur ----------------------------------

    /**
     * Compile du Kotlin par le travailleur chaud si possible.
     *
     * @return le résultat du travailleur, ou {@code null} pour dire à
     *         l'appelant (la tâche) de suivre le chemin historique (l'appel
     * local à {@link KotlinCompiler#compiler} — le même compilateur, dans le
     * processus du moteur).
     */
    static KotlinCompiler.CompileResult compilerKotlin(List<Path> sources,
                                                        List<Path> sourcesJava,
                                                        List<Path> classpath,
                                                        List<Path> platform,
                                                        Path jarCompiler,
                                                        List<Path> plugins,
                                                        Path outputDir,
                                                        int jvmTarget,
                                                        DiagnosticSink sink,
                                                        Texts texts) {
        if (coupe()) {
            return null;
        }
        String document = KotlinCompiler.documentArgsKotlin(sources, sourcesJava,
                classpath, platform, jarCompiler, plugins, outputDir, jvmTarget,
                texts);
        String charge = worker().passer(CanalTravailleur.KOTLIN_REQ,
                CanalTravailleur.KOTLIN_RES, document, sink, texts);
        if (charge == null) {
            return null;
        }
        HeadlessCompilerFork.ForkResult resultat =
                HeadlessCompilerFork.parseResultDocument(charge);
        if (resultat == null) {
            // Document illisible : une panne de protocole, pas un résultat —
            // le repli local suit (l'avertissement a déjà été dit par passer).
            return null;
        }
        for (Diagnostic diagnostic : resultat.diagnostics()) {
            sink.report(diagnostic);
        }
        return new KotlinCompiler.CompileResult(resultat.success(),
                resultat.consoleLines(), resultat.errors());
    }

    /**
     * Exécute un passage KSP par le travailleur chaud si possible.
     *
     * @return le résultat du travailleur, ou {@code null} pour dire à
     *         l'appelant (la tâche) de suivre le chemin historique
     *         ({@link KspRunner#run} dans le processus du moteur).
     */
    static KspRunner.Result ksp(String module, Texts texts,
                                List<Path> sourcesKotlin, List<Path> sourcesJava,
                                List<Path> sourcesRoots, List<Path> libraries,
                                List<Path> jarsProcessors, Path outputDir,
                                Path stateDir, DiagnosticSink sink,
                                Path projectDir, Map<String, String> options,
                                Path engineHome) {
        if (coupe()) {
            return null;
        }
        String document = KspRunner.documentArgsKsp(module, texts, sourcesKotlin,
                sourcesJava, sourcesRoots, libraries, jarsProcessors, outputDir,
                stateDir, projectDir, options, engineHome);
        String charge = worker().passer(CanalTravailleur.KSP_REQ,
                CanalTravailleur.KSP_RES, document, sink, texts);
        if (charge == null) {
            return null;
        }
        KspRunner.KspPasse passe = KspRunner.parseResultKsp(charge);
        if (passe == null) {
            // Document illisible : repli local, l'avertissement est déjà dit.
            return null;
        }
        for (Diagnostic diagnostic : passe.base().diagnostics()) {
            sink.report(diagnostic);
        }
        return new KspRunner.Result(passe.base().success(),
                passe.base().errors(), passe.warnings(), passe.generatedKotlin(),
                passe.generatedJava(), passe.generatedResources(),
                passe.base().consoleLines());
    }

    // ---- Une requête, une voie ----------------------------------------------

    /**
     * Les gardes communes : l'échappatoire explicite
     * ({@code forge.travailleur=off}), l'interdiction d'emboîter les
     * travailleurs (ce processus est un enfant), le refroidissement après
     * une double panne. Une coupe dit le rapport froid — le chemin
     * historique servira la requête.
     */
    private static boolean coupe() {
        boolean coupee = "off".equalsIgnoreCase(
                System.getProperty(PROPRIETE_OFF, "").trim())
                || System.getProperty(CompilerWorkerMain.MARK_ENFANT) != null
                || System.getProperty(HeadlessCompilerFork.MARK_CHILD) != null
                || System.currentTimeMillis() < refroidiJusque;
        if (coupee) {
            DERNIER_RAPPORT.set(new Rapport(CHEMIN_FROID, 0, 0, 0, 0));
        }
        return coupee;
    }

    /**
     * La requête GÉNÉRIQUE au travailleur : UNE reprise en cas de panne,
     * puis le repli franc. La voie est unique (méthode synchronisée) —
     * l'attente des requêtes qui font la queue se mesure et se dit.
     *
     * @return la charge de la réponse du travailleur, ou {@code null} pour
     *         dire à l'appelant de suivre son chemin historique.
     */
    private synchronized String passer(byte genreRequete, byte genreReponse,
                                        String document, DiagnosticSink sink,
                                        Texts texts) {
        for (int tentative = 0; tentative < 2; tentative++) {
            CanalTravailleur ouvert = canal(sink, texts);
            if (ouvert == null) {
                // Lancement impossible (échelle épuisée, classpath inconnu) :
                // repli franc — le canal() a déjà dit l'avertissement.
                refroidir();
                DERNIER_RAPPORT.set(new Rapport(CHEMIN_FROID, 0, 0, 0, 0));
                return null;
            }
            long avant = System.nanoTime();
            try {
                ouvert.ecrire(genreRequete, document);
                CanalTravailleur.Trame reponse = ouvert.lire();
                if (reponse == null) {
                    throw new IOException("canal fermé en pleine requête");
                }
                long dureeMs = (System.nanoTime() - avant) / 1_000_000;
                if (reponse.genre() == genreReponse) {
                    long[] statistiques = ligneW(reponse.charge());
                    DERNIER_RAPPORT.set(new Rapport(CHEMIN_CHAUD,
                            Math.max(0, dureeMs - statistiques[0]),
                            statistiques[0], (int) statistiques[1],
                            (int) statistiques[2]));
                    return reponse.charge();
                }
                if (reponse.genre() == CanalTravailleur.ERREUR) {
                    throw new IOException("le travailleur décline : "
                            + reponse.charge().trim());
                }
                throw new IOException("trame inattendue : " + reponse.genre());
            } catch (IOException panne) {
                detruire();
                boolean memoire = ditMemoire()
                        || (panne.getMessage() != null
                        && panne.getMessage()
                                .contains(CanalTravailleur.RAISON_MEMOIRE));
                if (tentative == 0) {
                    if (memoire) {
                        int inferieur = rungInferieur();
                        if (inferieur <= 0) {
                            break;
                        }
                        rung = inferieur;
                        sink.report(new Diagnostic(
                                BuildEvent.Severity.WARNING, "", 0, 0, null,
                                texts.workerTasReduit(inferieur),
                                EcjCompiler.TOOL));
                    } else {
                        sink.report(new Diagnostic(
                                BuildEvent.Severity.WARNING, "", 0, 0, null,
                                texts.workerReprise(tailleStderr()),
                                EcjCompiler.TOOL));
                    }
                }
            }
        }
        refroidir();
        sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                null, texts.workerRepli(tailleStderr()), EcjCompiler.TOOL));
        DERNIER_RAPPORT.set(new Rapport(CHEMIN_FROID, 0, 0, 0, 0));
        return null;
    }

    /**
     * Consomme la réponse : le document de résultat du fourche (diagnostics
     * rapportés au puits), la ligne de statistiques W (attente, compilation,
     * caches) — l'INFO du travailleur chaud se dit UNE fois par moteur.
     */
    private EcjCompiler.CompileResult consommer(String charge,
                                                DiagnosticSink sink,
                                                Texts texts, long attenteMs) {
        HeadlessCompilerFork.ForkResult resultat =
                HeadlessCompilerFork.parseResultDocument(charge);
        if (resultat == null) {
            // Document illisible : c'est une panne de protocole, pas un
            // résultat — le prochain passage traitera cela (ici, repli).
            return null;
        }
        for (Diagnostic diagnostic : resultat.diagnostics()) {
            sink.report(diagnostic);
        }
        long[] statistiques = ligneW(charge);
        if (!chaudDejaDit) {
            chaudDejaDit = true;
            sink.report(new Diagnostic(BuildEvent.Severity.INFO, "", 0, 0,
                    null, texts.workerChaud(
                            (int) statistiques[2], statistiques[0],
                            statistiques[1]), EcjCompiler.TOOL));
        }
        return new EcjCompiler.CompileResult(resultat.success(),
                resultat.consoleLines(), resultat.errors(),
                HeadlessCompilerFork.parseClassesDocument(charge));
    }

    /** La ligne {@code W\tcompilationMs\tjars\tlecteurs} de la réponse. */
    private static long[] ligneW(String charge) {
        for (String ligne : charge.split("\n", -1)) {
            if (ligne.startsWith("W\t")) {
                String[] parties = ligne.split("\t");
                if (parties.length == 4) {
                    try {
                        return new long[] {Long.parseLong(parties[1].trim()),
                                Long.parseLong(parties[2].trim()),
                                Long.parseLong(parties[3].trim())};
                    } catch (NumberFormatException ignored) {
                        // Statistiques illisibles : zéros, la compilation
                        // reste la vérité.
                    }
                }
            }
        }
        return new long[] {0, 0, 0};
    }

    // ---- Le processus -------------------------------------------------------

    /**
     * Le canal du travailleur vivant — démarre ou redémarre le processus si
     * besoin. La poignée PING/PONG du démarrage joue la SONDE du fourche :
     * une VM qui n'obtient pas son tas meurt là, en une seconde, et non au
     * bout de trente secondes de compilation.
     *
     * @return le canal prêt, ou {@code null} si le lancement est impossible.
     */
    private CanalTravailleur canal(DiagnosticSink sink, Texts texts) {
        if (canal != null) {
            return canal;
        }
        int cible = marcheAbordable();
        if (cible <= 0) {
            sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                    null, texts.workerRepli("aucun tas abordable ("
                            + HeadlessCompilerFork.memAvailableMb() + " Mo libres)"),
                    EcjCompiler.TOOL));
            return null;
        }
        try {
            lancer(cible);
            canal.ecrire(CanalTravailleur.PING, "");
            CanalTravailleur.Trame pong = canal.lire();
            if (pong == null || pong.genre() != CanalTravailleur.PONG) {
                throw new IOException("pas de poignée PING/PONG");
            }
            rung = cible;
        } catch (IOException | RuntimeException lancementImpossible) {
            detruire();
            sink.report(new Diagnostic(BuildEvent.Severity.WARNING, "", 0, 0,
                    null, texts.workerRepli(lancementImpossible.getMessage()
                            == null ? "lancement impossible"
                            : lancementImpossible.getMessage()),
                    EcjCompiler.TOOL));
            return null;
        }
        return canal;
    }

    /**
     * La marche d'échelle abordable pour ce démarrage : la préférée
     * ({@link #rung}), sinon la première marche inférieure que la mémoire
     * vive disponible peut porter (une VM ART réserve environ DEUX fois son
     * {@code -Xmx} — reprend la sémantique du fourche, v0.4.8). Le plancher
     * reste toujours tenté : mieux vaut un travailleur à l'étroit qu'aucun.
     */
    private int marcheAbordable() {
        List<Integer> echelle = HeadlessCompilerFork.ladder(Math.max(rung,
                HeadlessCompilerFork.HEAP_MIN_MB));
        long disponible = HeadlessCompilerFork.memAvailableMb();
        if (disponible <= 0) {
            // Information absente : l'appareil reste l'autorité — tenter la
            // marche voulue.
            return echelle.get(0);
        }
        for (int marche : echelle) {
            if (HeadlessCompilerFork.affordable(marche, disponible)) {
                return marche;
            }
        }
        return HeadlessCompilerFork.HEAP_MIN_MB;
    }

    /**
     * Lance le processus travailleur à la marche donnée :
     * {@code app_process} sur l'ART de l'appareil (CLASSPATH explicite,
     * miroir du lancement du moteur par la coquille), {@code java} du
     * {@code java.home} sur la JVM de développement, de test et de CI — même
     * classpath que le moteur, les deux bouts vivent et sont livrés ensemble.
     */
    private void lancer(int marche) throws IOException {
        String classpath = System.getProperty("java.class.path");
        if (classpath == null || classpath.isBlank()) {
            throw new IOException("classpath du moteur inconnu");
        }
        long inactiviteS = INACTIVITE_DEFAUT_S;
        try {
            inactiviteS = Long.parseLong(System.getProperty(
                    PROPRIETE_INACTIVITE_S,
                    Long.toString(INACTIVITE_DEFAUT_S)).trim());
        } catch (NumberFormatException ignored) {
            // Le défaut reste.
        }
        String inactivite = Long.toString(Math.max(30, inactiviteS));
        List<String> commande = new ArrayList<>();
        ProcessBuilder builder;
        if (EcjCompiler.onArt()) {
            commande.add("/system/bin/app_process");
            commande.add("-Xmx" + marche + "m");
            commande.add("/");
            commande.add(CompilerWorkerMain.class.getName());
            commande.add(inactivite);
            builder = new ProcessBuilder(commande);
            builder.environment().put("CLASSPATH", classpath);
        } else {
            String javaBin = javaBin();
            commande.add(javaBin);
            commande.add("-Xmx" + marche + "m");
            commande.add("-cp");
            commande.add(classpath);
            commande.add(CompilerWorkerMain.class.getName());
            commande.add(inactivite);
            builder = new ProcessBuilder(commande);
        }
        builder.redirectErrorStream(false);
        processus = builder.start();
        stderr.clear();
        Thread lecteur = lire(processus.getErrorStream(), stderr);
        lecteur.start();
        canal = new CanalTravailleur(processus.getInputStream(),
                processus.getOutputStream());
    }

    /**
     * Le binaire {@code java} du moteur : {@code java.home/bin/java} (le même
     * JDK), repli {@code java} du PATH.
     */
    private static String javaBin() {
        String maison = System.getProperty("java.home");
        if (maison != null) {
            Path binaire = Path.of(maison, "bin",
                    System.getProperty("os.name", "").toLowerCase()
                            .contains("win") ? "java.exe" : "java");
            if (java.nio.file.Files.isRegularFile(binaire)) {
                return binaire.toString();
            }
        }
        return "java";
    }

    /**
     * Tue le processus et oublie le canal. Les dernières lignes de stderr
     * restent gardées : elles disent la cause d'une mort de mémoire.
     */
    private void detruire() {
        if (canal != null) {
            canal.fermer();
            canal = null;
        }
        if (processus != null) {
            processus.destroyForcibly();
            try {
                processus.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException arretee) {
                Thread.currentThread().interrupt();
            }
            processus = null;
        }
    }

    /**
     * La marche INFÉRIEURE de l'échelle sous la marche actuelle : la reprise
     * après une mort de mémoire en demande moins au système. Zéro si
     * l'échelle est épuisée.
     */
    private int rungInferieur() {
        List<Integer> echelle = HeadlessCompilerFork.ladder(rungDepart);
        for (int i = 0; i < echelle.size(); i++) {
            if (echelle.get(i) == rung && i + 1 < echelle.size()) {
                return echelle.get(i + 1);
            }
        }
        return 0;
    }

    /**
     * Le stderr collecté dit-il une mort de mémoire ? (La réponse ERREUR
     * « memoire » du travailleur est déjà passée par une IOException portant
     * la raison — le stderr complète les morts SANS réponse.)
     */
    private boolean ditMemoire() {
        synchronized (stderr) {
            for (String ligne : stderr) {
                if (ligne.contains("OutOfMemoryError")
                        || ligne.contains("out of memory")
                        || ligne.contains("Failed to allocate")) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Les dernières lignes de stderr du travailleur (preuve d'une panne). */
    private String tailleStderr() {
        synchronized (stderr) {
            if (stderr.isEmpty()) {
                return "le travailleur est mort sans mot dire";
            }
            StringBuilder texte = new StringBuilder();
            int debut = Math.max(0, stderr.size() - 4);
            for (int i = debut; i < stderr.size(); i++) {
                if (texte.length() > 0) {
                    texte.append(" | ");
                }
                texte.append(stderr.get(i).trim());
            }
            return texte.toString();
        }
    }

    /** Entre en refroidissement : le chemin historique servira cinq minutes. */
    private static void refroidir() {
        refroidiJusque = System.currentTimeMillis() + REFROIDISSEMENT_MS;
    }

    // ---- La pression mémoire (relais de la coquille) ------------------------

    /**
     * Signale la pression mémoire au travailleur : vidage des caches (le
     * travailleur garde ses compilateurs, il relira les jars) — ou arrêt
     * FRANC si la pression est critique ({@code true}) : un travailleur mort
     * redémarre paresseusement, la mémoire de l'appareil ne se négocie pas.
     *
     * <p>Best effort : si une compilation est en cours, le signal fait la
     * queue (la voie est unique) — la garde interne des 75 % du travailleur
     * couvre ce cas entre deux signaux.</p>
     */
    static void pressionMemoire(boolean critique) {
        CompilerWorker actuel = instance;
        if (actuel == null) {
            return;
        }
        actuel.pressionMemoireInterne(critique);
    }

    private synchronized void pressionMemoireInterne(boolean critique) {
        if (canal == null) {
            return;
        }
        try {
            if (critique) {
                canal.ecrire(CanalTravailleur.ARRET, "");
                detruire();
            } else {
                canal.ecrire(CanalTravailleur.VIDAGE, "");
                canal.lire();
            }
        } catch (IOException morte) {
            detruire();
        }
    }

    /**
     * Arrête le travailleur (arrêt propre demandé) : appelé à la fin des
     * tests pour ne pas laisser d'orphelin.
     */
    static void arreter() {
        CompilerWorker actuel = instance;
        if (actuel != null) {
            actuel.pressionMemoireInterne(true);
        }
    }

    /**
     * (Tests) Repart de zéro : tue le travailleur, oublie l'instance, le
     * refroidissement et la ligne d'INFO déjà dite — chaque test doit voir
     * un travailleur neuf.
     */
    static void reinitialiser() {
        CompilerWorker actuel = instance;
        if (actuel != null) {
            actuel.detruire();
        }
        instance = null;
        refroidiJusque = 0;
        chaudDejaDit = false;
    }

    // ---- Petites aides ------------------------------------------------------

    /**
     * Le processus vivant (les tests tuent le travailleur en pleine compile).
     * Lecture SANS verrou : la voie peut être occupée par une compilation —
     * c'est justement le moment que les tests veulent observer.
     */
    static Process processusVivant() {
        CompilerWorker actuel = instance;
        return actuel == null ? null : actuel.processus;
    }

    private static Thread lire(InputStream flux, List<String> cible) {
        Thread fil = new Thread(() -> {
            try (BufferedReader lecteur = new BufferedReader(
                    new InputStreamReader(flux, StandardCharsets.UTF_8))) {
                String ligne;
                while ((ligne = lecteur.readLine()) != null) {
                    synchronized (cible) {
                        cible.add(ligne);
                        if (cible.size() > MAX_LIGNES_STDERR) {
                            cible.remove(0);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Le processus est mort : la lecture s'arrête.
            }
        });
        fil.setDaemon(true);
        return fil;
    }
}

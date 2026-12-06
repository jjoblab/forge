package jo.forge.engine.pipeline.java;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;
import jo.forge.engine.text.Texts;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Le point d'entrée du TRAVAILLEUR CHAUD (chantier 1 de la feuille de route) :
 * un processus persistant qui héberge les compilateurs, lancé par le moteur
 * ({@code app_process} à tas dédié sur l'appareil, {@code java} sur la JVM de
 * développement et de CI) et qui GARDE ses compilateurs et ses caches entre
 * les builds.
 *
 * <p><b>Pourquoi un travailleur</b> : le fourche
 * ({@link HeadlessCompilerFork}) lance un enfant NEUF par compilation —
 * chaque build repart à froid : pas de JIT chaud, pas de classes lues
 * conservées, une à trois secondes de démarrage à chaque fois (constat du
 * chantier 1). Ici, le processus VIT : le cache des
 * {@link CacheBibliotheques} (lecteurs ECJ des jars immuables) traverse les
 * builds, le JIT reste chaud.</p>
 *
 * <p><b>Le protocole</b> : le canal privé du travailleur
 * ({@link CanalTravailleur}) sur ses flux standards. Les charges sont les
 * documents texte du fourche (arguments, résultats) — éprouvés, testés
 * aller-retour. Une requête à la fois : le moteur sérialise, le travailleur
 * traite dans l'ordre.</p>
 *
 * <p><b>Le canal est stdout</b> : le {@code main} capture stdout AVANT tout,
 * puis détourne {@code System.out} vers stderr — le bavardage éventuel d'un
 * compilateur ou d'un processeur embarqué rejoint les diagnostics, jamais le
 * canal (motif {@code EngineMain}, constat d8 du chantier 0).</p>
 *
 * <p><b>Cycle de vie</b> : le travailleur meurt de lui-même après
 * {@code args[0]} secondes d'inactivité (10 minutes par défaut) ou quand son
 * canal se ferme (le moteur est mort : pas d'orphelin). Le moteur le
 * relance paresseusement à la demande.</p>
 *
 * <p><b>Budget mémoire</b> : la garde des 75 % — si le tas reste occupé
 * au-delà de 75 % APRÈS un {@code System.gc()}, les caches se vident
 * (repli honnête : le build suivant relira, plus lentement, jamais
 * faux).</p>
 */
public final class CompilerWorkerMain {

    /** La marque de l'enfant : ce processus ne relance JAMAIS de travailleur. */
    static final String MARK_ENFANT = "forge.travailleur.child";

    /** L'inactivité par défaut avant arrêt volontaire (secondes). */
    static final long INACTIVITE_DEFAUT_S = 600;

    /** Le seuil d'occupation (après GC) qui vide les caches. */
    static final double SEUIL_OCCUPATION = 0.75;

    private final CanalTravailleur canal;
    private final CacheBibliotheques cache = CacheBibliotheques.PARTAGE;
    private final long inactiviteS;
    private volatile long derniereActivite = System.currentTimeMillis();

    private CompilerWorkerMain(CanalTravailleur canal, long inactiviteS) {
        this.canal = canal;
        this.inactiviteS = inactiviteS;
    }

    /**
     * L'entrée du processus.
     *
     * @param args {@code args[0]} : l'inactivité en secondes avant arrêt
     *             volontaire (défaut 600).
     */
    public static void main(String[] args) {
        // La marque AVANT tout : ce processus compile, il ne re-fourche ni ne
        // re-travaille.
        System.setProperty(MARK_ENFANT, "1");
        System.setProperty(HeadlessCompilerFork.MARK_CHILD, "1");
        long inactiviteS = INACTIVITE_DEFAUT_S;
        if (args.length > 0) {
            try {
                inactiviteS = Long.parseLong(args[0]);
            } catch (NumberFormatException ignored) {
                // Le défaut reste.
            }
        }
        // Le CANAL capturé AVANT tout, puis stdout détourné vers stderr : un
        // compilateur bavard ne corrompra jamais les trames.
        PrintStream canal = System.out;
        System.setOut(System.err);
        CompilerWorkerMain travailleur = new CompilerWorkerMain(
                new CanalTravailleur(System.in, canal), inactiviteS);
        try {
            travailleur.servir();
        } catch (IOException canalMort) {
            // Le moteur est parti (canal fermé) ou le canal a cassé : sortir
            // proprement, sans pile bruyante — c'est une fin NORMALE.
            System.exit(0);
        }
    }

    /**
     * La boucle de service : une trame, un traitement, jusqu'à l'inactivité,
     * l'arrêt demandé ou la mort du canal.
     */
    private void servir() throws IOException {
        Thread chienDeGarde = new Thread(this::surveillerInactivite,
                "forge-travailleur-inactivite");
        chienDeGarde.setDaemon(true);
        chienDeGarde.start();
        while (true) {
            CanalTravailleur.Trame trame = canal.lire();
            if (trame == null) {
                // Fermeture propre du canal : le moteur est parti.
                return;
            }
            derniereActivite = System.currentTimeMillis();
            switch (trame.genre()) {
                case CanalTravailleur.JAVA_REQ -> traiterCompilation(trame.charge());
                case CanalTravailleur.KOTLIN_REQ -> traiterKotlin(trame.charge());
                case CanalTravailleur.KSP_REQ -> traiterKsp(trame.charge());
                case CanalTravailleur.PING -> canal.ecrire(CanalTravailleur.PONG,
                        statistiques());
                case CanalTravailleur.VIDAGE -> {
                    cache.vider();
                    System.gc();
                    canal.ecrire(CanalTravailleur.PONG, statistiques());
                }
                case CanalTravailleur.ARRET -> {
                    return;
                }
                default -> {
                    // Genre inconnu (un moteur de demain) : le dire et
                    // continuer — jamais mourir d'un message inattendu.
                    System.err.println("travailleur : genre de trame ignoré : "
                            + trame.genre());
                }
            }
        }
    }

    /**
     * Une requête de compilation Java : document d'arguments du fourche en
     * entrée, document de résultat + ligne de statistiques W en sortie.
     */
    private void traiterCompilation(String document) throws IOException {
        try {
            HeadlessCompilerFork.ForkArgs args =
                    HeadlessCompilerFork.parseArgsDocument(document);
            gardeMemoire();
            List<Diagnostic> diagnostics = new ArrayList<>();
            List<String> console = new ArrayList<>();
            long debut = System.nanoTime();
            EcjCompiler.CompileResult resultat = compilerChaud(args,
                    diagnostics::add, console);
            long compilationMs = (System.nanoTime() - debut) / 1_000_000;
            String corps = HeadlessCompilerFork.documentResult(
                    resultat.success(), resultat.consoleLines(),
                    resultat.errorCount(), diagnostics);
            StringBuilder charge = new StringBuilder(corps);
            for (java.util.Map.Entry<String, java.util.List<String>> entree
                    : new java.util.TreeMap<>(resultat.classesParSource())
                    .entrySet()) {
                for (String classe : entree.getValue()) {
                    charge.append("E ").append(
                            HeadlessCompilerFork.escape(entree.getKey()))
                            .append("\t")
                            .append(HeadlessCompilerFork.escape(classe))
                            .append("\n");
                }
            }
            charge.append("W\t").append(compilationMs).append("\t")
                    .append(cache.nombreJars()).append("\t")
                    .append(cache.nombreLecteurs()).append("\n");
            canal.ecrire(CanalTravailleur.JAVA_RES, charge.toString());
        } catch (OutOfMemoryError memoire) {
            // Le tas du travailleur est épuisé : le DIRE au moteur (il
            // redescendra son échelle) puis mourir — un tas OOM ne se soigne
            // pas sur place.
            try {
                canal.ecrire(CanalTravailleur.ERREUR,
                        CanalTravailleur.RAISON_MEMOIRE);
            } catch (IOException ignored) {
                // Le canal aussi est mort : le moteur verra la mort.
            }
            System.exit(3);
        } catch (Throwable severe) {
            // Une panne franche : la pile part sur stderr (le moteur la
            // collecte), un déclin explicite répond à la requête — le moteur
            // retombera sur son chemin historique, jamais un build pendu.
            severe.printStackTrace(System.err);
            try {
                canal.ecrire(CanalTravailleur.ERREUR,
                        severe.getClass().getSimpleName());
            } catch (IOException ignored) {
                // Le canal est mort avec le reste.
            }
        }
    }

    /**
     * Une requête de compilation KOTLIN (chantier 1) : le document
     * d'arguments Kotlin en entrée, le document de résultat + ligne W en
     * sortie. Le compilateur chargé UNE fois pour toutes dans CE processus —
     * c'est le cœur du travailleur chaud (le keepalive d'environnement y
     * reste actif, le JIT traverse les builds).
     */
    private void traiterKotlin(String document) throws IOException {
        try {
            KotlinCompiler.KotlinArgs args = KotlinCompiler.parseArgsKotlin(document);
            gardeMemoire();
            List<Diagnostic> diagnostics = new ArrayList<>();
            long debut = System.nanoTime();
            KotlinCompiler.CompileResult resultat = KotlinCompiler.compiler(
                    args.sources(), args.sourcesJava(), args.classpath(),
                    args.platform(), args.jarCompiler(), args.plugins(),
                    args.outputDir(), args.jvmTarget(), diagnostics::add,
                    args.texts());
            long compilationMs = (System.nanoTime() - debut) / 1_000_000;
            String charge = HeadlessCompilerFork.documentResult(
                    resultat.success(), resultat.consoleLines(),
                    resultat.errorCount(), diagnostics)
                    + ligneW(compilationMs);
            canal.ecrire(CanalTravailleur.KOTLIN_RES, charge);
        } catch (OutOfMemoryError memoire) {
            direMemoireEtMourir();
        } catch (Throwable severe) {
            decliner(severe);
        }
    }

    /**
     * Un passage KSP (chantier 1) : le frontal tourne dans le travailleur —
     * tas dédié, hors du moteur. Un MUR HONNÊTE de {@link KspRunner}
     * (frontal absent, aucun fournisseur, écrasement) n'est PAS une panne du
     * travailleur : il devient un résultat d'échec FRANC — le moteur rend
     * l'échec tel quel, sans rejouer localement un mur qui se dresserait
     * identique.
     */
    private void traiterKsp(String document) throws IOException {
        try {
            KspRunner.KspArgs args = KspRunner.parseArgsKsp(document);
            gardeMemoire();
            List<Diagnostic> diagnostics = new ArrayList<>();
            long debut = System.nanoTime();
            KspRunner.Result resultat;
            try {
                resultat = KspRunner.run(args.module(), args.texts(),
                        args.sourcesKotlin(), args.sourcesJava(),
                        args.sourcesRoots(), args.libraries(),
                        args.jarsProcessors(), args.outputDir(), args.stateDir(),
                        diagnostics::add, args.projectDir(), args.options(),
                        args.engineHome());
            } catch (IllegalStateException mur) {
                diagnostics.add(Diagnostic.error(KspRunner.TOOL, mur.getMessage()));
                canal.ecrire(CanalTravailleur.KSP_RES,
                        KspRunner.documentResultKsp(new KspRunner.Result(
                                false, 1, 0, 0, 0, 0, List.of()), diagnostics)
                                + ligneW(elapsed(debut)));
                return;
            }
            long compilationMs = (System.nanoTime() - debut) / 1_000_000;
            canal.ecrire(CanalTravailleur.KSP_RES,
                    KspRunner.documentResultKsp(resultat, diagnostics)
                            + ligneW(compilationMs));
        } catch (OutOfMemoryError memoire) {
            direMemoireEtMourir();
        } catch (Throwable severe) {
            decliner(severe);
        }
    }

    /** La ligne de statistiques W (compilation seule — pas de caches ECJ). */
    private static String ligneW(long compilationMs) {
        return "W\t" + compilationMs + "\t0\t0\n";
    }

    /** Les millisecondes écoulées depuis un départ en nanos. */
    private static long elapsed(long debutNanos) {
        return (System.nanoTime() - debutNanos) / 1_000_000;
    }

    /**
     * Le tas du travailleur est épuisé : le DIRE au moteur (il redescendra
     * son échelle) puis mourir — un tas OOM ne se soigne pas sur place.
     */
    private void direMemoireEtMourir() throws IOException {
        try {
            canal.ecrire(CanalTravailleur.ERREUR,
                    CanalTravailleur.RAISON_MEMOIRE);
        } catch (IOException ignored) {
            // Le canal aussi est mort : le moteur verra la mort.
        }
        System.exit(3);
    }

    /**
     * Une panne franche : la pile part sur stderr (le moteur la collecte),
     * un déclin explicite répond à la requête — le moteur retombera sur son
     * chemin historique, jamais un build pendu.
     */
    private void decliner(Throwable severe) throws IOException {
        severe.printStackTrace(System.err);
        try {
            canal.ecrire(CanalTravailleur.ERREUR,
                    severe.getClass().getSimpleName());
        } catch (IOException ignored) {
            // Le canal est mort avec le reste.
        }
    }

    /**
     * La compilation par le passage INTERNE d'ECJ sur l'environnement chaud :
     * répertoires relus (ils changent), jars servis par le cache (empreinte
     * vérifiée), processeurs d'annotations compris.
     */
    private EcjCompiler.CompileResult compilerChaud(
            HeadlessCompilerFork.ForkArgs args, DiagnosticSink sink,
            List<String> console) throws IOException {
        Files.createDirectories(args.exited());
        List<Path> repertoires = new ArrayList<>();
        List<CacheBibliotheques.JarChaud> jars = new ArrayList<>();
        for (Path bibliotheque : args.libraries()) {
            if (Files.isDirectory(bibliotheque)) {
                repertoires.add(bibliotheque);
            } else if (Files.isRegularFile(bibliotheque)) {
                jars.add(cache.acquerir(bibliotheque));
            }
        }
        EnvironnementChaud environnement = new EnvironnementChaud(
                repertoires, jars);
        // Chantier 2 : l'association source→classes vient du compilateur —
        // le travailleur la rapporte au moteur dans le document de résultat.
        java.util.Map<String, java.util.List<String>> classesParSource =
                new java.util.LinkedHashMap<>();
        int erreurs = HeadlessCompiler.compilerInterne(args.sources(),
                environnement, args.release(), args.exited(), sink, console,
                args.texts(), args.processorPath(), args.generatedDir(),
                classesParSource);
        return new EcjCompiler.CompileResult(erreurs == 0, console, erreurs,
                classesParSource);
    }

    /**
     * La garde mémoire (budget du chantier 1) : au-delà de 75 % d'occupation
     * APRÈS un {@code System.gc()}, les caches se vident — le travailleur
     * préfère recharger des jars que de mourir.
     */
    private void gardeMemoire() {
        Runtime runtime = Runtime.getRuntime();
        if (occupation(runtime) <= SEUIL_OCCUPATION) {
            return;
        }
        System.gc();
        if (occupation(runtime) > SEUIL_OCCUPATION) {
            cache.vider();
            System.err.println("travailleur : caches vidés (occupation "
                    + Math.round(occupation(runtime) * 100) + " % après GC)");
        }
    }

    private static double occupation(Runtime runtime) {
        long total = runtime.totalMemory();
        if (total <= 0) {
            return 0;
        }
        return (double) (total - runtime.freeMemory()) / runtime.maxMemory();
    }

    /** Les statistiques de la sonde : tas et caches. */
    private String statistiques() {
        Runtime runtime = Runtime.getRuntime();
        return "tas " + ((runtime.totalMemory() - runtime.freeMemory())
                / (1024 * 1024)) + "/" + (runtime.maxMemory() / (1024 * 1024))
                + " Mo, jars " + cache.nombreJars()
                + ", lecteurs " + cache.nombreLecteurs();
    }

    /**
     * Le chien de garde d'inactivité : le travailleur meurt de lui-même après
     * le délai convenu — le moteur le relancera paresseusement, et un
     * travailleur oublié ne squatte jamais la mémoire de l'appareil.
     */
    private void surveillerInactivite() {
        while (true) {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException arretee) {
                return;
            }
            if (System.currentTimeMillis() - derniereActivite
                    > inactiviteS * 1000) {
                System.exit(0);
            }
        }
    }
}

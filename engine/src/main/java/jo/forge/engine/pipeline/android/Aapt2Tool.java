package jo.forge.engine.pipeline.android;

import jo.forge.engine.diag.Diagnostic;
import jo.forge.engine.diag.DiagnosticSink;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Outil {@code aapt2} natif : compilation et liaison des ressources Android.
 *
 * <p>Exécution sous-processus <strong>bornée</strong> (délai d'exécution obligatoire —
 * le moteur de référence n'en met aucun, constat S-8) et <strong>annulable</strong> :
 * l'interruption du thread (annulation D-08) détruit le processus immédiatement, aucun
 * orphelin ne survit au build.</p>
 *
 * <p>Les diagnostics sont demandés par l'analyse de la sortie standard d'erreur
 * (aapt2 n'a pas d'API) au format {@code fichier:ligne[:colonne]: error: message} —
 * les erreurs non localisées deviennent des diagnostics sans position. À l'échec, un
 * <em>autotest</em> ({@code aapt2 version}) distingue « le binaire ne s'exécute pas
 * sur cette machine » (ABI, noyau) de « les entrées sont fausses ».</p>
 *
 * <p>Bit exécutable : l'installateur pose {@code +x} sur tout le contenu du moteur
 * ({@code EngineInstaller.poserLectureSeule}), mais un binaire pointé par la
 * propriété {@code forge.aapt2} ou copié à la main peut ne pas l'être — la première
 * exécution répare le droit (échec propre et lisible s'il ne peut pas l'être) au
 * lieu d'un {@code Permission denied} nu de {@code ProcessBuilder}.</p>
 */
public final class Aapt2Tool {

    /** Outil émetteur des diagnostics. */
    public static final String TOOL = "aapt2";

    /** Délai maximal d'une commande aapt2. */
    static final Duration TIMEOUT = Duration.ofMinutes(5);

    /**
     * Mot d'erreur en ligne non localisée (R6, constat L-7) : « error » ou
     * « erreur », insensible à la casse, comme mot isolé.
     */
    private static final Pattern WORD_ERROR = Pattern.compile(
            "(?i)(?<![a-z])(error|erreur)(?![a-z])");

    /**
     * Décomptes et négations sains (R6, constat L-7) : « 0 errors »,
     * « 12 errors », « no error found », « sans erreur » ne sont PAS des
     * erreurs — avant, « BUILD SUCCESSFUL, 0 errors » devenait un
     * diagnostic ERROR.
     */
    private static final Pattern ERRORS_DENIED = Pattern.compile(
            "(?i)(?<![a-z0-9])((\\d+)|(no|zero|without|sans))\\s+(errors?|erreurs?)"
                    + "(?![a-z])");

    /** Ligne aapt2 : chemin:ligne[:colonne][-ligne[:colonne]]: (error|warning): message — casse indifférente (« Error: » aussi). */
    private static final Pattern LINE_LOCALIZED = Pattern.compile(
            "(?i)^(.+?):(\\d+)(?::(\\d+))?(?:-\\d+(?::\\d+)?)?:\\s*(error|warning):\\s*(.*)$");

    private final Path binary;

    /** Bit exécutable déjà assuré pour ce binaire (une seule tentative par outil). */
    private boolean executableEnsured;

    /**
     * Crée l'outil.
     *
     * @param binaire chemin exécutable d'aapt2 (fourni par le composant installé, par
     *                ABI — décision D-04).
     */
    public Aapt2Tool(Path binary) {
        this.binary = binary;
    }

    /**
     * Chemin du binaire wrappé.
     *
     * @return le chemin.
     */
    public Path binary() {
        return binary;
    }

    /**
     * Autotest : la version du binaire s'exécute-t-elle sur cette machine ?
     *
     * @return les lignes de diagnostic à journaliser (vide si tout va bien).
     */
    public List<String> autotest() {
        try {
            Result result = execute(List.of("version"));
            String banner = (String.join(" ", result.exited) + " "
                    + String.join(" ", result.errors)).trim();
            if (result.success) {
                return List.of("[diagnostic] aapt2 version répond (" + banner
                        + ") : le binaire s'exécute, l'échec vient des entrées");
            }
            return List.of("[diagnostic] aapt2 version ÉCHOUE aussi :"
                    + " le binaire ne s'exécute pas sur cette machine (ABI ou noyau ?)"
                    + " — remplacez le composant aapt2");
        } catch (IOException e) {
            return List.of("[diagnostic] aapt2 version ne démarre pas : " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of("[diagnostic] aapt2 version interrompu (annulation du build)");
        }
    }

    /**
     * Répare le bit exécutable avant la première exécution (voir la javadoc de
     * classe) ; idempotent, jamais fatal deux fois.
     */
    private void ensureExecutable() throws IOException {
        if (executableEnsured) {
            return;
        }
        if (Files.isRegularFile(binary) && !Files.isExecutable(binary)
                && !binary.toFile().setExecutable(true, true)) {
            throw new IOException("aapt2 n'est pas exécutable et le droit ne peut pas "
                    + "être posé : " + binary
                    + " (réinstallez le composant aapt2 ou posez +x à la main)");
        }
        executableEnsured = true;
    }

    /**
     * Compile un répertoire de ressources en archive plate.
     *
     * @param répertoireRes répertoire {@code res} à compiler.
     * @param archive       archive de sortie (fichier .zip).
     * @param diagnostics   puits des diagnostics.
     * @throws IOException en cas d'échec du sous-processus (le détail est dans les
     *                     diagnostics et le journal).
     */
    public void compiler(Path directoryRes, Path archive, DiagnosticSink diagnostics)
            throws IOException, InterruptedException {
        Files.createDirectories(archive.getParent());
        require(execute(List.of("compile", "--dir", directoryRes.toString(),
                "-o", archive.toString())), diagnostics);
    }

    /**
     * Lie les archives compilées avec le manifeste et la plate-forme : produit l'APK
     * de base (ressources + manifeste) et les sources R.
     *
     * <p><b>Correctif v0.4.6</b> (l'échec appareil « resource 'styleable/SearchView'
     * has a conflicting value », material 1.12.0 contre appcompat 1.7.0) : les
     * ressources des AAR passent en SURCOUCHES {@code -R}, celles du module
     * seules restent la BASE positionnelle. aapt2 refuse que DEUX bases
     * déclarent la même ressource (le styleable {@code SearchView} existe dans
     * appcompat ET material avec des attrs {@code android:} différents —
     * reproductible en liant les deux AAR en positionnels), tandis que les
     * surcouches s'ACCUMULENT : la dernière gagne le conflit et VOIT les
     * ressources des précédentes (les attrs d'une bibliothèque qu'une autre
     * référence, comme {@code drawerLayoutStyle} de drawerlayout dans
     * material). Les surcouches vont donc dans l'ordre CROISSANT de priorité —
     * dépendances profondes d'abord, dépendances directes en dernier (elles
     * recouvrent : la même priorité que Gradle). Les ressources du module,
     * elles, recouvrent TOUT : la base prime sur les surcouches.
     *
     * @param libraryArchives archives plates compilées des AAR — surcouches
     *                               {@code -R} dans l'ordre croissant de priorité
     *                               (la dernière recouvre les précédentes).
     * @param archivesModule        archives plates compilées du module — base
     *                               positionnelle, la priorité la plus haute.
     * @param manifeste    manifeste Android du module (déjà fusionné avec les
     *                     bibliothèques).
     * @param androidJar   jar de la plate-forme cible.
     * @param namespace    paquet des classes R à générer.
     * @param paquetsSupplémentaires paquets des manifestes d'AAR : chacun reçoit
     *                     son {@code R} avec les identifiants finaux de
     *                     l'application ({@code --extra-packages}) — les classes
     *                     d'une bibliothèque référencent leur {@code R} propre.
     * @param minSdk       niveau d'API minimal.
     * @param targetSdk    niveau d'API cible.
     * @param versionCode  code de version de l'application.
     * @param versionName  nom de version de l'application.
     * @param sortieApk    APK de base produit.
     * @param sourcesR     répertoire des sources R générées.
     * @param assetsDirs   répertoires d'assets à inclure (éventuellement vide).
     * @param diagnostics  puits des diagnostics.
     * @throws IOException en cas d'échec (détail dans diagnostics/journal).
     */
    public void link(List<Path> libraryArchives, List<Path> archivesModule,
                     Path manifest, Path androidJar,
                     String namespace, List<String> packagesAdditional,
                     int minSdk, int targetSdk, int versionCode, String versionName,
                     Path exitedApk, Path sourcesR,
                     List<Path> assetsDirs, DiagnosticSink diagnostics)
            throws IOException, InterruptedException {
        link(libraryArchives, archivesModule, manifest, androidJar, namespace,
                packagesAdditional, minSdk, targetSdk, versionCode, versionName,
                exitedApk, sourcesR, assetsDirs, null, false, diagnostics);
    }

    /**
     * La liaison COMPLÈTE (chantier 7) : les règles de CONSERVATION R8 du
     * manifeste ({@code --proguard}, le geste d'AGP — activités, services et
     * autres composants déclarés y restent adressables) et le format PROTO de
     * la sortie ({@code --proto-format}, la matière du bundle AAB) en plus.
     *
     * @param libraryArchives surcouches des AAR (priorité croissante).
     * @param archivesModule  archives du module (la base, recouvre tout).
     * @param manifest        manifeste fusionné.
     * @param androidJar      jar de la plate-forme.
     * @param namespace       paquet des classes R générées.
     * @param packagesAdditional paquets R supplémentaires des AAR.
     * @param minSdk          niveau d'API minimal.
     * @param targetSdk       niveau d'API cible.
     * @param versionCode     code de version.
     * @param versionName     nom de version.
     * @param exitedApk       APK de base produit (proto si demandé).
     * @param sourcesR        répertoire des sources R générées.
     * @param assetsDirs      répertoires d'assets à inclure (éventuellement vide).
     * @param proguardRules   sortie des règles de conservation du manifeste,
     *                       ou {@code null} pour ne pas les demander.
     * @param protoFormat     {@code true} : la sortie en format PROTO (AAB).
     * @param diagnostics     puits des diagnostics.
     * @throws IOException en cas d'échec (détail dans diagnostics/journal).
     */
    public void link(List<Path> libraryArchives, List<Path> archivesModule,
                     Path manifest, Path androidJar,
                     String namespace, List<String> packagesAdditional,
                     int minSdk, int targetSdk, int versionCode, String versionName,
                     Path exitedApk, Path sourcesR,
                     List<Path> assetsDirs, Path proguardRules, boolean protoFormat,
                     DiagnosticSink diagnostics)
            throws IOException, InterruptedException {
        Files.createDirectories(sourcesR);
        Files.createDirectories(exitedApk.getParent());
        List<String> arguments = new ArrayList<>(List.of(
                "link",
                "-o", exitedApk.toString(),
                "-I", androidJar.toString(),
                "--manifest", manifest.toString(),
                "--java", sourcesR.toString(),
                "--custom-package", namespace,
                "--min-sdk-version", Integer.toString(minSdk),
                "--target-sdk-version", Integer.toString(targetSdk),
                "--auto-add-overlay",
                "--version-code", Integer.toString(versionCode),
                "--version-name", versionName));
        if (proguardRules != null) {
            Files.createDirectories(proguardRules.getParent());
            // Le geste d'AGP : les composants DU MANIFESTE restent adressables
            // (activités, services, récepteurs… — sans ces règles, R8 les
            // effacerait comme du code mort).
            arguments.add("--proguard");
            arguments.add(proguardRules.toString());
        }
        if (protoFormat) {
            arguments.add("--proto-format");
        }
        if (!packagesAdditional.isEmpty()) {
            arguments.add("--extra-packages");
            arguments.add(String.join(":", packagesAdditional));
        }
        for (Path assets : assetsDirs) {
            arguments.add("-A");
            arguments.add(assets.toString());
        }
        // Les AAR en surcouches (la dernière recouvre, toutes voient les
        // précédentes) ; le module en base (il recouvre tout).
        for (Path archive : libraryArchives) {
            arguments.add("-R");
            arguments.add(archive.toString());
        }
        archivesModule.forEach(archive -> arguments.add(archive.toString()));
        require(execute(arguments), diagnostics);
    }

    /**
     * Exécute une commande aapt2 avec délai et interruption.
     */
    private Result execute(List<String> arguments) throws IOException, InterruptedException {
        ensureExecutable();
        List<String> command = new ArrayList<>();
        command.add(binary.toString());
        command.addAll(arguments);
        ProcessBuilder constructeur = new ProcessBuilder(command);
        constructeur.redirectErrorStream(false);
        Process process = constructeur.start();
        List<String> exited = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        // Lecteurs en arrière-plan : sans eux, un tampon plein bloquerait aapt2.
        Thread readExited = read(process.getInputStream(), exited);
        Thread readErrors = read(process.getErrorStream(), errors);
        readExited.start();
        readErrors.start();
        boolean finished;
        try {
            finished = process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException cancellation) {
            // D-08 : le build est annulé — pas d'orphelin.
            process.destroyForcibly();
            throw cancellation;
        }
        if (!finished) {
            process.destroyForcibly();
            throw new IOException("aapt2 " + arguments.get(0) + " : délai de "
                    + TIMEOUT + " dépassé (processus détruit)");
        }
        wait(readExited);
        wait(readErrors);
        return new Result(process.exitValue() == 0, exited, errors);
    }

    /**
     * Exige la réussite ; à l'échec : diagnostics parsés + autotest, puis exception
     * lisible.
     */
    private void require(Result result, DiagnosticSink diagnostics) throws IOException {
        for (String line : result.errors) {
            Diagnostic diagnostic = parserLine(line);
            if (diagnostic != null) {
                diagnostics.report(diagnostic);
            }
        }
        if (result.success) {
            return;
        }
        List<String> autotest = autotest();
        StringBuilder message = new StringBuilder("aapt2 a échoué");
        for (String line : autotest) {
            message.append(" — ").append(line);
        }
        throw new IOException(message.toString());
    }

    /**
     * Parse une ligne de diagnostic aapt2 en diagnostic structuré.
     */
    static Diagnostic parserLine(String line) {
        if (line.isBlank()) {
            return null;
        }
        Matcher shape = LINE_LOCALIZED.matcher(line.trim());
        if (shape.matches()) {
            return new Diagnostic(
                    shape.group(4).equalsIgnoreCase("error")
                            ? jo.forge.api.BuildEvent.Severity.ERROR
                            : jo.forge.api.BuildEvent.Severity.WARNING,
                    shape.group(1),
                    Integer.parseInt(shape.group(2)),
                    shape.group(3) == null ? 0 : Integer.parseInt(shape.group(3)),
                    "aapt2",
                    shape.group(5),
                    TOOL);
        }
        // Ligne non localisée (R6, constat L-7) : le mot d'erreur compte SANS
        // la casse (« Error: … » aussi — avant : ignoré), mais jamais dans un
        // contexte manifestement sain (décompte ou négation).
        if (WORD_ERROR.matcher(line).find()
                && !ERRORS_DENIED.matcher(line).find()) {
            return Diagnostic.error(TOOL, line.trim());
        }
        return null;
    }

    private static Thread read(java.io.InputStream stream, List<String> target) {
        return new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    target.add(line);
                }
            } catch (IOException ignored) {
                // Processus mort : flux fermé.
            }
        }, "aapt2-lecture");
    }

    private static void wait(Thread thread) throws InterruptedException {
        thread.join(TimeUnit.SECONDS.toMillis(10));
    }

    /** Résultat d'une commande. */
    private record Result(boolean success, List<String> exited, List<String> errors) {
    }
}

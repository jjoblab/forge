package jo.forge.fidelite;

import jo.forge.api.BuildEvent;
import jo.forge.api.BuildOptions;
import jo.forge.api.BuildRequest;
import jo.forge.client.EngineClient;
import jo.forge.client.JavaVmLauncher;
import jo.forge.client.VmSpec;
import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.zip.ZipFile;

/**
 * Le pipeline d'UN projet du corpus (chantier 5) : cloner au commit figé,
 * construire avec GRADLE (assembleDebug — la référence), construire avec
 * FORGE (le moteur lancé en VM séparée, comme la coquille), comparer les
 * deux APK, classer. Chaque étape consigne son issue — un projet qui échoue
 * à une étape est un RÉSULTAT, jamais une interruption du banc.
 *
 * <p>Honnêteté des clones : superficiels ({@code git fetch --depth 1} du
 * commit figé), avec épargne du sous-répertoire ({@code sparse-checkout})
 * pour les dépôts multi-projets — le corpus n'a pas besoin de l'historique,
 * le commit figé le remplace.</p>
 */
final class PipelineFidelite {

    private final Path travail;
    private final Path forgeHome;
    private final Path aapt2;
    private final List<Classement.EcartAccepte> acceptes;
    private final long delaiMaxS;

    PipelineFidelite(Path travail, Path forgeHome, Path aapt2,
                     List<Classement.EcartAccepte> acceptes, long delaiMaxS) {
        this.travail = travail;
        this.forgeHome = forgeHome;
        this.aapt2 = aapt2;
        this.acceptes = acceptes;
        this.delaiMaxS = delaiMaxS;
    }

    /** Le résultat d'un projet : le classement et le détail. */
    record ResultatProjet(String classement, List<CompareApk.Ecart> ecarts,
                          String detail, int nbClassesReference, int nbClassesForge) {

        /** La vue JSON du résultat (rapport comparable). */
        Map<String, Object> json() {
            Map<String, Object> carte = new LinkedHashMap<>();
            carte.put("classement", classement);
            carte.put("detail", detail);
            carte.put("classesRéférence", nbClassesReference);
            carte.put("classesForge", nbClassesForge);
            List<Object> ecartsJson = new ArrayList<>();
            for (CompareApk.Ecart ecart : ecarts) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("axe", ecart.axe());
                e.put("détail", ecart.detail());
                ecartsJson.add(e);
            }
            carte.put("écarts", ecartsJson);
            return carte;
        }
    }

    /**
     * Exécute le pipeline pour une entrée du corpus.
     *
     * @param entree l'entrée.
     * @return le résultat (jamais d'exception pour un échec de projet —
     *         l'échec EST le résultat).
     */
    ResultatProjet executer(EntreeCorpus entree) {
        Path racineProjet;
        try {
            racineProjet = cloner(entree);
        } catch (Exception echecClone) {
            return new ResultatProjet("RÉFÉRENCE_EN_ÉCHEC", List.of(),
                    "clone impossible : " + message(echecClone), 0, 0);
        }
        // L'échec franc d'une ENTRÉE FAUSSE (constat du 2026-12-05, trois
        // itérations de recherche : compose-rally pointait Rally/, répertoire
        // RETIRÉ du dépôt avant le commit épinglé — le « pas de wrapper » qui
        // en découlait racontait tout sauf la cause) : le répertoire annoncé
        // par le corpus doit EXISTER au commit figé, et son absence se dit
        // avec le contenu réel du dépôt.
        if (!Files.isDirectory(racineProjet)) {
            return new ResultatProjet("RÉFÉRENCE_EN_ÉCHEC", List.of(),
                    "répertoire " + entree.repertoire() + " introuvable dans le"
                            + " dépôt au commit "
                            + entree.commit().substring(0, 8)
                            + " (contenu : "
                            + listeRepertoire(racineProjet.getParent()) + ")",
                    0, 0);
        }
        // --- La référence Gradle ---
        Path apkReference;
        try {
            apkReference = construireAvecGradle(entree, racineProjet);
        } catch (Exception echecGradle) {
            return new ResultatProjet("RÉFÉRENCE_EN_ÉCHEC", List.of(),
                    "build Gradle en échec : " + message(echecGradle), 0, 0);
        }
        // --- Forge ---
        try {
            return construireAvecForge(entree, racineProjet, apkReference);
        } catch (Exception echecForge) {
            return new ResultatProjet("ÉCHEC", List.of(),
                    "build Forge en échec : " + message(echecForge), 0, 0);
        }
    }

    /**
     * Clone le projet au commit figé (superficiel — un seul commit, le
     * working tree est complet). Le clone est MIS EN CACHE par dépôt (les
     * six entrées compose-samples ne clonent pas six fois le même dépôt).
     */
    private Path cloner(EntreeCorpus entree) throws IOException, InterruptedException {
        Path depot = travail.resolve("clones").resolve(entree.nomDepot());
        if (!Files.isDirectory(depot.resolve(".git"))) {
            Files.createDirectories(depot.getParent());
            executer(travail, new String[]{
                    "git", "init", depot.toString()}, 120);
            executer(travail, new String[]{
                    "git", "-C", depot.toString(),
                    "remote", "add", "origin", entree.url()}, 60);
        }
        // PLUS D'ÉPARGNE DE SOUS-RÉPERTOIRE (constats CI du 2026-12-05, trois
        // itérations) : le sparse-checkout privait les entrées SOUS-RÉPERTOIRE
        // du wrapper de la racine (compose-samples), et la re-matérialisation
        // d'un clone restauré du cache s'est révélée dépendante de la version
        // de git — le clone est SUPERFICIEL (un commit : le coût réseau est
        // déjà payé), le working tree complet ne coûte que du disque. Un clone
        // en cache d'avant ce correctif peut être en mode épargne : le
        // désactiver, AU MIEUX, rend le checkout suivant complet.
        executerAuMieux(travail, new String[]{
                "git", "-C", depot.toString(),
                "sparse-checkout", "disable"}, 60);
        // Toujours se replacer au commit figé (le clone peut être en cache
        // d'une exécution précédente) : fetch superficiel + checkout forcé.
        executer(travail, new String[]{
                "git", "-C", depot.toString(), "fetch", "--depth", "1",
                "origin", entree.commit()}, 1800);
        executer(travail, new String[]{
                "git", "-C", depot.toString(), "checkout", "--force",
                "FETCH_HEAD"}, 120);
        executer(travail, new String[]{
                "git", "-C", depot.toString(), "clean", "-fd"}, 120);
        return depot.resolve(entree.repertoire());
    }

    /**
     * La référence : {@code ./gradlew assembleDebug} du projet (son PROPRE
     * wrapper — chaque projet amène sa version de Gradle).
     */
    private Path construireAvecGradle(EntreeCorpus entree, Path racineProjet)
            throws IOException, InterruptedException {
        // Le wrapper du PROJET d'abord ; sinon celui de la RACINE du dépôt
        // (compose-samples : une entrée par sous-répertoire, le wrapper vit
        // à la racine — le script résout son jar relativement à LUI-MÊME,
        // Gradle construit le répertoire COURANT, le sous-répertoire).
        Path gradlew = racineProjet.resolve("gradlew");
        String commande = "./gradlew";
        if (!Files.isRegularFile(gradlew)) {
            Path racineDepot = racineProjet.getParent();
            if (racineDepot == null
                    || !Files.isRegularFile(racineDepot.resolve("gradlew"))) {
                throw new IOException("pas de wrapper Gradle (gradlew) — projet non"
                        + " constructible en référence ; contenu de la racine du"
                        + " dépôt : " + listeRepertoire(racineProjet.getParent()));
            }
            gradlew = racineDepot.resolve("gradlew");
            commande = "../gradlew";
        }
        executer(racineProjet, new String[]{"chmod", "+x",
                gradlew.toAbsolutePath().toString()}, 30);
        // Sobriété mémoire du Gradle de RÉFÉRENCE : tas plafonné, UN travailleur,
        // kotlinc EN PROCESSUS (sinon son démon prend un JVM à part) — le banc
        // de fidélité tourne sur des machines contraintes (le tueur mémoire du
        // noyau a abattu le démon sur un projet Kotlin du corpus, mesuré) ; sur
        // les exécutants CI généreux, ces drapeaux ne font que borner.
        executer(racineProjet, new String[]{commande, "--no-daemon",
                "-Dorg.gradle.jvmargs=-Xmx1536m", "--max-workers=1",
                "-Pkotlin.compiler.execution.strategy=in-process",
                "assembleDebug", "-x", "lint"}, 3600);
        // Sorties : outputs/APK — le chercheur descend vers debug/ ou
        // <flavor>/debug/ (markor, mesuré : trois flavors).
        Path sorties = racineProjet.resolve(entree.module()).resolve(
                "build/outputs/apk");
        return trouverApk(sorties, "l'APK Gradle");
    }

    /**
     * Forge : le moteur en VM séparée, comme la coquille — la construction se
     * fait sur une COPIE du projet (Forge écrit dans build/ et .forge/ ; la
     * sortie de Gradle doit rester la référence intacte).
     */
    private ResultatProjet construireAvecForge(EntreeCorpus entree, Path racineProjet,
                                               Path apkReference)
            throws Exception {
        Path copie = travail.resolve("forge").resolve(entree.nom());
        if (Files.isDirectory(copie)) {
            supprimer(copie);
        }
        copier(racineProjet, copie);
        // Les sorties de Gradle ne rejoignent pas la copie (source seule) :
        // elles seraient prises pour des sources générées.
        supprimer(copie.resolve("build"));
        try (var parcours = Files.walk(copie)) {
            parcours.filter(p -> p.getFileName().toString().equals("build")
                            && p.getParent() != null
                            && Files.isDirectory(p))
                    .forEach(PipelineFidelite::supprimerSilencieux);
        }

        CompletableFuture<BuildEvent.BuildFinished> fin = new CompletableFuture<>();
        List<String> journaux = new ArrayList<>();
        Path engineDir = forgeHome.resolve("engines")
                .resolve(jo.forge.engine.EngineVersion.CURRENT);
        VmSpec spec = new VmSpec(List.of(System.getProperty("java.class.path")),
                "jo.forge.engine.bootstrap.EngineMain", 1024, List.of("--lang=fr"),
                Map.of("FORGE_ENGINE_DIR", engineDir.toString()));
        EngineClient client = EngineClient.launch(new JavaVmLauncher(), spec,
                "fidelite", evenement -> {
                    if (evenement instanceof BuildEvent.BuildFinished termine) {
                        fin.complete(termine);
                    } else if (evenement instanceof BuildEvent.LogEvent ligne) {
                        synchronized (journaux) {
                            if (journaux.size() < 2000) {
                                journaux.add(ligne.message());
                            }
                        }
                    }
                }, () -> { }, null);
        boolean reussi;
        String message;
        try {
            client.startBuild(new BuildRequest("fidelite-" + entree.nom(),
                    copie.toString(),
                    new BuildOptions(2, false, false, false, 4096, "x86_64",
                            BuildEvent.LogEvent.LogLevel.LIFECYCLE,
                            List.of("assemble"), "fr"))).get(120, TimeUnit.SECONDS);
            BuildEvent.BuildFinished termine = fin.get(delaiMaxS, TimeUnit.SECONDS);
            reussi = termine.success();
            message = termine.message();
        } catch (TimeoutException delai) {
            client.cancel("fidelite-" + entree.nom());
            reussi = false;
            message = "délai dépassé (" + delaiMaxS + " s)";
        } finally {
            try {
                client.shutdown().get(15, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Moteur muet : destruction immédiate.
            }
            client.kill();
        }

        // Le refus franc d'import se lit dans les journaux : le mur des
        // plugins générateurs de code (safeargs, google-services, kapt…).
        boolean refuse = !reussi && refusDetecte(journaux);
        if (!reussi && !refuse) {
            return new ResultatProjet("ÉCHEC", List.of(),
                    message + " ; dernières lignes : " + dernieresLignes(journaux),
                    0, 0);
        }
        if (refuse) {
            return new ResultatProjet("NON_PRIS_EN_CHARGE_SIGNALÉ", List.of(),
                    "Forge a refusé : " + message, 0, 0);
        }
        Path sorties = copie.resolve(entree.module()).resolve(
                "build/outputs/apk");
        Path apkForge;
        try {
            apkForge = trouverApk(sorties, "l'APK Forge");
        } catch (IOException absent) {
            return new ResultatProjet("ÉCHEC", List.of(),
                    "Forge dit réussite mais l'APK est introuvable : " + absent,
                    0, 0);
        }
        CompareApk.Resultat comparaison = CompareApk.comparer(apkReference, apkForge,
                aapt2);
        String classement = Classement.classer(true, false, true,
                comparaison.ecarts(), acceptes);
        return new ResultatProjet(classement, comparaison.ecarts(),
                comparaison.identique() ? "aucun écart"
                        : comparaison.ecarts().size() + " écart(s)",
                comparaison.nbClassesReference(), comparaison.nbClassesForge());
    }

    /** Le refus franc d'import : le vocabulaire des murs du moteur. */
    private static boolean refusDetecte(List<String> journaux) {
        synchronized (journaux) {
            for (String ligne : journaux) {
                if (ligne.contains("plugin refusé")
                        || ligne.contains("non pris en charge")
                        || ligne.contains("génère du code")
                        || ligne.contains("kapt n'est pas exécuté")
                        || ligne.contains("ÉCHEC : l'import")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String dernieresLignes(List<String> journaux) {
        synchronized (journaux) {
            int depuis = Math.max(0, journaux.size() - 8);
            return String.join(" | ", journaux.subList(depuis, journaux.size()));
        }
    }

    /**
     * L'unique APK debug d'un répertoire de sorties — les projets À FLAVORS
     * le posent sous {@code apk/<flavor>/debug/} (markor, mesuré), les autres
     * sous {@code apk/debug/}. Choix déterministe : sans flavor d'abord, un
     * flavor « default » ensuite, sinon le premier par ordre alphabétique —
     * le MÊME choix des deux côtés (Gradle et Forge comparent le même APK).
     */
    private static Path trouverApk(Path sorties, String quoi) throws IOException {
        if (!Files.isDirectory(sorties)) {
            throw new IOException(quoi + " : répertoire de sorties absent ("
                    + sorties + ")");
        }
        List<Path> apks = new ArrayList<>();
        try (var parcours = Files.walk(sorties)) {
            parcours.filter(p -> p.getFileName().toString().endsWith(".apk"))
                    .forEach(apks::add);
        }
        apks.sort(Path::compareTo);
        if (apks.isEmpty()) {
            throw new IOException(quoi + " : aucun APK sous " + sorties);
        }
        // Sans flavor : apk/debug/x.apk (le parent du parent s'appelle "debug").
        for (Path apk : apks) {
            if (apk.getParent() != null && apk.getParent().getParent() != null
                    && apk.getParent().getParent().getFileName().toString()
                    .equals("apk")) {
                return apk;
            }
        }
        // Un flavor « default » (flavorDefault, default…) : le variant nu.
        for (Path apk : apks) {
            String chemin = apk.toString();
            if (chemin.contains("default") || chemin.contains("Default")) {
                return apk;
            }
        }
        return apks.get(0);
    }

    /**
     * Le contenu lisible d'un répertoire pour un message d'échec (premiers
     * noms, plafonnés) — l'évidence dans le diagnostic, pas dans le journal
     * d'un exécutant éphémère. Plafond 20 : assez pour voir les répertoires
     * d'un dépôt multi-projets réel (le plafond de 12 masquait précisément
     * la réponse à « où est Rally ? »).
     */
    private static String listeRepertoire(Path repertoire) {
        if (repertoire == null || !Files.isDirectory(repertoire)) {
            return "(répertoire introuvable : " + repertoire + ")";
        }
        try (var liste = Files.list(repertoire)) {
            StringBuilder texte = new StringBuilder("[");
            liste.map(p -> p.getFileName().toString())
                    .sorted()
                    .limit(20)
                    .forEach(n -> {
                        if (texte.length() > 1) {
                            texte.append(", ");
                        }
                        texte.append(n);
                    });
            return texte.append("]").toString();
        } catch (IOException illisible) {
            return "(illisible)";
        }
    }

    /** Le nom de journal d'une commande : le NOM DE BASE nettoyé — "./gradlew"
     * donnait "._gradlew…", un fichier CACHÉ que personne ne retrouve. */
    private static String nomDeJournal(String binaire) {
        String base = binaire.substring(binaire.lastIndexOf('/') + 1);
        return base.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** Exécute une commande, son journal va dans travail/journaux/. */
    private void executer(Path repertoire, String[] commande, long delaiSecondes)
            throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(commande);
        builder.directory(repertoire.toFile());
        builder.environment().put("ANDROID_HOME",
                System.getenv().getOrDefault("ANDROID_HOME", ""));
        Files.createDirectories(travail.resolve("journaux"));
        String nom = nomDeJournal(commande[0]) + "-" + System.nanoTime() + ".log";
        Path journal = travail.resolve("journaux").resolve(nom);
        builder.redirectOutput(journal.toFile());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        if (!process.waitFor(delaiSecondes, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("délai dépassé (" + delaiSecondes + " s) : "
                    + String.join(" ", commande));
        }
        if (process.exitValue() != 0) {
            String queue = "";
            try {
                List<String> lignes = Files.readAllLines(journal, StandardCharsets.UTF_8);
                queue = String.join(" | ", lignes.subList(
                        Math.max(0, lignes.size() - 6), lignes.size()));
            } catch (IOException ignored) {
                // Journal illisible : le code de sortie suffit.
            }
            throw new IOException("code " + process.exitValue() + " : "
                    + String.join(" ", commande) + " — " + queue);
        }
    }

    /**
     * Exécute une commande AU MIEUX : un échec (code non nul, chemin absent
     * du commit) n'est PAS une panne du pipeline — l'appelant sait ce que le
     * succès lui apporte et ce que l'absence dira plus loin (le message
     * franc du moment venu vaut mieux qu'un échec générique ici).
     */
    private void executerAuMieux(Path repertoire, String[] commande,
                                 long delaiSecondes) {
        try {
            executer(repertoire, commande, delaiSecondes);
        } catch (Exception sansConsequence) {
            // Au mieux, justement.
        }
    }

    private static void supprimerSilencieux(Path rep) {
        try {
            supprimer(rep);
        } catch (IOException ignored) {
            // Une sortie Gradle récalcitrante ne bloque pas le banc : la
            // construction la recouvrira.
        }
    }

    private static void supprimer(Path racine) throws IOException {
        if (!Files.exists(racine)) {
            return;
        }
        try (var parcours = Files.walk(racine)) {
            parcours.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) {
                            // Déjà parti.
                        }
                    });
        }
    }

    private static void copier(Path source, Path cible) throws IOException {
        try (var parcours = Files.walk(source)) {
            for (Path fichier : parcours.toList()) {
                Path cibleFichier = cible.resolve(source.relativize(fichier).toString());
                if (Files.isDirectory(fichier)) {
                    Files.createDirectories(cibleFichier);
                } else {
                    Files.createDirectories(cibleFichier.getParent());
                    Files.copy(fichier, cibleFichier);
                }
            }
        }
    }

    private static String message(Throwable erreur) {
        Throwable cause = erreur;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getMessage() == null
                ? cause.getClass().getSimpleName() : cause.getMessage();
    }
}

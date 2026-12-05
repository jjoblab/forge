package jo.forge.fidelite;

import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Le lanceur du banc de fidélité (chantier 5) : une seule commande construit
 * le corpus avec Gradle et Forge, compare et publie le tableau de bord.
 *
 * <pre>
 * ./gradlew :fidelity:run --args="--projets markor"        # un projet
 * ./gradlew :fidelity:run                                   # tout le corpus
 * ./gradlew :fidelity:run --args="--comparer a.apk f.apk"  # la comparaison seule
 * </pre>
 *
 * <p>Prérequis : {@code ANDROID_HOME} (aapt2 des build-tools, android.jar),
 * {@code git} et le réseau (clone + Gradle + résolution Maven des deux côtés).
 * Les résultats partent dans {@code fidelity/resultats/<date>.json} et le
 * tableau de bord régénéré dans {@code docs/fidelite.md}.</p>
 */
public final class FideliteMain {

    /** La cible de compatibilité publiée (annexe A de la feuille de route). */
    private static final int CIBLE_POURCENT = 70;

    private FideliteMain() {
    }

    /**
     * Point d'entrée.
     *
     * @param args les arguments (voir l'aide).
     */
    public static void main(String[] args) throws IOException {
        System.exit(executer(args));
    }

    /**
     * Exécute le banc ; 0 = terminé, 2 = erreur d'infrastructure (corpus
     * illisible, arguments faux — PAS un échec de projet, qui est un
     * RÉSULTAT), 3 = invocation invalide.
     */
    static int executer(String[] args) throws IOException {
        String projetsDemandes = null;
        Path corpusFichier = null;
        Path travail = null;
        Path sortie = null;
        String nomResultat = null;
        Path tableau = null;
        Path aapt2 = null;
        Path apkReference = null;
        Path apkForge = null;
        long delaiMaxS = 3600;
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            switch (argument) {
                case "--projets" -> projetsDemandes = valeur(++i, args, argument);
                case "--corpus" -> corpusFichier = Path.of(valeur(++i, args, argument));
                case "--travail" -> travail = Path.of(valeur(++i, args, argument));
                case "--sortie" -> sortie = Path.of(valeur(++i, args, argument));
                case "--resultat" -> nomResultat = valeur(++i, args, argument);
                case "--tableau" -> tableau = Path.of(valeur(++i, args, argument));
                case "--aapt2" -> aapt2 = Path.of(valeur(++i, args, argument));
                case "--delai-max-s" -> delaiMaxS = Long.parseLong(
                        valeur(++i, args, argument));
                case "--comparer" -> {
                    apkReference = Path.of(valeur(++i, args, argument));
                    apkForge = Path.of(valeur(++i, args, argument));
                }
                case "--fusionner" -> {
                    return fusionner(args, i + 1);
                }
                case "--aide", "-h" -> {
                    System.out.println(aide());
                    return 0;
                }
                default -> {
                    System.err.println("argument inconnu : " + argument);
                    System.err.println(aide());
                    return 3;
                }
            }
        }
        try {
            if (apkReference != null && apkForge != null) {
                return comparerSeul(apkReference, apkForge, aapt2, sortie);
            }
            return executerCorpus(projetsDemandes, corpusFichier, travail, sortie,
                    nomResultat, tableau, aapt2, delaiMaxS);
        } catch (IOException | InterruptedException echec) {
            System.err.println("échec du banc de fidélité : " + echec.getMessage());
            return 2;
        }
    }

    /** Le mode comparaison seule : deux APK, les écarts, rien d'autre. */
    private static int comparerSeul(Path apkReference, Path apkForge, Path aapt2,
                                    Path sortie) throws IOException, InterruptedException {
        CompareApk.Resultat comparaison = CompareApk.comparer(apkReference, apkForge,
                localiserAapt2(aapt2));
        System.out.println(comparaison.identique()
                ? "IDENTIQUE — aucun écart sur les cinq axes"
                : comparaison.ecarts().size() + " écart(s) :");
        for (CompareApk.Ecart ecart : comparaison.ecarts()) {
            System.out.println("  [" + ecart.axe() + "] " + ecart.detail());
        }
        System.out.println("classes : " + comparaison.nbClassesReference()
                + " (référence) / " + comparaison.nbClassesForge() + " (Forge)");
        if (sortie != null) {
            Files.createDirectories(sortie.toAbsolutePath().getParent());
            Files.writeString(sortie, Json.write(Map.of(
                    "ecarts", comparaison.ecarts().stream().map(e -> Map.of(
                            "axe", e.axe(), "detail", e.detail())).toList(),
                    "classesReference", comparaison.nbClassesReference(),
                    "classesForge", comparaison.nbClassesForge())),
                    StandardCharsets.UTF_8);
        }
        return 0;
    }

    /** Le mode corpus : cloner, construire, comparer, classer, publier. */
    private static int executerCorpus(String projetsDemandes, Path corpusFichier,
                                      Path travail, Path sortie, String nomResultat,
                                      Path tableau, Path aapt2, long delaiMaxS)
            throws IOException, InterruptedException {
        Path racine = racineDepot();
        if (corpusFichier == null) {
            corpusFichier = racine.resolve("fidelity/corpus.yml");
        }
        if (travail == null) {
            travail = racine.resolve("fidelity/build/fidelite");
        }
        if (sortie == null) {
            sortie = racine.resolve("fidelity/resultats");
        }
        if (tableau == null) {
            tableau = racine.resolve("docs/fidelite.md");
        }
        List<EntreeCorpus> corpus = Corpus.lire(corpusFichier);
        List<EntreeCorpus> selectionnes = new ArrayList<>();
        if (projetsDemandes == null || projetsDemandes.isBlank()) {
            selectionnes.addAll(corpus);
        } else {
            for (String nom : projetsDemandes.split(",")) {
                EntreeCorpus trouve = corpus.stream()
                        .filter(e -> e.nom().equals(nom.trim())).findFirst().orElse(null);
                if (trouve == null) {
                    throw new IOException("projet absent du corpus : " + nom);
                }
                selectionnes.add(trouve);
            }
        }
        List<Classement.EcartAccepte> acceptes = Classement.ecartsAcceptes(
                racine.resolve("fidelity/ecarts-acceptes.yml"));
        Files.createDirectories(travail);
        Files.createDirectories(sortie);
        Path forgeHome = travail.resolve("forge-home");
        Files.createDirectories(forgeHome.resolve("engines")
                .resolve(jo.forge.engine.EngineVersion.CURRENT));
        PipelineFidelite pipeline = new PipelineFidelite(travail, forgeHome,
                localiserAapt2(aapt2), acceptes, delaiMaxS);

        List<TableauDeBord.LigneProjet> lignes = new ArrayList<>();
        Map<String, Object> rapport = new LinkedHashMap<>();
        rapport.put("date", LocalDate.now().toString());
        rapport.put("moteur", jo.forge.engine.EngineVersion.CURRENT);
        List<Object> projetsJson = new ArrayList<>();
        for (EntreeCorpus entree : selectionnes) {
            System.out.println("=== " + entree.nom() + " (" + entree.commit()
                    .substring(0, 8) + ") ===");
            PipelineFidelite.ResultatProjet resultat = pipeline.executer(entree);
            System.out.println("    " + resultat.classement() + " — " + resultat.detail());
            lignes.add(new TableauDeBord.LigneProjet(entree.nom(),
                    entree.categories(), resultat.classement(), resultat.detail(),
                    resultat.ecarts().size(), resultat.nbClassesReference(),
                    resultat.nbClassesForge()));
            Map<String, Object> projetJson = new LinkedHashMap<>(resultat.json());
            projetJson.put("nom", entree.nom());
            projetJson.put("categories", entree.categories());
            projetJson.put("commit", entree.commit());
            projetsJson.add(projetJson);
        }
        rapport.put("projets", projetsJson);
        // Le nom du fichier de résultats : <date>-corpus.json par défaut ;
        // --resultat le RENOMME (la CI y passe lot<N>.json : les six lots
        // tournent sur des exécutants séparés, un nom commun s'écraserait au
        // téléchargement fusionné des artefacts — --sortie reste le
        // RÉPERTOIRE, l'option sémantique d'un fichier est ici).
        Path fichierResultats = sortie.resolve(nomResultat != null
                ? nomResultat : LocalDate.now() + "-corpus.json");
        Files.writeString(fichierResultats, Json.write(rapport), StandardCharsets.UTF_8);
        Files.writeString(tableau, TableauDeBord.rendre(
                new TableauDeBord.Execution(LocalDate.now().toString(), lignes),
                CIBLE_POURCENT), StandardCharsets.UTF_8);
        System.out.println("résultats : " + fichierResultats);
        System.out.println("tableau de bord : " + tableau);
        return 0;
    }

    /**
     * Localise aapt2 : explicite, sinon ANDROID_HOME/build-tools (la version
     * la plus haute), sinon null (les axes manifeste/ressources sont omis —
     * dit dans le résultat, jamais silencieux).
     */
    private static Path localiserAapt2(Path explicite) throws IOException {
        if (explicite != null) {
            return explicite;
        }
        String home = System.getenv("ANDROID_HOME");
        if (home == null) {
            home = System.getenv("ANDROID_SDK_ROOT");
        }
        if (home == null) {
            return null;
        }
        Path buildTools = Path.of(home, "build-tools");
        if (!Files.isDirectory(buildTools)) {
            return null;
        }
        try (var versions = Files.list(buildTools)) {
            return versions.filter(Files::isDirectory)
                    .sorted(java.util.Comparator.reverseOrder())
                    .map(v -> v.resolve("aapt2"))
                    .filter(Files::isExecutable)
                    .findFirst().orElse(null);
        }
    }

    /**
     * Le mode fusion : les résultats des LOTS de la CI (un JSON par lot)
     * deviennent UN tableau de bord — le reste des arguments après
     * {@code --fusionner} est la liste des fichiers JSON à fusionner
     * (répertoires acceptés : tous les *.json qu'ils contiennent).
     */
    private static int fusionner(String[] args, int depuis) throws IOException {
        Path racine = racineDepot();
        // Un projet = UNE ligne : les lots mesurent des projets DISJOINTS,
        // mais un résultat ancien (fichier commis, artefact rejoué) ne doit
        // jamais doubler la ligne — le DERNIER fichier qui parle d'un projet
        // gagne (les fichiers d'un répertoire se lisent triés, l'ordre des
        // arguments départage le reste).
        Map<String, TableauDeBord.LigneProjet> lignesParProjet =
                new LinkedHashMap<>();
        Map<String, Object> projetsFusionnes = new LinkedHashMap<>();
        String date = LocalDate.now().toString();
        for (int i = depuis; i < args.length; i++) {
            Path source = Path.of(args[i]);
            List<Path> fichiers = new ArrayList<>();
            if (Files.isDirectory(source)) {
                // Parcours RÉCURSIF (constat du run CI du 2026-12-05 : les
                // artefacts téléchargés avec merge-multiple CONSERVENT leur
                // structure — le résultat du lot vit à lots/resultats/*.json,
                // les journaux à lots/build/…/journaux — un listage plat ne
                // voyait RIEN et le tableau restait inchangé).
                try (var liste = Files.walk(source)) {
                    liste.filter(p -> p.getFileName().toString().endsWith(".json"))
                            .sorted().forEach(fichiers::add);
                }
            } else if (Files.isRegularFile(source)) {
                fichiers.add(source);
            }
            for (Path fichier : fichiers) {
                Object lu = Json.parse(Files.readString(fichier,
                        StandardCharsets.UTF_8));
                if (!(lu instanceof Map<?, ?> carte) || !(carte.get("projets")
                        instanceof List<?> projets)) {
                    System.err.println("résultat illisible (ignoré) : " + fichier);
                    continue;
                }
                if (carte.get("date") != null) {
                    date = String.valueOf(carte.get("date"));
                }
                for (Object projet : projets) {
                    if (!(projet instanceof Map<?, ?> p)) {
                        continue;
                    }
                    String nom = String.valueOf(p.get("nom"));
                    lignesParProjet.put(nom, new TableauDeBord.LigneProjet(
                            nom,
                            p.get("categories") instanceof List<?> cats
                                    ? cats.stream().map(String::valueOf).toList()
                                    : List.of(),
                            String.valueOf(p.get("classement")),
                            String.valueOf(p.get("detail")),
                            p.get("écarts") instanceof List<?> ecarts
                                    ? ecarts.size() : 0,
                            p.get("classesRéférence") instanceof Number n1
                                    ? n1.intValue() : 0,
                            p.get("classesForge") instanceof Number n2
                                    ? n2.intValue() : 0));
                    projetsFusionnes.put(nom, projet);
                }
            }
        }
        List<TableauDeBord.LigneProjet> lignes =
                new ArrayList<>(lignesParProjet.values());
        Path tableau = racine.resolve("docs/fidelite.md");
        Files.writeString(tableau, TableauDeBord.rendre(
                new TableauDeBord.Execution(date, lignes), CIBLE_POURCENT),
                StandardCharsets.UTF_8);
        Path fusionnes = racine.resolve("fidelity/resultats")
                .resolve(date + "-corpus-fusionne.json");
        Files.createDirectories(fusionnes.getParent());
        Map<String, Object> rapport = new LinkedHashMap<>();
        rapport.put("date", date);
        rapport.put("moteur", jo.forge.engine.EngineVersion.CURRENT);
        rapport.put("projets", new ArrayList<>(projetsFusionnes.values()));
        Files.writeString(fusionnes, Json.write(rapport), StandardCharsets.UTF_8);
        System.out.println(lignes.size() + " projet(s) fusionné(s) — tableau de bord : "
                + tableau + " ; résultats : " + fusionnes);
        return 0;
    }

    /** La racine du dépôt : remonte jusqu'au settings.gradle + fidelity/. */
    static Path racineDepot() {
        Path courant = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (courant != null) {
            if (Files.isRegularFile(courant.resolve("settings.gradle"))
                    && Files.isDirectory(courant.resolve("fidelity"))) {
                return courant;
            }
            courant = courant.getParent();
        }
        throw new IllegalStateException("racine du dépôt introuvable depuis "
                + System.getProperty("user.dir"));
    }

    private static String valeur(int indice, String[] args, String nom) {
        if (indice >= args.length) {
            throw new IllegalArgumentException("valeur manquante pour " + nom);
        }
        return args[indice];
    }

    private static String aide() {
        return """
                Banc de fidélité Forge face à Gradle (chantier 5)

                Usage : fidelite [options]

                --projets a,b      projets du corpus à exécuter (défaut : tous)
                --corpus fichier   corpus.yml (défaut : fidelity/corpus.yml du dépôt)
                --travail dossier  répertoire de travail (défaut : fidelity/build/fidelite)
                --sortie dossier   répertoire des résultats (défaut : fidelity/resultats)
                --resultat fichier nom du fichier de résultats (défaut : <date>-corpus.json)
                --tableau fichier  tableau de bord généré (défaut : docs/fidelite.md)
                --aapt2 chemin     binaire aapt2 (défaut : ANDROID_HOME/build-tools)
                --delai-max-s n    délai maximal par build (défaut : 3600)
                --comparer a f     comparer deux APK et afficher les écarts

                Classement : IDENTIQUE, ÉQUIVALENT (écarts acceptés), ÉCART
                (non expliqué — bug bloquant), NON_PRIS_EN_CHARGE_SIGNALÉ,
                ÉCHEC, RÉFÉRENCE_EN_ÉCHEC (hors décompte).
                """;
    }
}

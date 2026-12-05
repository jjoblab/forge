package jo.forge.bench;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Le lanceur du banc de performances (chantier 0 de la feuille de route).
 *
 * <p><b>Une seule commande</b>, en développement comme en CI :</p>
 * <pre>
 * ./gradlew :bench:run --args="--projets multi-modules-java --scenarios S2,S3"
 * </pre>
 *
 * <p>Mode CI (comparaison à la référence, alerte &gt; 20 %) :</p>
 * <pre>
 * ./gradlew :bench:run --args="--ci"
 * </pre>
 *
 * <p>Les rapports partent dans {@code bench/resultats/<date>-<appareil>.md}
 * (lisible) et {@code .json} (comparable). Sur appareil, le même banc se lance
 * dexé sous {@code app_process} : pur Java, lecture {@code /proc}, aucun JDK
 * requis au-delà des composants déjà installés (voir bench/README.md).</p>
 */
public final class BenchMain {

    /** Le tas par défaut de la VM moteur (celui de la coquille, D-02). */
    private static final int TAS_MOTEUR_DEFAUT_MO = 1024;

    /** Le délai maximal par défaut d'un build (S1 télécharge tout : large). */
    private static final long DELAI_MAX_DEFAUT_S = 1800;

    private BenchMain() {
    }

    /**
     * Point d'entrée.
     *
     * @param args les arguments (voir l'aide ci-dessous).
     */
    public static void main(String[] args) {
        int code = executer(args);
        System.exit(code);
    }

    /**
     * Exécute le banc ; retourne le code de sortie : 0 = tout va bien,
     * 1 = régression au-delà de la tolérance (mode CI), 2 = échec d'un
     * scénario (le banc lui-même a échoué), 3 = mauvaise invocation.
     *
     * @param args les arguments de la ligne de commande.
     * @return le code de sortie.
     */
    static int executer(String[] args) {
        OptionsBanc options;
        try {
            options = analyser(args);
        } catch (IllegalArgumentException usage) {
            System.err.println(usage.getMessage());
            System.err.println();
            System.err.println(aide());
            return 3;
        }
        try {
            Files.createDirectories(options.travail());
            Files.createDirectories(options.forgeHome());
            Files.createDirectories(options.sortie());
        } catch (IOException preparation) {
            System.err.println("préparation impossible : " + preparation.getMessage());
            return 2;
        }
        MesureScenario.Rapport rapport;
        try {
            rapport = new Banc(options).executer();
        } catch (IOException echec) {
            System.err.println("échec du banc : " + echec.getMessage());
            return 2;
        }
        int code = ecrireRapports(options, rapport);
        if (options.modeCi()) {
            code = Math.max(code, comparerReference(options, rapport));
        }
        if (options.actualiserReference()) {
            code = Math.max(code, actualiserReference(options, rapport));
        }
        return code;
    }

    /**
     * Écrit le rapport courant COMME référence CI — réservé au job
     * bench-baseline : une référence se mesure sur le matériel de la CI,
     * jamais sur la machine d'un développeur.
     */
    private static int actualiserReference(OptionsBanc options,
                                           MesureScenario.Rapport rapport) {
        try {
            Resultats.ecrireJson(rapport, options.reference());
            System.out.println("référence actualisée : " + options.reference());
            return 0;
        } catch (IOException ecriture) {
            System.err.println("actualisation de la référence impossible : "
                    + ecriture.getMessage());
            return 2;
        }
    }

    /** Écrit les deux rapports (Markdown + JSON) ; 2 si un scénario a échoué. */
    private static int ecrireRapports(OptionsBanc options, MesureScenario.Rapport rapport) {
        try {
            Path markdown = cheminLibre(options.sortie(),
                    LocalDate.now() + "-" + options.appareil(), ".md");
            Path json = markdown.resolveSibling(
                    markdown.getFileName().toString().replaceAll("\\.md$", ".json"));
            Resultats.ecrireJson(rapport, json);
            java.nio.file.Files.writeString(markdown, Resultats.markdown(rapport),
                    java.nio.charset.StandardCharsets.UTF_8);
            System.out.println("rapports : " + markdown + " et " + json);
        } catch (IOException ecriture) {
            System.err.println("écriture des rapports impossible : "
                    + ecriture.getMessage());
            return 2;
        }
        boolean echec = rapport.mesures().stream().anyMatch(m -> !m.succes());
        if (echec) {
            System.err.println("au moins un scénario a ÉCHOUÉ — voir le rapport");
            return 2;
        }
        return 0;
    }

    /**
     * Le premier chemin libre : {@code base+extension}, sinon
     * {@code base-2+extension}, {@code base-3}… — deux exécutions du banc le
     * même jour sur le même appareil ne s'écrasent pas (la comparaison veut
     * des exécutions ARCHIVÉES, pas écrasées).
     */
    private static Path cheminLibre(Path repertoire, String base, String extension) {
        Path candidat = repertoire.resolve(base + extension);
        int suffixe = 2;
        while (Files.exists(candidat)) {
            candidat = repertoire.resolve(base + "-" + suffixe++ + extension);
        }
        return candidat;
    }

    /** Compare à la référence en mode CI ; 1 si régression au-delà de la tolérance. */
    private static int comparerReference(OptionsBanc options, MesureScenario.Rapport rapport) {
        if (options.reference() == null || !Files.isRegularFile(options.reference())) {
            System.out.println("mode CI : référence absente ("
                    + options.reference() + ") — aucune comparaison, générez-la"
                    + " avec le job bench-baseline de la CI");
            return 0;
        }
        try {
            MesureScenario.Rapport reference = Resultats.lireJson(options.reference());
            Comparaison.Verdict verdict = Comparaison.comparer(reference,
                    rapport.mesures());
            System.out.println();
            System.out.println("## Comparaison à la référence ("
                    + Comparaison.TOLERANCE_POURCENT + " % de tolérance) — "
                    + verdict.comparees() + " comparée(s), " + verdict.ignorees()
                    + " ignorée(s)");
            for (String ligne : verdict.lignes()) {
                System.out.println(ligne);
            }
            if (verdict.enEchec()) {
                System.err.println();
                System.err.println("RÉGRESSION au-delà de "
                        + Comparaison.TOLERANCE_POURCENT + " % :");
                for (String regression : verdict.regressions()) {
                    System.err.println("  - " + regression);
                }
                System.err.println("Si le changement est assumé, régénérez la"
                        + " référence (job bench-baseline) dans la même PR.");
                return 1;
            }
            System.out.println("aucune régression au-delà de "
                    + Comparaison.TOLERANCE_POURCENT + " %");
            return 0;
        } catch (IOException lecture) {
            System.err.println("référence illisible (" + options.reference()
                    + ") : " + lecture.getMessage());
            return 0; // Une référence cassée n'est pas une régression : on le dit.
        }
    }

    /** Analyse la ligne de commande (les inconnues et valeurs fausses refusent). */
    static OptionsBanc analyser(String[] args) {
        List<String> projetsDemandes = new ArrayList<>();
        List<CodeScenario> scenariosDemandes = null;
        Path travail = null;
        Path forgeHome = null;
        Path sortie = null;
        Path exemples = null;
        String appareil = null;
        int tasMoteur = TAS_MOTEUR_DEFAUT_MO;
        long delaiMax = DELAI_MAX_DEFAUT_S;
        boolean ci = false;
        boolean actualiserReference = false;
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            switch (argument) {
                case "--projets" -> {
                    projetsDemandes.addAll(Arrays.asList(
                            valeur(++i, args, argument).split(",")));
                }
                case "--scenarios" -> {
                    scenariosDemandes = new ArrayList<>();
                    for (String code : valeur(++i, args, argument).split(",")) {
                        CodeScenario scenario = CodeScenario.de(code);
                        if (scenario == null) {
                            throw new IllegalArgumentException("scénario inconnu : " + code);
                        }
                        scenariosDemandes.add(scenario);
                    }
                }
                case "--travail" -> travail = chemin(++i, args, argument);
                case "--forge-home" -> forgeHome = chemin(++i, args, argument);
                case "--sortie" -> sortie = chemin(++i, args, argument);
                case "--exemples" -> exemples = chemin(++i, args, argument);
                case "--appareil" -> appareil = valeur(++i, args, argument);
                case "--tas-moteur" -> tasMoteur = entier(++i, args, argument);
                case "--delai-max-s" -> delaiMax = Long.parseLong(
                        valeur(++i, args, argument));
                case "--ci" -> ci = true;
                case "--actualiser-reference" -> actualiserReference = true;
                case "--aide", "-h", "--help" -> throw new IllegalArgumentException(aide());
                default -> throw new IllegalArgumentException("argument inconnu : " + argument);
            }
        }
        Path racine = racineDepot();
        if (exemples == null) {
            exemples = racine.resolve("examples");
        }
        if (!Files.isDirectory(exemples)) {
            throw new IllegalArgumentException("répertoire examples introuvable : "
                    + exemples + " (passez --exemples)");
        }
        if (ci) {
            if (projetsDemandes.isEmpty()) {
                projetsDemandes.addAll(List.of("multi-modules-java", "kotlin-hilt"));
            }
            if (scenariosDemandes == null) {
                scenariosDemandes = List.of(CodeScenario.S2, CodeScenario.S3,
                        CodeScenario.S4, CodeScenario.S5);
            }
            if (appareil == null) {
                appareil = "ci-jvm";
            }
        }
        List<ProjetBanc> projets = new ArrayList<>();
        if (projetsDemandes.isEmpty()) {
            projets.addAll(ProjetBanc.catalogue());
        } else {
            for (String nom : projetsDemandes) {
                ProjetBanc projet = ProjetBanc.deNom(nom);
                if (projet == null) {
                    throw new IllegalArgumentException("projet inconnu du banc : " + nom
                            + " (connus : " + nomsConnus() + ")");
                }
                projets.add(projet);
            }
        }
        if (travail == null) {
            travail = racine.resolve("bench/build/banc");
        }
        if (forgeHome == null) {
            forgeHome = travail.resolve("forge-home");
        }
        if (sortie == null) {
            sortie = racine.resolve("bench/resultats");
        }
        if (appareil == null) {
            appareil = appareilParDefaut();
        }
        return new OptionsBanc(exemples, projets, scenariosDemandes, travail,
                forgeHome, sortie, appareil, tasMoteur, delaiMax, ci,
                racine.resolve("bench/resultats").resolve("reference-ci.json"),
                actualiserReference);
    }

    /**
     * La racine du dépôt : remonte depuis le répertoire courant jusqu'au
     * répertoire qui porte {@code examples/} et {@code settings.gradle} — le
     * banc lancé par Gradle vit dans {@code bench/build/banc}, il ne le devine pas.
     */
    static Path racineDepot() {
        Path courant = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (courant != null) {
            if (Files.isDirectory(courant.resolve("examples"))
                    && Files.isRegularFile(courant.resolve("settings.gradle"))) {
                return courant;
            }
            courant = courant.getParent();
        }
        throw new IllegalArgumentException("racine du dépôt introuvable depuis "
                + System.getProperty("user.dir")
                + " — lancez le banc depuis le dépôt ou passez --exemples/--sortie");
    }

    /** Le nom d'appareil par défaut : l'hôte, préfixé jvm (le banc JVM). */
    private static String appareilParDefaut() {
        try {
            return "jvm-" + InetAddress.getLocalHost().getHostName();
        } catch (Exception muet) {
            return "jvm-inconnu";
        }
    }

    private static String valeur(int indice, String[] args, String nom) {
        if (indice >= args.length) {
            throw new IllegalArgumentException("valeur manquante pour " + nom);
        }
        return args[indice];
    }

    private static int entier(int indice, String[] args, String nom) {
        try {
            return Integer.parseInt(valeur(indice, args, nom));
        } catch (NumberFormatException pasUnEntier) {
            throw new IllegalArgumentException(nom + " attend un entier : "
                    + pasUnEntier.getMessage());
        }
    }

    private static Path chemin(int indice, String[] args, String nom) {
        return Path.of(valeur(indice, args, nom));
    }

    private static String nomsConnus() {
        List<String> noms = new ArrayList<>();
        for (ProjetBanc projet : ProjetBanc.catalogue()) {
            noms.add(projet.nom());
        }
        return String.join(", ", noms);
    }

    private static String aide() {
        return """
                Banc de performances Forge (chantier 0)

                Usage : bench [--projets a,b] [--scenarios S1,S2,...] [options]

                --projets       projets à mesurer (défaut : tous du catalogue)
                --scenarios     scénarios à rejouer (défaut : tous applicables)
                --exemples      répertoire examples/ du dépôt (défaut : autodétecté)
                --travail       répertoire de travail (défaut : bench/build/banc)
                --forge-home    répertoire moteur du banc (défaut : travail/forge-home)
                --sortie        répertoire des rapports (défaut : bench/resultats)
                --appareil      nom de l'appareil dans le rapport (défaut : jvm-<hôte>)
                --tas-moteur    tas de la VM moteur en Mo (défaut : 1024)
                --delai-max-s   délai maximal d'un build en secondes (défaut : 1800)
                --ci            mode CI : S2-S5 sur multi-modules-java et kotlin-hilt,
                                comparaison à bench/resultats/reference-ci.json
                                (sortie 1 si régression > 20 %, 2 si scénario en échec)

                Scénarios : S1 à froid, S2 sans modification, S3 corps Java,
                S4 corps Kotlin, S5 signature publique, S6 ressource, S7 dépendance.
                """;
    }
}

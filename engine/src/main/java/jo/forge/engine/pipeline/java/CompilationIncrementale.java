package jo.forge.engine.pipeline.java;

import jo.forge.engine.text.Texts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Le PLANIFICATEUR de la compilation incrémentale Java (chantier 2 de la
 * feuille de route) : quels fichiers recompiler, quelles classes supprimer,
 * et la fermeture transitive des dépendances — limitée aux changements d'ABI
 * et aux constantes de compilation.
 *
 * <p><b>Le plan initial</b> : les sources modifiées, ajoutées et supprimées
 * (empreinte par empreinte). Les classes des fichiers modifiés et supprimés
 * partent (classes internes et anonymes orphelines comprises —
 * l'association source→classes vient du COMPILATEUR, pas d'une heuristique
 * de nom : un fichier peut définir plusieurs classes de premier niveau). Si
 * l'état est absent, le contexte a changé (classpath, frère reconstruit,
 * options) ou plus de la moitié des fichiers sont à recompiler : retour à la
 * compilation COMPLÈTE, la raison est dite en information (règle de la
 * feuille de route : la compilation complète est « plus simple et aussi
 * rapide »).</p>
 *
 * <p><b>La fermeture</b> (après chaque passe de compilation) : une classe
 * est <i>changeante</i> si son empreinte d'ABI diffère de l'état, si elle a
 * DISPARU, ou si son ancienne version définissait des CONSTANTES de
 * compilation ({@code static final} inliné par ECJ dans les appelants — le
 * bytecode de l'appelant n'en garde AUCUNE trace, la fermeture est
 * conservatrice sur les référenceurs du définisseur, le choix de Gradle
 * aussi). Les fichiers NON recompilés dont une classe référence une classe
 * changeante rejoignent la passe suivante — jusqu'au point fixe (une classe
 * recompilée peut changer d'ABI à son tour).</p>
 *
 * <p><b>L'honnêteté d'abord</b> : un état douteux ne se répare pas, il se
 * jette — le plan complet est la réponse par défaut de toute surprise.</p>
 */
final class CompilationIncrementale {

    /** La part des sources au-delà de laquelle le complet gagne (50 %). */
    static final double PART_COMPLETE = 0.5;

    /** Le plan d'une compilation : complet ou incrémental. */
    record Plan(boolean complet, String raison, List<Path> aCompiler,
                List<String> classesASupprimer) {

        /** Rien à compiler du tout (les sources n'ont pas changé). */
        boolean rienAFaire() {
            return !complet && aCompiler.isEmpty() && classesASupprimer.isEmpty();
        }
    }

    private final EtatIncremental etat;
    private final List<Path> sources;
    private final Path projet;

    /**
     * @param etat    l'état du build précédent (peut être null : complet).
     * @param sources les sources Java ACTUELLES du module (avec générées),
     *                en chemins ABSOLUS.
     * @param projet  la racine du projet (clés de sources relatives).
     */
    CompilationIncrementale(EtatIncremental etat, List<Path> sources,
                            Path projet) {
        this.etat = etat;
        this.sources = List.copyOf(sources);
        this.projet = projet;
    }

    /**
     * Le plan initial : les fichiers à recompiler et les classes à supprimer,
     * ou la compilation complète avec sa raison.
     */
    Plan planifier(Texts texts) throws IOException {
        if (etat == null) {
            return new Plan(true, texts.incrementalRaisonEtatAbsent(),
                    List.copyOf(sources), List.of());
        }
        List<Path> aCompiler = new ArrayList<>();
        Set<String> classesASupprimer = new LinkedHashSet<>();
        for (Path source : sources) {
            String cle = cle(source);
            EtatIncremental.SourceEtat connue = etat.sources().get(cle);
            if (connue == null) {
                aCompiler.add(source); // AJOUTÉE.
            } else if (!connue.empreinte()
                    .equals(EtatIncremental.hacher(Files.readAllBytes(source)))) {
                aCompiler.add(source); // MODIFIÉE.
                classesASupprimer.addAll(connue.classes());
            }
        }
        Set<String> clesActuelles = new HashSet<>();
        for (Path source : sources) {
            clesActuelles.add(cle(source));
        }
        for (Map.Entry<String, EtatIncremental.SourceEtat> connue
                : etat.sources().entrySet()) {
            if (!clesActuelles.contains(connue.getKey())) {
                classesASupprimer.addAll(connue.getValue().classes());
            }
        }
        if (aCompiler.isEmpty() && classesASupprimer.isEmpty()) {
            return new Plan(false, null, List.of(), List.of());
        }
        if (aCompiler.size() > sources.size() * PART_COMPLETE) {
            return new Plan(true, texts.incrementalRaisonMoitie(
                    aCompiler.size(), sources.size()),
                    List.copyOf(sources), List.of());
        }
        return new Plan(false, null, aCompiler,
                new ArrayList<>(classesASupprimer));
    }

    /**
     * La fermeture d'une PASSE : les fichiers NON recompilés dont une classe
     * (dans l'état) référence une classe CHANGEANTE rejoignent la passe
     * suivante. Une classe est changeante si elle est absente du nouveau
     * monde (supprimée), d'ABI différente, ou si son ANCIENNE version
     * définissait des constantes de compilation.
     *
     * @param recompilees les sources recompilées par les passes précédentes.
     * @param nouvelles   les analyses fraîches des classes recompilées.
     * @return les sources à ajouter à la passe suivante (vide : point fixe).
     */
    List<Path> fermer(Set<Path> recompilees,
                      Map<String, AnalyseBytecode.Analyse> nouvelles,
                      Set<String> supprimees) {
        // 1. Les classes changeantes : les RECOMPILÉES dont l'ABI ou les
        //    CONSTANTES diffèrent de l'état, et les DISPARUES (celles des
        //    fichiers recompilés ou supprimés qui n'existent plus — PAS les
        //    classes intactes, qui n'ont simplement pas été relues).
        Set<String> changeantes = new HashSet<>(supprimees);
        for (Map.Entry<String, AnalyseBytecode.Analyse> fraiche
                : nouvelles.entrySet()) {
            String classe = fraiche.getKey();
            AnalyseBytecode.Analyse ancienne = etat.analyses().get(classe);
            if (ancienne == null) {
                continue; // Classe NOUVELLE : un symbole de plus ne casse rien.
            }
            if (!fraiche.getValue().empreinteAbi().equals(
                    ancienne.empreinteAbi())) {
                changeantes.add(classe); // ABI changée.
            }
        }
        if (changeantes.isEmpty()) {
            return List.of();
        }
        // 2. Les classes dont les CONSTANTES de compilation ont changé : le
        //    piège classique — ECJ les inline, le bytecode de l'appelant ne
        //    porte AUCUNE trace (mesuré : « Constante.MAX * 2 » ne laisse
        //    ni Fieldref ni CONSTANT_Class). La fermeture conservatrice
        //    passe par le TEXTE des sources : celles qui QUALIFIENT la
        //    classe (« Constante. ») recompilent.
        // En noms SIMPLES : la qualification du texte (« Constante. »)
        // parle en noms simples, pas en noms internes.
        Set<String> constantesChangeantes = new HashSet<>();
        for (Map.Entry<String, AnalyseBytecode.Analyse> fraiche
                : nouvelles.entrySet()) {
            String classe = fraiche.getKey();
            AnalyseBytecode.Analyse ancienne = etat.analyses().get(classe);
            if (ancienne != null && !fraiche.getValue().empreinteConstantes()
                    .equals(ancienne.empreinteConstantes())) {
                constantesChangeantes.add(nomSimple(classe));
            }
        }
        for (String supprimee : supprimees) {
            if (etat.analyses().containsKey(supprimee)) {
                constantesChangeantes.add(nomSimple(supprimee));
            }
        }
        // 3. Les fichiers NON recompilés dont une classe référence une classe
        //    changeante (bytecode), ou dont le texte QUALIFIE une classe
        //    changeante de constantes (source).
        List<Path> aSuivre = new ArrayList<>();
        for (Path source : sources) {
            if (recompilees.contains(source) || aSuivre.contains(source)) {
                continue;
            }
            EtatIncremental.SourceEtat connue = etat.sources().get(cle(source));
            if (connue == null) {
                continue; // Ajoutée : déjà dans une passe.
            }
            for (String qualifiee : connue.qualifiees()) {
                if (constantesChangeantes.contains(qualifiee)) {
                    aSuivre.add(source);
                    break;
                }
            }
            if (!aSuivre.isEmpty()
                    && aSuivre.get(aSuivre.size() - 1).equals(source)) {
                continue;
            }
            for (String classe : connue.classes()) {
                AnalyseBytecode.Analyse analyse = etat.analyses().get(classe);
                if (analyse == null) {
                    continue;
                }
                for (String reference : analyse.typesReferences()) {
                    if (changeantes.contains(reference)) {
                        aSuivre.add(source);
                        break;
                    }
                }
                if (!aSuivre.isEmpty()
                        && aSuivre.get(aSuivre.size() - 1).equals(source)) {
                    break;
                }
            }
        }
        return aSuivre;
    }

    /** Le nom simple du premier niveau (« demo/Sujet$1 » → « Sujet »). */
    private static String nomSimple(String nomInterne) {
        int barre = nomInterne.lastIndexOf('/');
        int dollar = nomInterne.indexOf('$', barre + 1);
        return dollar > 0 ? nomInterne.substring(barre + 1, dollar)
                : nomInterne.substring(barre + 1);
    }

    /**
     * Les classes du module QUALIFIÉES dans le texte d'une source
     * ({@code Constante.MAX}, {@code Sujet.cree()}) — les noms simples
     * majuscules suivis d'un point, retenus s'ils correspondent à une classe
     * du module. C'est la dépendance que le bytecode ne porte PAS quand la
     * valeur est une constante inlinée.
     */
    static List<String> classesQualifiees(Path source,
                                          Set<String> classesDuModule)
            throws IOException {
        String texte = Files.readString(source, StandardCharsets.UTF_8);
        Set<String> nomsSimples = new HashSet<>();
        for (String classe : classesDuModule) {
            nomsSimples.add(nomSimple(classe));
        }
        java.util.regex.Matcher chercheur = QUALIFIEE.matcher(texte);
        Set<String> trouvees = new java.util.LinkedHashSet<>();
        while (chercheur.find()) {
            String nom = chercheur.group(1);
            if (nomsSimples.contains(nom)) {
                trouvees.add(nom);
            }
        }
        return new ArrayList<>(trouvees);
    }

    /** La forme d'une qualification : {@code NomMajuscule.} (espace toléré). */
    private static final java.util.regex.Pattern QUALIFIEE =
            java.util.regex.Pattern.compile("\\b([A-Z][A-Za-z0-9_]*)\\s*\\.");

    /**
     * L'état du build SUIVANT après des passes INCRÉMENTALES : les analyses
     * fraîches des sources recompilées, celles des sources INTACTES reprises
     * de l'état, les empreintes à jour.
     *
     * @param contexte    l'empreinte du contexte de CE build.
     * @param recompilees les sources recompilées (toutes passes).
     * @param classes     l'association source (chemin absolu) → classes
     *                    produites, venue du compilateur.
     * @param analyses    les analyses fraîches des classes recompilées.
     * @return l'état à écrire.
     */
    EtatIncremental nouvelEtat(String contexte, Set<Path> recompilees,
                               Map<String, List<String>> classes,
                               Map<String, AnalyseBytecode.Analyse> analyses,
                               Path sortie)
            throws IOException {
        Map<String, EtatIncremental.SourceEtat> sourcesEtat =
                new LinkedHashMap<>();
        Map<String, AnalyseBytecode.Analyse> analysesEtat =
                new LinkedHashMap<>();
        Set<String> classesDuModule = new HashSet<>();
        classes.values().forEach(classesDuModule::addAll);
        if (etat != null) {
            classesDuModule.addAll(etat.analyses().keySet());
        }
        for (Path source : sources) {
            String cle = cle(source);
            if (recompilees.contains(source)) {
                List<String> produites = classes.getOrDefault(
                        source.toAbsolutePath().normalize().toString(),
                        List.of());
                sourcesEtat.put(cle, new EtatIncremental.SourceEtat(
                        EtatIncremental.hacher(Files.readAllBytes(source)),
                        produites,
                        classesQualifiees(source, classesDuModule)));
                for (String classe : produites) {
                    AnalyseBytecode.Analyse analyse = analyses.get(classe);
                    if (analyse != null) {
                        analysesEtat.put(classe, analyse);
                    }
                }
            } else if (etat != null) {
                EtatIncremental.SourceEtat connue = etat.sources().get(cle);
                if (connue != null) {
                    sourcesEtat.put(cle, connue);
                    for (String classe : connue.classes()) {
                        AnalyseBytecode.Analyse analyse = etat.analyses()
                                .get(classe);
                        if (analyse != null) {
                            analysesEtat.put(classe, analyse);
                        }
                    }
                }
            }
        }
        purgerOrphelines(sourcesEtat, sortie);
        return EtatIncremental.deTables(sourcesEtat, analysesEtat, contexte);
    }

    /**
     * Les classes ORPHELINES du répertoire de sortie partent : un
     * {@code .class} qu'AUCUNE source de l'état ne revendique (le fichier qui
     * le produisait a été supprimé pendant qu'un état périmé servait de
     * référence) ne doit pas survivre — la compilation complète ne le
     * garderait pas, l'incrémental ne le garde pas non plus (le test
     * d'équivalence compare les MÊMES classes).
     */
    private static void purgerOrphelines(
            Map<String, EtatIncremental.SourceEtat> sourcesEtat, Path sortie)
            throws IOException {
        java.util.Set<String> revendiquees = new HashSet<>();
        for (EtatIncremental.SourceEtat etatSource : sourcesEtat.values()) {
            revendiquees.addAll(etatSource.classes());
        }
        if (!Files.isDirectory(sortie)) {
            return;
        }
        try (var parcours = Files.walk(sortie)) {
            parcours.filter(Files::isRegularFile)
                    .filter(f -> f.getFileName().toString().endsWith(".class"))
                    .forEach(f -> {
                        String nomInterne = sortie.relativize(f).toString()
                                .replace('\\', '/')
                                .replaceAll("\\.class$", "");
                        if (!revendiquees.contains(nomInterne)) {
                            try {
                                Files.deleteIfExists(f);
                            } catch (IOException ignored) {
                                // Indélétable : l'empaquetage le dira.
                            }
                        }
                    });
        }
    }

    /**
     * L'état d'une compilation COMPLÈTE : toutes les sources recompilées,
     * toutes les associations lues du résultat du compilateur.
     */
    EtatIncremental etatComplet(String contexte,
                                Map<String, List<String>> classes,
                                Map<String, AnalyseBytecode.Analyse> analyses,
                                Path sortie) throws IOException {
        Map<String, EtatIncremental.SourceEtat> sourcesEtat =
                new LinkedHashMap<>();
        Map<String, AnalyseBytecode.Analyse> analysesEtat =
                new LinkedHashMap<>();
        Set<String> classesDuModule = new HashSet<>();
        classes.values().forEach(classesDuModule::addAll);
        for (Path source : sources) {
            String cle = cle(source);
            List<String> produites = classes.getOrDefault(
                    source.toAbsolutePath().normalize().toString(), List.of());
            sourcesEtat.put(cle, new EtatIncremental.SourceEtat(
                    EtatIncremental.hacher(Files.readAllBytes(source)),
                    produites,
                    classesQualifiees(source, classesDuModule)));
            for (String classe : produites) {
                AnalyseBytecode.Analyse analyse = analyses.get(classe);
                if (analyse == null) {
                    // Une classe produite sans analyse lue : la relire du
                    // répertoire de sortie (le compilateur l'a écrite).
                    Path fichier = sortie.resolve(classe + ".class");
                    if (Files.isRegularFile(fichier)) {
                        analyse = AnalyseBytecode.lire(fichier);
                    }
                }
                if (analyse != null) {
                    analysesEtat.put(classe, analyse);
                }
            }
        }
        return EtatIncremental.deTables(sourcesEtat, analysesEtat, contexte);
    }

    /** Les analyses de bytecode des classes listées, lues du répertoire. */
    static Map<String, AnalyseBytecode.Analyse> lireAnalyses(
            List<String> classes, Path sortie) {
        Map<String, AnalyseBytecode.Analyse> analyses = new LinkedHashMap<>();
        for (String classe : classes) {
            Path fichier = sortie.resolve(classe + ".class");
            if (!Files.isRegularFile(fichier)) {
                continue;
            }
            try {
                analyses.put(classe, AnalyseBytecode.lire(fichier));
            } catch (IOException illisible) {
                // Une classe illisible après compilation : l'état ne la
                // connaîtra pas — la fermeture la traitera comme changeante
                // (conservateur), le build reste juste.
            }
        }
        return analyses;
    }

    /** La clé relative unifiée d'une source. */
    private String cle(Path source) {
        return EtatIncremental.cleSource(projet,
                source.toAbsolutePath().normalize());
    }
}
